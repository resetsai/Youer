"""Run equivalent disposable, loopback-only server workloads sequentially on one Linux runner."""
import argparse
from collections import Counter, defaultdict
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import shutil
import signal
import socket
import statistics
import subprocess
import tempfile
import urllib.parse
import zipfile

from benchmark_cpu import cpu_capacity, throttling, throttle_delta
from check_regions import check_terrain
from test_chunk_server import write
from server_artifacts import download

MC = "1.21.1"
NEO = "21.1.269"
PAPER_SHA = "39bd8c00b9e18de91dcabd3cc3dcfa5328685a53b7187a2f63280c22e2d287b9"
PAPER = f"https://fill-data.papermc.io/v1/objects/{PAPER_SHA}/paper-{MC}-133.jar"
PURPUR = "https://api.purpurmc.org/v2/purpur/1.21.1/2329"
NEO_URL = f"https://maven.neoforged.net/releases/net/neoforged/neoforge/{NEO}/neoforge-{NEO}-installer.jar"
ENABLED = "Moonrise chunk scheduler, region I/O and Starlight enabled"
SOURCES = ("original", "fixed", "paper", "purpur", "neoforge", "youer")


def paperclip(root, flavor):
    if flavor == "paper":
        download(PAPER, root / "server.jar", PAPER_SHA)
    else:
        download(PURPUR + "/download", root / "server.jar", "30403cf54f981f16e1403f172645e82d3e4a59ad6c9f1d8e98df99edb1f8ae4c")
    with zipfile.ZipFile(root / "server.jar") as archive:
        digest, url, filename = archive.read("META-INF/download-context").decode().strip().split()
        if (urllib.parse.urlsplit(url).hostname not in ("piston-data.mojang.com", "launcher.mojang.com")
                or Path(filename).name != filename):
            raise ValueError("Invalid Paperclip download context")
        download(url, root / "cache" / filename, digest)


def install_neo(root):
    digest = "055acc0e97ab089923f47359a3d1395e11a5e571fe152ace0af1f27745d3696c"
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
    if driver is not None:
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
        if kind not in {"batch", "hot", "collision", "tick", "warmup", "coverage", "settle", "workers", "stream", "session", "progress", "done"}:
            continue
        row = dict(kind=kind)
        for item in items:
            key, value = item.split("=", 1)
            row[key] = value if key == "phase" else float(value)
        rows.append(row)
    return rows


def sample_group(methods):
    # Assign a sample once, to the nearest identifiable subsystem. Caller
    # chains are also retained so ambiguous matches can be inspected.
    for name in methods:
        if ".FlowingFluid." in name or ".LiquidBlock." in name:
            return "fluid"
        if any(part in name for part in (".ChunkSerializer.write", ".SerializableChunkData.copyOf",
                ".SerializableChunkData.write", ".NewChunkHolder.save", ".PalettedContainer.pack",
                ".SectionPalettes.write", ".LevelChunkSection.write", ".ChunkMap.save")):
            return "save"
        if any(part in name for part in (".ChunkSerializer.read", ".SerializableChunkData.read",
                ".SectionPalettes.blocks", ".LevelChunkSection.recalcBlockCounts",
                ".ChunkLoadTask$", ".PalettedContainer.unpack", ".SectionPalettes$BiomeReader.")):
            return "load"
        if ".starlight." in name or ".lighting." in name:
            return "light"
        if ".LevelChunk.postProcessGeneration" in name:
            return "postprocess"
        if name.startswith(("ci.benchmark.", "org.bukkit.plugin.", "io.papermc.paper.plugin.")):
            return "plugin"
        if any(part in name for part in (".scheduling.", "TicketLevelPropagator", ".DistanceManager.",
                                         ".ChunkHolderManager.", ".MoonriseBridge")):
            return "scheduler"
    return "other"


