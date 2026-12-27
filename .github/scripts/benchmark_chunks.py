"""Run equivalent disposable, loopback-only server workloads sequentially on one Linux runner."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import shutil
import signal
import socket
import statistics
import subprocess
import tempfile
import time
import urllib.parse
import urllib.request
import zipfile

from test_chunk_server import write

MC = "1.21.1"
NEO = "21.1.269"
AGENT = "Youer-Integration/1.0 (https://github.com/resetsai/Youer)"
PAPER = "https://fill.papermc.io/v3/projects/paper/versions/" + MC
PURPUR = "https://api.purpurmc.org/v2/purpur/1.21.1/2329"
NEO_URL = f"https://maven.neoforged.net/releases/net/neoforged/neoforge/{NEO}/neoforge-{NEO}-installer.jar"
ENABLED = "Moonrise chunk scheduler, region I/O and Starlight enabled"
SOURCES = ("original", "fixed", "paper", "purpur", "neoforge", "youer")


def fetch(url):
    if urllib.parse.urlsplit(url).scheme != "https":
        raise ValueError(url)
    for attempt in range(3):
        try:
            request = urllib.request.Request(url, headers={"User-Agent": AGENT})
            with urllib.request.urlopen(request, timeout=90) as response:
                return response.read()
        except OSError:
            if attempt == 2:
                raise
            time.sleep(2 ** attempt)


def download(url, path, digest):
    data = fetch(url)
    algorithm = {32: "md5", 40: "sha1", 64: "sha256", 128: "sha512"}[len(digest)]
    if hashlib.new(algorithm, data).hexdigest() != digest.lower():
        raise ValueError(f"{algorithm} mismatch for {url}")
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)
    print(f"Verified {url} sha256={hashlib.sha256(data).hexdigest()}", flush=True)


def paperclip(root, flavor):
    if flavor == "paper":
        builds = json.loads(fetch(PAPER + "/builds"))
        selected = next(build for build in builds if build["channel"] == "STABLE")
        jar = selected["downloads"]["server:default"]
        if urllib.parse.urlsplit(jar["url"]).hostname != "fill-data.papermc.io":
            raise ValueError(jar["url"])
        download(jar["url"], root / "server.jar", jar["checksums"]["sha256"])
    else:
        download(PURPUR + "/download", root / "server.jar", "dc0026462cac76c869335feb43388a76")
    with zipfile.ZipFile(root / "server.jar") as archive:
        digest, url, filename = archive.read("META-INF/download-context").decode().strip().split()
        if (urllib.parse.urlsplit(url).hostname not in ("piston-data.mojang.com", "launcher.mojang.com")
                or Path(filename).name != filename):
            raise ValueError("Invalid Paperclip download context")
        download(url, root / "cache" / filename, digest)


def install_neo(root):
    digest = fetch(NEO_URL + ".sha256").decode().strip().split()[0]
    download(NEO_URL, root / "installer.jar", digest)
    result = subprocess.run(["java", "-jar", "installer.jar", "--installServer"], cwd=root,
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=400)
    if result.returncode:
        print(result.stdout[-3600:].decode(errors="replace"))
        raise RuntimeError("NeoForge installer failed")
    path = f"libraries/net/neoforged/neoforge/{NEO}/unix_args.txt"
    if not (root / path).is_file():
        raise RuntimeError("Missing official launcher arguments")
    return ["@" + path]


def install(root, flavor, driver, args):
    root.mkdir()
    launch = ["-jar", "server.jar"]
    if flavor == "neoforge":
        launch = install_neo(root)
    elif flavor in ("paper", "purpur"):
        paperclip(root, flavor)
    else:
        jar = getattr(args, flavor)
        if jar.is_dir():
            jar, = tuple(jar.rglob("*-server.jar"))
        shutil.copyfile(jar, root / "server.jar")
    binary = root / ("installer.jar" if flavor == "neoforge" else "server.jar")
    digest = hashlib.sha256(binary.read_bytes()).hexdigest()
    folder, fixture = ("plugins", "BukkitBenchmark.jar") if driver == "bukkit" else ("mods", "NeoBenchmark.jar")
    (root / folder).mkdir(exist_ok=True)
    shutil.copyfile(args.fixtures / fixture, root / folder / fixture)
    write(root, "eula.txt", "eula=true\n")
    write(root, "hosts", f"127.0.0.1 localhost {socket.gethostname()}\n::1 localhost\n")
    write(root, "server.properties", """server-ip=127.0.0.1
