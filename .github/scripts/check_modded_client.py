"""Run an official NeoForge development client against two disposable server installations."""
import argparse
import gzip
import os
import re
from pathlib import Path
import shutil
import signal
import socket
import subprocess
import time
import uuid

from benchmark_chunks import NEO, install, run
from check_players import configure_loopback
from check_regions import Nbt, saved_entities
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
    # Keep the listener off the client. It registers no channels or game content.
    for name in FLAVORS:
        shutil.copyfile(args.fixtures / "MountProbe.jar", args.work / name / "mods" / "MountProbe.jar")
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
                                      env=dict(os.environ, LIBGL_ALWAYS_SOFTWARE="1", ALSOFT_DRIVERS="null",
                                               PROBE_CANCEL_MOUNT=str(self.phase == "cancel").lower()),
                                      stdout=stream, stderr=subprocess.STDOUT)
            try:
                issued = False
                deadline = time.monotonic() + 300
                while client.poll() is None:
                    if process.poll() is not None or time.monotonic() > deadline:
                        raise TimeoutError("Client did not finish in time")
                    if not issued and b"NEOCLIENT LOGIN" in client_log.read_bytes():
                        if self.phase == "write":
                            # Later logins must restore from player NBT without a teleport or another ride command.
                            console(process, "teleport @a 8.5 -60 8.5",
                                    "setblock -1 -56 -1 biomesoplenty:fir_log[axis=x]",
                                    "setblock -1 -56 0 minecraft:sea_lantern",
                                    "fillbiome -4 -60 -4 -1 -53 -1 biomesoplenty:scrubland",
                                    'summon biomesoplenty:boat 8.5 -60 8.5 {model:"pine",Tags:["ci_mount"]}',
                                    "ride @a[limit=1] mount @e[type=biomesoplenty:boat,tag=ci_mount,limit=1]")
                        issued = True
                    time.sleep(0.2)
                output = client_log.read_text(errors="replace")
                marker = "NEOCLIENT VERIFIED biomesoplenty:fir_log biomesoplenty:scrubland light=14"
                if (not issued or client.returncode or output.count("NEOCLIENT LOGIN") != 1
                        or output.count(marker) != 1 or log.read_text(errors="replace").count(self.success_marker) != 1):
                    raise AssertionError(f"Unverified client run exit={client.returncode}")
                (player, vehicle), = re.findall(r"NEOCLIENT SESSION ([0-9a-f-]{36}) ([0-9a-f-]{36}|none)", output)
                self.session = (uuid.UUID(player), None if vehicle == "none" else uuid.UUID(vehicle))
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


def check_mount(world, server, client, expected):
    player, vehicle = client.session
    cancelled = client.phase == "cancel"
    events = re.findall(r"NEOCLIENT MOUNT ([0-9a-f-]{36}) cancelled=(true|false)", server)
    if len(events) != 1 or "Entity uuid already exists:" in server:
        raise AssertionError(f"Expected one mod vehicle admission attempt, saw {events}")
    mounted = uuid.UUID(events[0][0])
    if (events[0][1] != str(cancelled).lower() or vehicle != (None if cancelled else mounted)
            or (expected is not None and (player, mounted) != expected)):
        raise AssertionError(f"Vehicle mismatch: {events}, {client.session}, previous {expected}")

    data = Nbt(gzip.decompress((world / "playerdata" / f"{player}.dat").read_bytes()))
    if data.take(1) != b"\x0a":
        raise ValueError("Expected player compound")
    data.string()
    saved = data.read(10).get("RootVehicle")
    if cancelled:
        if saved is not None:
            raise AssertionError("A rejected mount was restored or persisted")
    else:
        entity = saved["Entity"]
        if (saved["Attach"] != mounted.bytes or entity["UUID"] != mounted.bytes
                or entity["id"] != "biomesoplenty:boat" or entity["model"] != "pine"):
            raise AssertionError("Saved vehicle differs from the client mount")
    if any(entity.get("UUID") == mounted.bytes or "ci_mount" in entity.get("Tags", ())
           for _, _, entity in saved_entities(world)):
        raise AssertionError("Player vehicle was also stored in a region file")
    print("NEOCLIENT VEHICLE", client.phase, "events=1", "cancelled=" + str(cancelled), "region_copies=0", flush=True)
    return player, mounted


def exercise(args):
    if os.geteuid() == 0 or {name for _, name in socket.if_nameindex()} != {"lo"}:
        raise RuntimeError("Expected an unprivileged process with only the loopback network")
    script, = (args.work / "client" / "build").rglob("runClient.sh")
    args.profile = False
    args.rounds = args.side = 1
    for name in FLAVORS:
        launch = (["-jar", "server.jar"] if name == "youer" else
                  [f"@libraries/net/neoforged/neoforge/{NEO}/unix_args.txt"])
        expected = None
        for phase in ("write", "read", "cancel"):
            client = ModdedClient(script, phase)
            root = args.work / name
            output = run(root, launch, name, phase, args, clients=client,
                         settings=("-Dprobe.cancelMount=" + str(phase == "cancel").lower(),))
            expected = check_mount(root / "workload", output, client, expected)
            print("NEOCLIENT PASS", name, phase, flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--accept-eula", required=True, action="store_true", help="Accept https://aka.ms/MinecraftEULA")
    parser.add_argument("--work", type=Path, required=True)
    parser.add_argument("--youer", type=Path)
    parser.add_argument("--fixtures", type=Path, default=Path("projects/youer/build/benchmark"))
    args = parser.parse_args()
    if args.youer:
        prepare(args)
    else:
        exercise(args)