def profile(path, require_worker=True, stream=None):
    # Only retain aggregated method names and counts.
    events = "jdk.ExecutionSample," + ("youer.StreamBoundary" if stream else "jdk.ObjectAllocationSample")
    output = subprocess.check_output(["jfr", "print", "--json", "--stack-depth", "32" if stream else "14",
                                      "--events", events, str(path)], timeout=120)
    samples = json.loads(output)["recording"]["events"]
    del output
    if stream:
        # jfr print orders events by end time. Both boundary events and CPU
        # samples are instantaneous. Exclude warm-up, unload tail and dump.
        marks = [(i, e["values"]["start"]) for i, e in enumerate(samples) if e["type"] == "youer.StreamBoundary"]
        if [start for _, start in marks] != [True, False]:
            raise AssertionError(f"Missing stream boundaries {marks}")
        samples = samples[marks[0][0]+1:marks[1][0]]
    categories = defaultdict(Counter)
    sampled_threads = set()
    for event in samples:
        value = event["values"]
        if event["type"] == "jdk.ObjectAllocationSample":
            # The first weight of an existing thread can span allocations before
            # recording started. Exclude that partial interval from site rankings.
            tid = (value.get("eventThread") or {}).get("javaThreadId")
            if tid is None:
                continue
            if tid not in sampled_threads:
                sampled_threads.add(tid)
                continue
        frames = (value.get("stackTrace") or {}).get("frames") or []
        if not frames:
            continue
        def name(frame):
            method = frame["method"]
            return method["type"]["name"].replace("/", ".") + "." + method["name"]
        if event["type"] == "jdk.ExecutionSample":
            thread = (value.get("sampledThread") or {}).get("javaName") or "other"
            group = "main" if thread == "Server thread" else "worker" if "Worker" in thread else "other"
            methods = list(map(name, frames))
            if stream and group == "main":
                group_name = sample_group(methods)
                categories["main_groups"][group_name] += 1
                categories["group_" + group_name][" <- ".join(methods[:5])] += 1
            categories[group + "_leaf"][methods[0]] += 1
            if methods[0].startswith(("java.lang.ThreadLocal", "java.lang.InheritableThreadLocal")):
                owners = [m for m in methods if not m.startswith(("java.lang.ThreadLocal", "java.lang.InheritableThreadLocal"))]
                categories[group + "_thread_local_caller"][" <- ".join(owners[:3]) or "truncated"] += 1
            if len(methods) >= 3:
                categories[group + "_stack"][" <- ".join(methods[:3])] += 1
            if group == "main" and any("ChunkEntitySlices$EntityCollectionBySection.getEntities" in m for m in methods[:3]):
                categories["main_entity_predicate"][" <- ".join(methods[:10])] += 1
            if group == "main" and any(".attributes.Attribute" in m for m in methods[:4]):
                categories["main_attribute"][" <- ".join(methods[:14])] += 1
            categories[group + "_inclusive"].update(set(methods))
            if len(methods) > 1:
                categories[group + "_caller"][methods[1] + " -> " + methods[0]] += 1
        else:
            categories["allocation_bytes"][value["objectClass"]["name"]] += value["weight"]
            thread = (value.get("eventThread") or {}).get("javaName") or "other"
            code = ("ca.spottedleaf.", "net.minecraft.", "net.neoforged.", "org.bukkit.",
                    "com.mohistmc.", "org.spigotmc.", "io.papermc.")
            callers = (method for method in map(name, frames) if method.startswith(code))
            caller = next(callers, None)
            if caller:
                parent = next((method for method in callers if method != caller), None)
                if parent:
                    categories["allocation_call_bytes"][parent + " -> " + caller] += value["weight"]
                categories["allocation_site_bytes"][caller] += value["weight"]
                if thread == "Server thread":
                    categories["main_allocation_site_bytes"][caller] += value["weight"]
                elif "Worker" in thread:
                    categories["worker_allocation_site_bytes"][caller] += value["weight"]
    if not categories.get("main_leaf") or (require_worker and not categories.get("worker_leaf")):
        raise RuntimeError(f"No usable profile in {path.name}")
    result = {}
    for key, counts in sorted(categories.items()):
        result[key] = {"total": counts.total(), "top": counts.most_common(30)}
        print("PROFILE", path.stem, key, counts.total(), counts.most_common(3 if key.startswith("group_") else 10), flush=True)
    if stream:
        total = categories["main_leaf"].total()
        if total != categories["main_groups"].total():
            raise AssertionError("Overlapping profile groups")
        estimates = {key: round(stream["main_ms"] * count / total / stream["targets"], 5)
                     for key, count in categories["main_groups"].items()}
        print("PROFILE MAIN ESTIMATE ms/target", total, estimates, flush=True)
        result["main_estimate_ms_target"] = estimates
    return result