server-port=0
online-mode=false
enforce-secure-profile=false
enable-query=false
enable-rcon=false
enable-status=false
view-distance=6
simulation-distance=6
allow-nether=false
level-name=workload
level-seed=417109
level-type=minecraft:normal
generate-structures=true
spawn-monsters=false
spawn-animals=false
spawn-npcs=false
sync-chunk-writes=true
max-tick-time=90000
""")
    write(root, "bukkit.yml", "settings:\n  allow-end: false\n")
    write(root, "plugins/bStats/config.yml", "enabled: false\n")
    write(root, "config/paper-global.yml", "spark:\n  enabled: false\n  enable-immediately: false\n")
    write(root, "config/neoforge-server.toml", "advertiseDedicatedServerToLan = false\n")
    write(root, "youer-config/youer.yml", "youer:\n  lang: en_US\n  show_logo: false\n  check_update: false\n")
    return launch, digest


def parse(output):
    rows = []
    for line in output.splitlines():
        if "CHUNK_BENCH " not in line:
            continue
        kind, *items = line.split("CHUNK_BENCH ", 1)[1].split()
        if kind not in {"batch", "hot", "tick", "warmup", "done"}:
            continue
        row = dict(kind=kind)
        for item in items:
            key, value = item.split("=", 1)
            row[key] = value if key == "phase" else float(value)
        rows.append(row)
    return rows


def run(root, launch, flavor, phase, args):
    # All downloads finished. The server sees localhost only through Java's resolver.
    cmd = ["java", "-Xms4G", "-Xmx4G", "-XX:ActiveProcessorCount=4", "-XX:+UseG1GC",
           "-Djava.awt.headless=true", "-Dterminal.jline=false", "-Dterminal.ansi=false",
           "-Dyouer.moonrise=true", "-Duser.language=en", "-Duser.country=US",
           "-Dbench.phase=" + phase, f"-Dbench.rounds={args.rounds}", f"-Dbench.side={args.side}",
           "-Djdk.net.hosts.file=" + str(root / "hosts"), *launch, "nogui"]
    log = root / (phase + ".log")
    with log.open("wb") as stream:
        process = subprocess.Popen(cmd, cwd=root, stdin=subprocess.PIPE, stdout=stream, stderr=subprocess.STDOUT,
                                   start_new_session=True)
        try:
            process.wait(timeout=540)
        except subprocess.TimeoutExpired:
            os.killpg(process.pid, signal.SIGQUIT)
            try:
                process.wait(timeout=3)
            except subprocess.TimeoutExpired:
                os.killpg(process.pid, signal.SIGKILL)
                process.wait()
        finally:
            process.stdin.close()
    output = log.read_text(encoding="utf-8", errors="replace")
    rows = parse(output)
    if (process.returncode or not rows or rows[-1]["kind"] != "done"
            or (flavor == "youer" and ENABLED not in output)
            or any(error in output for error in ("Exception stopping the server", "Failed to save chunk",
                                                "Failed to write chunk", "Exception in server tick loop",
                                                "Failed to read chunk", "CHUNK_BENCH FAIL"))):
        print(output[-3800:])
        for line in output.splitlines():
            if "Caused by:" in line or "ERROR]" in line or "CHUNK_BENCH" in line:
                print(line[:480])
        raise RuntimeError(f"{phase} startup or workload failed, exit={process.returncode}")
    for kind in ("batch", "hot"):
        section = [r for r in rows if r["kind"] == kind]
        if len(section) != args.rounds:
            raise RuntimeError(f"{kind} returned {len(section)} samples")
    return rows


def summarize(rows):
    if rows[-1]["errors"]:
        return {"invalid": int(rows[-1]["errors"])}
    def median(kind, field):
        return round(statistics.median(r[field] for r in rows if r["kind"] == kind), 3)
    return {"chunks_s": median("batch", "rate"), "latency95_ms": median("batch", "p95_ms"),
            "tick_gap_max_ms": max(r["gapmax_ms"] for r in rows if r["kind"] == "batch"),
            "pinned_tick95_ms": median("tick", "p95_ms"), "hot_ns": median("hot", "ns_per_op")}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--accept-eula", required=True, action="store_true",
                        help="You must have agreed to https://aka.ms/MinecraftEULA")
    parser.add_argument("--youer", type=Path, required=True)
    parser.add_argument("--original", type=Path)
    parser.add_argument("--fixed", type=Path)
    parser.add_argument("--fixtures", type=Path, required=True)
    parser.add_argument("--servers", choices=SOURCES, nargs="+", default=SOURCES)
    parser.add_argument("--drivers", choices=("bukkit", "neo"), nargs="+", default=("bukkit", "neo"))
    parser.add_argument("--side", type=int, default=10, choices=range(5, 17))
    parser.add_argument("--rounds", type=int, default=5, choices=range(3, 21))
    args = parser.parse_args()
    metadata = dict(platform=platform.platform(), cpu_count=os.cpu_count(), seed=417109,
                    commit=os.getenv("GITHUB_SHA"), rounds=args.rounds, side=args.side,
                    java=subprocess.check_output(["java", "-version"], stderr=subprocess.STDOUT, text=True))
    if Path("/proc/cpuinfo").exists():
        metadata["cpu"] = next(line for line in Path("/proc/cpuinfo").read_text().splitlines() if line.startswith("model name"))
    print("BENCH ENV", metadata, flush=True)
    results = {"environment": metadata, "results": {}}
    failures = []
    for driver in args.drivers:
        for flavor in args.servers:
            if (driver == "bukkit" and flavor == "neoforge") or (driver == "neo" and flavor in ("paper", "purpur")):
                continue
            if flavor in ("original", "fixed") and getattr(args, flavor) is None:
                continue
            label = f"{driver}/{flavor}"
            print("BENCH START", label, flush=True)
            result = results["results"][label] = {}
            try:
                with tempfile.TemporaryDirectory(prefix="youer-benchmark-") as directory:
                    root = Path(directory) / "server"
                    launch, result["jar_sha256"] = install(root, flavor, driver, args)
                    for phase in ("write", "read"):
                        rows = run(root, launch, flavor, phase, args)
                        result[phase] = {"summary": summarize(rows), "raw": rows}
                        print("BENCH RESULT", label, phase, result[phase]["summary"], flush=True)
                        if rows[-1]["errors"] and flavor != "original":
                            failures.append(label + "/" + phase)
            except Exception as error:
                result["error"] = repr(error)
                print("BENCH ERROR", label, repr(error), flush=True)
                failures.append(label)
            finally:
                Path("benchmark-results.json").write_text(json.dumps(results, indent=2) + "\n")
    if failures:
        raise SystemExit(f"Incomplete or invalid runs: {failures}")


if __name__ == "__main__":
    main()
