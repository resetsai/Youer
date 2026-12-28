"""Run an official NeoForge development client against two disposable server installations."""
import argparse
import os
from pathlib import Path
import shutil
import signal
import socket
import subprocess
import time

from benchmark_chunks import NEO, install, run
from check_players import configure_loopback
from server_artifacts import install_biomes, install_releases
from test_chunk_server import write

FLAVORS = ("youer", "neoforge")


def prepare(args):
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    client = args.work / "client"
    shutil.copytree(Path(__file__).resolve().parents[1] / "neoclient", client,
                    ignore=shutil.ignore_patterns("run", "build", "libs", ".gradle"))
    for name in FLAVORS:
        root = args.work / name
        _, digest = install(root, name, None, args)
        print("NEOCLIENT SERVER", name, digest, flush=True)
        configure_loopback(root, port)
        if name == "youer":
            install_releases(root)
        install_biomes(root)
    shutil.copytree(args.work / "neoforge" / "mods", client / "libs")
    shutil.copyfile(args.work / "youer" / "hosts", client / "hosts")
    write(client, "run/options.txt", "onboardAccessibility:false\nrenderDistance:4\nmaxFps:30\n")
    subprocess.run(["./gradlew", "--no-daemon", "-p", str(client), f"-PprobePort={port}",
                    "classes", "createClientLaunchScript"], check=True, timeout=1000)


def console(process, *commands):
    process.stdin.write(("\n".join(commands) + "\n").encode())
    process.stdin.flush()


class ModdedClient:
    success_marker = " logged in with entity id "

    def __init__(self, script, phase):
        self.script = script
        self.phase = phase

    def supervise(self, process, log):
        deadline = time.monotonic() + 210
        while b"Done (" not in log.read_bytes():
            if process.poll() is not None or time.monotonic() > deadline:
                raise RuntimeError("Server did not start")
            time.sleep(0.25)

        console(process, "gamerule spawnRadius 0", "setworldspawn 8 -60 8")
        client_log = log.with_suffix(".client.log")
        with client_log.open("wb") as stream:
            client = subprocess.Popen(["xvfb-run", "-a", "bash", str(self.script)], start_new_session=True,
                                      env=dict(os.environ, LIBGL_ALWAYS_SOFTWARE="1", ALSOFT_DRIVERS="null"),
                                      stdout=stream, stderr=subprocess.STDOUT)
            try:
                issued = False
                deadline = time.monotonic() + 300
                while client.poll() is None:
                    if process.poll() is not None or time.monotonic() > deadline:
                        raise TimeoutError("Client did not finish in time")
                    if not issued and b"NEOCLIENT LOGIN" in client_log.read_bytes():
                        console(process, "teleport @a 8.5 -60 8.5")
                        if self.phase == "write":
                            console(process, "setblock -1 -56 -1 biomesoplenty:fir_log[axis=x]",
                                    "setblock -1 -56 0 minecraft:sea_lantern",
                                    "fillbiome -4 -60 -4 -1 -53 -1 biomesoplenty:scrubland")
                        issued = True
                    time.sleep(0.2)
                output = client_log.read_text(errors="replace")
                marker = "NEOCLIENT VERIFIED biomesoplenty:fir_log biomesoplenty:scrubland light=14"
                if (not issued or client.returncode or output.count("NEOCLIENT LOGIN") != 1
                        or output.count(marker) != 1 or log.read_text(errors="replace").count(self.success_marker) != 1):
                    raise AssertionError(f"Unverified client run exit={client.returncode}")
                print(marker, flush=True)
            except BaseException:
                if client.poll() is None:
                    os.killpg(client.pid, signal.SIGKILL)
                    client.wait()
                lines = client_log.read_text(errors="replace").splitlines()
                for line in lines:
                    if any(s in line for s in ("NEOCLIENT", "Caused by:", "FATAL", "ERROR", "Disconnect")):
                        print(line[:280])
                print("\n".join(lines[-25:])[-2800:])
                raise
        console(process, "save-all flush", "stop")


def exercise(args):
    if os.geteuid() == 0 or {name for _, name in socket.if_nameindex()} != {"lo"}:
        raise RuntimeError("Expected an unprivileged process with only the loopback network")
    script, = (args.work / "client" / "build").rglob("runClient.sh")
    args.profile = False
    args.rounds = args.side = 1
    for name in FLAVORS:
        launch = (["-jar", "server.jar"] if name == "youer" else
                  [f"@libraries/net/neoforged/neoforge/{NEO}/unix_args.txt"])
        for phase in ("write", "read"):
            run(args.work / name, launch, name, phase, args, clients=ModdedClient(script, phase))
            print("NEOCLIENT PASS", name, phase, flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--accept-eula", required=True, action="store_true", help="Accept https://aka.ms/MinecraftEULA")
    parser.add_argument("--work", type=Path, required=True)
    parser.add_argument("--youer", type=Path)
    args = parser.parse_args()
    if args.youer:
        prepare(args)
    else:
        exercise(args)