def run(root, launch, flavor, phase, args, settings=(), terrain=False, clients=None):
    budget = args.capacity = cpu_capacity()
    # All downloads finished. The server sees localhost only through Java's resolver.
    cmd = ["java", "-Xms4G", "-Xmx4G", "-XX:ActiveProcessorCount=4", "-XX:+UseG1GC",
           f"-Dbench.cpuBudget={budget['effective']}",
           "-Djava.awt.headless=true", "-Dterminal.jline=false", "-Dterminal.ansi=false",
           "-Duser.language=en", "-Duser.country=US",
           *settings, "-Dbench.terrain=" + str(terrain).lower(), "-Dbench.profile=" + str(args.profile).lower(), "-Dbench.phase=" + phase, f"-Dbench.rounds={args.rounds}", f"-Dbench.side={args.side}",
           "-Djdk.net.hosts.file=" + str(root / "hosts"), *launch, "nogui"]
    if args.profile:
        cmd[1:1] = ["-XX:+UnlockDiagnosticVMOptions", "-XX:+DebugNonSafepoints"]
    if budget["pinned"]:
        cmd = ["taskset", "--cpu-list", ",".join(map(str, budget["pinned"])), *cmd]
    before = throttling()
    log = root / (phase + ".log")
    with log.open("wb") as stream:
        process = subprocess.Popen(cmd, cwd=root, stdin=subprocess.PIPE, stdout=stream, stderr=subprocess.STDOUT,
                                   start_new_session=True)
        client_failure = None
        try:
            if clients is not None:
                try:
                    clients.supervise(process, log)
                except Exception as error:
                    client_failure = error
                    if process.poll() is None:
                        try:
                            process.stdin.write(b"stop\n")
                            process.stdin.flush()
                        except BrokenPipeError:
                            pass
            process.wait(timeout=70 if clients is not None else (1200 if phase == "write" and args.rounds >= 16 else 540))
        except subprocess.TimeoutExpired:
            os.killpg(process.pid, signal.SIGQUIT)
            try:
                process.wait(timeout=3)
            except subprocess.TimeoutExpired:
                os.killpg(process.pid, signal.SIGKILL)
                process.wait()
        finally:
            process.stdin.close()
    args.resources = {"capacity": budget, "group_throttling": throttle_delta(before)}
    print("BENCH CPU", flavor, phase, args.resources, flush=True)
    output = log.read_text(encoding="utf-8", errors="replace")
    rows = parse(output)
    for line in output.splitlines():
        if "CHUNK_BENCH " in line:
            print(line.split("CHUNK_BENCH ", 1)[1][:440])
        if "worker threads," in line and "I/O threads" in line:
            print(line[:200])
        if "TERRAIN " in line or "PLAYER_BENCH " in line:
            print(line[:300])
    completed = f"TERRAIN PASS {phase}" in output if terrain else rows and rows[-1]["kind"] == "done"
    if clients is not None:
        completed = clients.success_marker in output and client_failure is None
    if (process.returncode or not completed
            or (flavor == "youer" and ENABLED not in output)
            or any(error in output for error in ("Exception stopping the server", "Failed to save chunk", "Incomplete region flush",
                                                "Failed to write chunk", "Incomplete chunk save", "Exception in server tick loop",
                                                "Failed to read chunk", "CHUNK_BENCH FAIL"))):
        print(output[-3800:])
        if (at := output.rfind('"Server thread"')) >= 0:
            print(output[at:at + 4400])
        for line in output.splitlines():
            if "Caused by:" in line or "ERROR]" in line or "CHUNK_BENCH" in line:
                print(line[:480])
        if client_failure is not None:
            raise client_failure
        raise RuntimeError(f"{phase} startup or workload failed, exit={process.returncode}")
    if clients is not None:
        return output
    if terrain:
        return (root / (phase + ".tsv")).read_text().splitlines()
    if phase in ("stream", "verify"):
        return rows
    for kind in ("batch", "hot", "collision", "coverage", "settle"):
        section = [r for r in rows if r["kind"] == kind]
        if len(section) != args.rounds:
            raise RuntimeError(f"{kind} returned {len(section)} samples")
    return rows


