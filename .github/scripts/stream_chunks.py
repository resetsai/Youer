"""Replay the same prebuilt region bytes in sequential loopback JVMs with a sliding window."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import statistics
import tempfile

from benchmark_chunks import install, profile, run, worker_settings
from check_regions import check_terrain


def setup(root, flavor, args):
    launch, digest = install(root, flavor, "bukkit", args)
    if flavor in ("paper", "purpur"):
        with (root / "config/paper-global.yml").open("a") as out:
            out.write("chunk-system:\n  worker-threads: 2\n  io-threads: 1\n")
    return launch, digest


def fixture(directory, args, results):
    # A single server prepares all targets. Share region data only, not the server's
    # level.dat, world UUID, plugin metadata or configuration with other loaders.
    root, snapshot = directory / "producer", directory / "snapshot"
    launch, jar = setup(root, "paper", args)
    rows = run(root, launch, "paper", "write", args, ("-Dbench.support=true",))
    if any(row.get("errors", 0) for row in rows):
        raise AssertionError("Invalid fixture generation")
    content = hashlib.sha256()
    for name in ("region", "entities", "poi"):
        source = root / "workload" / name
        for path in sorted((*source.glob("r.*.mca"), *source.glob("c.*.mcc"))):
            _, x, z, ext = path.name.split(".")
            shift = 5 if ext == "mcc" else 0
            if (int(x) >> shift) < 5 or (int(z) >> shift) < 5:
                continue
            folder = snapshot / name
            folder.mkdir(parents=True, exist_ok=True)
            content.update(f"{name}/{path.name}\0".encode())
            content.update(hashlib.sha256(path.read_bytes()).digest())
            shutil.copyfile(path, folder / path.name)
    results["fixture"] = {"jar": jar, "sha256": content.hexdigest(),
                          "verified": check_terrain(snapshot, args.rounds, args.side)}
    print("STREAM FIXTURE", results["fixture"], flush=True)
    return snapshot


def measure(directory, snapshot, args, flavor, reverse, unload):
    with tempfile.TemporaryDirectory(dir=directory) as tmp:
        root = Path(tmp) / "server"
        launch, jar = setup(root, flavor, args)
        shutil.copytree(snapshot, root / "workload")
        settings = ("-Dbench.reverse=" + str(reverse).lower(), "-Dbench.unload=" + str(unload).lower(),
                    f"-Dbench.window={args.window}")
        rows = run(root, launch, flavor, "stream", args, settings)
        threads = worker_settings((root / "stream.log").read_text(errors="replace"), settings)
        if threads.get("workers") != 2 or threads.get("io") != 1:
            raise AssertionError(f"Unmatched threads {flavor}: {threads}")
        if len(rows) != 6 or rows[-1].get("errors") != 0:
            raise AssertionError(f"Incomplete stream {flavor}")
        for stage, row in enumerate(rows[:-1]):
            expected = 20 if ((stage in (2, 3)) ^ reverse) else 5
            if (row["kind"] != "stream" or row["stage"] != stage or row["hold"] != expected
                    or row["callbacks"] != 1024 or row["removed"] != 1024
                    or not 0 < row["steady_ms"] <= row["elapsed_ms"] <= row["release_ms"] < row["observed_ms"]
                    or not 1024 <= row["full"] - row["repeats"] <= 1600):
                raise AssertionError(f"Invalid stream row {row}")
        result = {"sha256": jar, "threads": threads, "warmup": rows[0], "samples": rows[1:-1]}
        if args.profile:
            result["profile"] = profile(root / "stream.jfr", require_worker=False)
        return result


def summarize(data, unload, servers, window):
    # Retain complete multi-server comparisons and report each independent matched pair.
    # A failed trial must never be treated as a zero, repeated or silently dropped.
    grouped = {}
    for trial in data:
        if trial["unload"] == unload:
            grouped.setdefault(trial["pair"], {})[trial["flavor"]] = trial["samples"]
    pairs = [samples for samples in grouped.values() if all(server in samples for server in servers)]
    for hold in (5, 20):
        for other in servers[1:]:
            valid = {index: pair for index, pair in grouped.items() if "youer" in pair and other in pair}
            def total(pair, flavor, field):
                return sum(r[field] for r in pair[flavor] if r["hold"] == hold)
            print("STREAM PAIRED youer/", other, "unload", unload, "hold", hold, "pairs", sorted(valid), {
                field: [round(total(valid[i], other, field) / total(valid[i], "youer", field), 4) for i in sorted(valid)]
                for field in ("steady_ms", "elapsed_ms", "release_ms", "observed_ms", "observed_cpu_ms",
                              "observed_main_ms", "main_bytes")}, flush=True)
            for name in ("youer", other):
                if valid:
                    print("STREAM MATCHED", name, "vs", other if name == "youer" else "youer",
                          "unload", unload, "hold", hold, "stages", 2 * len(valid), "steady_s",
                          round((1024 - 2 * window) * 2 * len(valid) * 1000 /
                                sum(total(p, name, "steady_ms") for p in valid.values()), 3), flush=True)
    for flavor in servers:
        samples = [sample for pair in pairs for sample in pair[flavor]]
        for hold in (5, 20):
            rows = [s for s in samples if s["hold"] == hold]
            if not rows:
                continue
            count = 1024 * len(rows)
            def rate(key, n=count):
                return round(n * 1000 / sum(s[key] for s in rows), 3)
            def average(key):
                return round(sum(s[key] for s in rows) / count, 4)
            print("STREAM RESULT", flavor, "unload", unload, "hold", hold, {
                "stages": len(rows), "targets": count, "steady_s": rate("steady_ms", (1024 - 2 * window) * len(rows)),
                "callbacks_s": rate("elapsed_ms"), "release_s": rate("release_ms"),
                "observation_s": rate("observed_ms"), "observed_cpu_ms_chunk": average("observed_cpu_ms"),
                "observed_main_ms_chunk": average("observed_main_ms"), "main_bytes_chunk": average("main_bytes"),
                "full": sum(r["full"] for r in rows), "repeats": sum(r["repeats"] for r in rows),
                **{k: round(statistics.median(r[k] for r in rows), 3)
                   for k in ("gap95_ms", "callback95_ms", "hold50_ms", "hold95_ms", "peak", "dispatch_ms",
                             "hits", "resident", "unloaded", "late_full", "late_unloaded")}}, flush=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--accept-eula", required=True, action="store_true", help="Accept https://aka.ms/MinecraftEULA")
    parser.add_argument("--youer", type=Path, required=True)
    parser.add_argument("--fixtures", type=Path, required=True)
    parser.add_argument("--control", type=Path)
    parser.add_argument("--window", type=int, default=128, choices=(32, 64, 128, 256))
    parser.add_argument("--pairs", type=int, default=2, choices=(2, 4))
    parser.add_argument("--profile", action="store_true", help="Collect method and allocation samples after warmup")
    parser.add_argument("--lifetime", choices=("both", "ticket", "unload"), default="both")
    args = parser.parse_args()
    args.rounds, args.side = 20, 16
    profiling = args.profile
    args.profile = False
    servers = ["youer", "control"] if args.control else ["youer", "paper", "purpur"]
    results = {"trials": [], "failures": [], "window": args.window, "profiled": profiling, "lifetime": args.lifetime}
    print("STREAM WINDOW", args.window, flush=True)
    with tempfile.TemporaryDirectory(prefix="youer-stream-") as tmp:
        directory = Path(tmp)
        snapshot = fixture(directory, args, results)
        args.profile = profiling
        for unload in {"both": (False, True), "ticket": (False,), "unload": (True,)}[args.lifetime]:
            for pair in range(args.pairs):
                reverse = bool(pair % 2)
                offset = (pair // 2 + int(unload)) % len(servers)
                order = servers[offset:] + servers[:offset]
                for flavor in (order[::-1] if reverse ^ unload else order):
                    print("STREAM START", flavor, pair, "unload", unload, flush=True)
                    try:
                        trial = measure(directory, snapshot, args, flavor, reverse, unload)
                        results["trials"].append(dict(trial, flavor=flavor, pair=pair, unload=unload))
                    except Exception as exc:
                        results["failures"].append([flavor, pair, unload, str(exc)])
                        print("STREAM FAILED", results["failures"][-1], flush=True)
                    Path("stream-results.json").write_text(json.dumps(results, indent=2))
            summarize(results["trials"], unload, servers, args.window)
    if results["failures"]:
        raise RuntimeError(results["failures"])


if __name__ == "__main__":
    main()