def worker_settings(output, settings):
    paper = re.search(r"Chunk system is using (\d+) I/O threads, (\d+) worker threads, and population gen parallelism of (\d+)", output)
    if paper:
        return dict(io=int(paper[1]), workers=int(paper[2]), population=int(paper[3]))
    youer = re.search(r"Youer is using (\d+) worker threads, (\d+) I/O threads", output)
    if youer:
        count = int(youer[1])
        return dict(io=int(youer[2]), workers=count, population=count if "-Dyouer.parallelPopulation=true" in settings else 1)
    return {}


def callback_evidence(output):
    """Report only failures emitted by the fixture, preserving the original error."""
    found = []
    for line in output.splitlines():
        if "CHUNK_BENCH rejected phase=" not in line and "CHUNK_BENCH FAIL phase=" not in line:
            continue
        detail = line.split("CHUNK_BENCH ", 1)[1][:512]
        match = re.search(r"worldLoaded=false order\(request,load,unload,callback\)=(\d+),(\d+),(\d+),(\d+)", detail)
        confirmed = False
        if match:
            start, load, unload, callback = map(int, match.groups())
            confirmed = 0 < start < load < unload < callback
        found.append(dict(detail=detail, unloaded_before_callback=confirmed))
    return found


def job_summary(lines):
    if path := os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(path, "a", encoding="utf-8") as out:
            print("\n".join(lines), file=out)


def summarize(rows, capacity):
    if rows[-1]["errors"]:
        return {"invalid": int(rows[-1]["errors"])}
    def median(kind, field):
        return round(statistics.median(r[field] for r in rows if r["kind"] == kind), 3)
    batches = [r for r in rows if r["kind"] == "batch"]
    count = sum(r["unique"] for r in batches)
    elapsed = sum(r["elapsed_ms"] for r in batches)
    settle = [r for r in rows if r["kind"] == "settle"]
    if any(r["hold_ticks"] and (r["phase"] != f'hold-{int(r["hold_ticks"])}'
                                or r["timed_releases"] != batches[i]["unique"]) for i, r in enumerate(settle)):
        raise AssertionError("Incomplete fixed-duration ticket batch")
    if any(r["ticks"] < 12 or r["observed_ms"] - r["removed_ms"] < 599.998 for r in settle):
        raise AssertionError("Short post-release observation window")
    cost_floor = sum(max(r["cpu_ms"] / capacity["effective"], r["main_ms"]) for r in batches)
    workers = [r for r in rows if r["kind"] == "workers"]
    worker_summary = {}
    if workers:
        if len(workers) != len(batches):
            raise AssertionError("Missing worker CPU readings")
        worker_summary = {"worker_cpu_ms_chunk": round(sum(r["cpu_ms"] for r in workers) / count, 3),
                          "worker_utilization": round(sum(r["cpu_ms"] / r["count"] for r in workers) / elapsed, 4)}
    return {**worker_summary, "chunks_s": round(1000 * count / elapsed, 3), "median_chunks_s": median("batch", "rate"),
            "median_batch_p95_ms": median("batch", "p95_ms"), "median_gap95_ms": median("batch", "gap95_ms"),
            "tick_gap_max_ms": max(r["gapmax_ms"] for r in rows if r["kind"] == "batch"),
            "pinned_tick95_ms": median("tick", "p95_ms"), "hot_ns": median("hot", "ns_per_op"),
            "hot_bytes": median("hot", "bytes_per_op"), "cores": median("batch", "cores"),
            "full_loads": int(rows[-1]["full_loads"]), "new_loads": int(rows[-1]["new_loads"]),
            "core": int(rows[-1]["core"]), "ring1": int(rows[-1]["ring1"]), "ring2": int(rows[-1]["ring2"]),
            "repeated": int(rows[-1]["repeated"]), "targets": int(rows[-1]["targets"]),
            "through_release_s": round(1000 * count / sum(r["removed_ms"] for r in settle), 3),
            "through_observation_s": round(1000 * count / sum(r["observed_ms"] for r in settle), 3),
            "cpu_through_release_ms_chunk": round(sum(r["removed_cpu_ms"] for r in settle) / count, 3),
            "cpu_observed_ms_chunk": round(sum(r["observed_cpu_ms"] for r in settle) / count, 3),
            "main_observed_ms_chunk": round(sum(r["observed_main_ms"] for r in settle) / count, 3),
            "loads_observed": int(sum(r["observed_full"] for r in settle)),
            "median_at_callbacks": median("coverage", "at_callbacks"),
            "loads_at_callbacks": int(sum(r["at_callbacks"] for r in rows if r["kind"] == "coverage")),
            "loads_before_release": int(sum(r["before_release"] for r in rows if r["kind"] == "coverage")),
            "release_tail_ms": median("coverage", "tail_ms"),
            "median_before_release": median("coverage", "before_release"),
            "median_callbacks_ms": median("coverage", "callbacks_ms"),
            "cpu_bound_rate": round(1000 * count / max(.001, cost_floor), 3),
            "cpu_floor_fraction": round(cost_floor / elapsed, 4),
            "main_bytes_chunk": round(sum(r["main_bytes"] for r in batches) / count),
            "cpu_ms_chunk": round(sum(r["cpu_ms"] for r in batches) / count, 3),
            "main_ms_chunk": round(sum(r["main_ms"] for r in batches) / count, 3),
            "collision_ns": median("collision", "ns_per_op"), "collision_bytes": median("collision", "bytes_per_op")}


def parse_comparison(parser):
    parser.add_argument("--compare-workers", type=int, choices=(1, 3, 4),
                        help="Pair this JVM worker count against two workers on the same Youer JAR")
    args = parser.parse_args()
    if args.compare_workers:
        if args.control or args.pairs % 2:
            parser.error("--compare-workers needs even pairs and no --control")
        args.control = args.youer
    return args


def check_worker_samples(rows, expected, rounds, label):
    observed = [row["count"] for row in rows if row["kind"] == "workers"]
    if observed != [expected] * rounds:
        raise AssertionError(f"Unexpected live worker count {label}: {observed}")


def paired_settings(candidate, control, options):
    if not candidate:
        return options, 2
    count = 2 if control else candidate
    return options + (f"-DMoonrise.WorkerThreadCount={count}", "-Dbench.workerCpu=true"), count


def verify_pair(first, second, workers):
    if workers and first != second:
        raise AssertionError("Worker comparisons must use the same binary")
    if not workers and first == second:
        raise AssertionError("Identical binaries in paired comparison")


def compare_builds(args, results):
    """Use independent worlds for generation or copies of a common read fixture."""
    driver, = args.drivers
    phases = ["write"] if args.generation else ["read"]
    if args.direct:
        phases.append("direct")
    if args.resident:
        phases.append("resident")
    phases.extend(f"hold-{n}" for n in args.hold_ticks)
    kind = "GEN" if args.generation else "READ"
    metrics = ("chunks_s", "through_release_s", "through_observation_s", "cpu_observed_ms_chunk", "cpu_ms_chunk", "main_ms_chunk", "main_bytes_chunk", "loads_at_callbacks",
               "loads_before_release", "median_callbacks_ms", "median_batch_p95_ms", "median_gap95_ms")
    options = ("-Dbench.support=true",)
    results["environment"]["pairs"] = args.pairs
    results["environment"]["control"] = os.environ.get("CONTROL_SHA")
    results["environment"]["candidate"] = os.getenv("CANDIDATE_SHA", os.getenv("GITHUB_SHA"))
    results["environment"]["generation"] = args.generation
    with tempfile.TemporaryDirectory(prefix="youer-pairs-") as directory:
        base = Path(directory)
        seed = base / "prepare"
        if not args.generation:
            launch, digest = install(seed, "youer", driver, args)
            rows = run(seed, launch, "youer", "write", args, options)
            if rows[-1]["errors"]:
                raise AssertionError("Invalid source world")
            results["source"] = dict(sha256=digest, raw=rows,
                                     verified_chunks=check_terrain(seed / "workload", args.rounds, args.side))
        for pair in range(args.pairs):
            reverse = bool(pair % 2) != args.reverse
            for phase in (phases[::-1] if reverse else phases):
                for variant in (("current", "control") if reverse else ("control", "current")):
                    label = f"{phase}/{pair}/{variant}"
                    params = argparse.Namespace(**vars(args))
                    if variant == "control":
                        params.youer = args.control
                    with tempfile.TemporaryDirectory(dir=base) as scratch:
                        root = Path(scratch) / "server"
                        launch, digest = install(root, "youer", driver, params)
                        if phase != "write":
                            shutil.copytree(seed / "workload", root / "workload")
                        settings, expected = paired_settings(args.compare_workers, variant == "control", options)
                        rows = run(root, launch, "youer", phase, params, settings)
                        threads = worker_settings((root / (phase + ".log")).read_text(errors="replace"), settings)
                        if threads != {"workers": expected, "io": 1, "population": 1} or rows[-1]["errors"]:
                            raise AssertionError(f"Unmatched configuration or invalid workload {label} {threads}")
                        if args.compare_workers:
                            check_worker_samples(rows, expected, args.rounds, label)
                        result = dict(sha256=digest, threads=threads, summary=summarize(rows, params.capacity),
                                      resources=params.resources, raw=rows)
                        if phase == "write":
                            result["verified_chunks"] = check_terrain(root / "workload", args.rounds, args.side)
                        results["results"][label] = result
                        print(kind, "RESULT", label, result["summary"], flush=True)
                        Path("benchmark-results.json").write_text(json.dumps(results, indent=2) + "\n")
        for phase in phases:
            for i in range(args.pairs):
                verify_pair(results["results"][f"{phase}/{i}/control"]["sha256"],
                            results["results"][f"{phase}/{i}/current"]["sha256"], args.compare_workers)
            for metric in metrics:
                ratios = []
                for i in range(args.pairs):
                    a, b = [results["results"][f"{phase}/{i}/{variant}"]["summary"][metric]
                            for variant in ("current", "control")]
                    if b:
                        ratios.append(round(a / b, 4))
                if ratios:
                    print(kind, "PAIRED", phase, metric, "current/control", ratios, "median", round(statistics.median(ratios), 4))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--accept-eula", required=True, action="store_true",
                        help="You must have agreed to https://aka.ms/MinecraftEULA")
    parser.add_argument("--youer", type=Path, required=True)
    parser.add_argument("--control", type=Path, help="Compare two Youer builds in paired trials")
    parser.add_argument("--generation", action="store_true", help="Pair fresh world generation instead of restarts")
    parser.add_argument("--pairs", type=int, default=4, choices=(2, 4, 6, 8))
    parser.add_argument("--original", type=Path)
    parser.add_argument("--fixed", type=Path)
    parser.add_argument("--fixtures", type=Path, required=True)
    parser.add_argument("--servers", choices=SOURCES, nargs="+", default=SOURCES)
    parser.add_argument("--drivers", choices=("bukkit", "neo"), nargs="+", default=("bukkit", "neo"))
    parser.add_argument("--side", type=int, default=10, choices=range(5, 17))
    parser.add_argument("--rounds", type=int, default=5, choices=range(3, 21))
    parser.add_argument("--original-neo-only", action="store_true",
                        help="Omit the original broken Bukkit async API (see run 52131541553)")
    parser.add_argument("--profile", action="store_true", help="Collect JFR method and allocation samples during batches")
    parser.add_argument("--support", action="store_true", help="Pre-generate the ticket footprint after write timing and require zero fresh loads on restart")
    parser.add_argument("--direct", action="store_true", help="Replay Bukkit reads on a copy of the pre-read world without plugin tickets")
    parser.add_argument("--hold-ticks", type=int, nargs="+", choices=(1, 5, 20), default=[],
                        help="Measure Bukkit tickets released individually N ticks after their callbacks")
    parser.add_argument("--matched-only", action="store_true", help="Use only matched 2-worker Paper and Purpur")
    parser.add_argument("--resident", action="store_true", help="Hold tickets until both rings are FULL and the centre square is entity-ticking")
    parser.add_argument("--reverse", action="store_true", help="Reverse server and read-phase order on a repeat run")
    parser.add_argument("--matched", action="store_true", help="Also test Paper and Purpur with two verified worker threads")
    parser.add_argument("--tune", action="store_true", help="Compare worker counts using the same server binary")
    args = parse_comparison(parser)
    if args.hold_ticks and (not args.support or "bukkit" not in args.drivers or args.tune
                            or len(args.hold_ticks) != len(set(args.hold_ticks))):
        parser.error("--hold-ticks needs unique durations, --support and a Bukkit driver without --tune")
    if args.matched_only and not args.matched:
        parser.error("--matched-only requires --matched")
    if args.resident and not args.support:
        parser.error("--resident requires --support to verify zero fresh terrain")
    metadata = dict(platform=platform.platform(), cpu_count=os.cpu_count(), capacity=cpu_capacity(),
                    seed=417109, profiled=args.profile, prepared=args.support,
                    commit=os.getenv("GITHUB_SHA"), rounds=args.rounds, side=args.side,
                    reverse=args.reverse, resident=args.resident, direct=args.direct, matched=args.matched,
                    hold_ticks=args.hold_ticks, matched_only=args.matched_only,
                    drivers=args.drivers, servers=args.servers, tuning=args.tune, original_neo_only=args.original_neo_only,
                    compare_workers=args.compare_workers,
                    java=subprocess.check_output(["java", "-version"], stderr=subprocess.STDOUT, text=True))
    if Path("/proc/cpuinfo").exists():
        metadata["cpu"] = next(line for line in Path("/proc/cpuinfo").read_text().splitlines() if line.startswith("model name"))
    print("BENCH ENV", metadata, flush=True)
    if args.generation and not args.control:
        parser.error("--generation requires --control")
    if args.control:
        if (not args.support or args.matched or args.tune or args.profile
                or len(args.drivers) != 1 or list(args.servers) != ["youer"]):
            parser.error("--control requires a single driver, --servers youer --support and ordinary JVM settings")
        if (args.generation or "neo" in args.drivers) and (args.direct or args.resident or args.hold_ticks):
            parser.error("--direct and --resident apply only to paired Bukkit reads")
    results = {"environment": metadata, "results": {}}
    if args.control:
        compare_builds(args, results)
        return
    failures = []
    for driver in args.drivers:
        candidates = [(flavor, "", ()) for flavor in args.servers]
        if args.matched and driver == "bukkit":
            if args.matched_only:
                candidates = [entry for entry in candidates if entry[0] not in ("paper", "purpur")]
            for flavor in ("purpur", "paper"):
                if flavor in args.servers:
                    candidates.append((flavor, "/2-workers", ()))
        if args.tune:
            candidates = [("youer", "/default", ())]
            for workers, parallel in ((1, False), (3, False), (4, False), (2, True), (3, True), (4, True)):
                settings = (f"-DMoonrise.WorkerThreadCount={workers}", f"-Dyouer.parallelPopulation={str(parallel).lower()}")
                candidates.append(("youer", f"/{workers}-worker-parallel-{parallel}", settings))
        if args.reverse != (args.tune and driver == "neo"):
            candidates.reverse()
        for flavor, suffix, settings in candidates:
            if (driver == "bukkit" and flavor == "neoforge") or (driver == "neo" and flavor in ("paper", "purpur")):
                continue
            if args.original_neo_only and flavor == "original" and driver == "bukkit":
                print("BENCH SKIP bukkit/original: invalid async results in run 52131541553")
                continue
            if flavor in ("original", "fixed") and getattr(args, flavor) is None:
                continue
            if args.support:
                settings = (*settings, "-Dbench.support=true")
            if args.tune:
                settings = (*settings, "-Dbench.workerCpu=true")
            label = f"{driver}/{flavor}{suffix}"
            print("BENCH START", label, flush=True)
            result = results["results"][label] = {}
            try:
                with tempfile.TemporaryDirectory(prefix="youer-benchmark-") as directory:
                    root = Path(directory) / "server"
                    launch, result["jar_sha256"] = install(root, flavor, driver, args)
                    matched = suffix == "/2-workers"
                    if matched:
                        # Keep Paper's global executor settings identical to its default run.
                        with (root / "config/paper-global.yml").open("a", encoding="utf-8") as config:
                            config.write("chunk-system:\n  worker-threads: 2\n  io-threads: 1\n")
                    phases = ["read"]
                    if driver == "bukkit":
                        if args.direct:
                            phases.append("direct")
                        if args.resident:
                            phases.append("resident")
                        phases.extend(f"hold-{n}" for n in args.hold_ticks)
                    if args.reverse:
                        phases.reverse()
                    backup = Path(directory) / "pre-read"
                    for phase in ("write", *phases):
                        if phase != "write" and len(phases) > 1:
                            if phase == phases[0]:
                                (root / "workload").rename(backup)
                            else:
                                (root / "workload").rename(Path(directory) / ("after-" + phases[phases.index(phase) - 1]))
                            shutil.copytree(backup, root / "workload")
                        log = root / (phase + ".log")
                        try:
                            rows = run(root, launch, flavor, phase, args, settings)
                        finally:
                            if log.is_file():
                                output = log.read_text(errors="replace")
                                threads = worker_settings(output, settings)
                                if issues := callback_evidence(output):
                                    result.setdefault("failures", {})[phase] = dict(threads=threads, callbacks=issues)
                        if phase == "write" and args.support and not rows[-1]["errors"]:
                            result["verified_chunks"] = check_terrain(root / "workload", args.rounds, args.side)
                        if (matched or (flavor == "youer" and not args.tune)) and (
                                threads.get("workers") != 2 or threads.get("io") != 1):
                            raise AssertionError(f"Unverified worker settings {label}: {threads}")
                        if args.tune:
                            requested = next((int(s.split("=")[1]) for s in settings if s.startswith("-DMoonrise.WorkerThreadCount=")), 2)
                            if threads.get("workers") != requested or threads.get("io") != 1:
                                raise AssertionError(f"Unverified tuning pool {label}: {threads}")
                            check_worker_samples(rows, requested, args.rounds, label)
                        result[phase] = {"summary": summarize(rows, args.capacity), "raw": rows,
                                         "threads": threads, "resources": args.resources}
                        print("BENCH RESULT", label, phase, result[phase]["summary"], flush=True)
                        if args.profile:
                            result[phase]["profile"] = profile(root / (phase + ".jfr"))
                        if rows[-1]["errors"]:
                            failures.append(label + "/" + phase)
                            # Read phases start from independent copies of the validated write.
                            if phase == "write":
                                break
            except Exception as error:
                result["error"] = repr(error)
                print("BENCH ERROR", label, repr(error), flush=True)
                failures.append(label)
            finally:
                filename = ("profile-results.json" if args.profile else "tuning-results.json" if args.tune
                            else "ticket-results.json" if args.hold_ticks else "benchmark-results.json")
                Path(filename).write_text(json.dumps(results, indent=2) + "\n")
    columns = {"write": "Generate", "read": "Read"}
    if args.direct:
        columns["direct"] = "Direct"
    if args.resident:
        columns["resident"] = "Resident"
    for ticks in args.hold_ticks:
        columns[f"hold-{ticks}"] = f"Hold {ticks}t"
    report = ["## Valid chunk throughput per second", "",
              "| Engine | " + " | ".join(columns.values()) + " | Confirmed unloads before callback |",
              "|---|" + "---:|" * (len(columns) + 1)]
    for engine, row in results["results"].items():
        fields = []
        for phase in columns:
            value = row.get(phase, {}).get("summary", {}).get("chunks_s")
            failed = (engine in failures and value is None) or engine + "/" + phase in failures
            fields.append("failed" if failed else ("—" if value is None else str(value)))
        confirmed = sum(e["unloaded_before_callback"] for group in row.get("failures", {}).values()
                        for e in group["callbacks"])
        report.append("| " + " | ".join([engine, *fields, str(confirmed)]) + " |")
    if failures:
        report.extend(["", "Failed runs (no retries): " + ", ".join(failures)])
    job_summary(report)
    if failures:
        raise SystemExit(f"Incomplete or invalid runs: {failures}")


if __name__ == "__main__":
    main()
