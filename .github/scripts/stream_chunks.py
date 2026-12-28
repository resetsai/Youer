"""Replay the same prebuilt region bytes in sequential loopback JVMs with a sliding window."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import statistics
import tempfile

from benchmark_chunks import install, run, worker_settings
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
        for path in sorted((root / "workload" / name).glob("r.*.mca")):
            _, x, z, _ = path.name.split(".")
            if int(x) < 5 or int(z) < 5:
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
        settings = ("-Dbench.reverse=" + str(reverse).lower(), "-Dbench.unload=" + str(unload).lower())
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
        return {"sha256": jar, "threads": threads, "warmup": rows[0], "samples": rows[1:-1]}


def summarize(data, unload, servers):
    for flavor in servers:
        samples = [s for trial in data if trial["flavor"] == flavor and trial["unload"] == unload
                   for s in trial["samples"]]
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
                "stages": len(rows), "targets": count, "steady_s": rate("steady_ms", 768 * len(rows)),
                "callbacks_s": rate("elapsed_ms"), "release_s": rate("release_ms"),
                "observation_s": rate("observed_ms"), "observed_cpu_ms_chunk": average("observed_cpu_ms"),
                "observed_main_ms_chunk": average("observed_main_ms"), "main_bytes_chunk": average("main_bytes"),
                "full": sum(r["full"] for r in rows), "repeats": sum(r["repeats"] for r in rows),
                **{k: round(statistics.median(r[k] for r in rows), 3)
                   for k in ("gap95_ms", "callback95_ms", "hold50_ms", "hold95_ms", "peak")}}, flush=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--accept-eula", required=True, action="store_true", help="Accept https://aka.ms/MinecraftEULA")
    parser.add_argument("--youer", type=Path, required=True)
    parser.add_argument("--fixtures", type=Path, required=True)
    parser.add_argument("--control", type=Path)
    parser.add_argument("--pairs", type=int, default=2, choices=(2, 4))
    args = parser.parse_args()
    args.rounds, args.side, args.profile = 20, 16, False
    servers = ["youer", "control"] if args.control else ["youer", "paper", "purpur"]
    results = {"trials": [], "failures": []}
    with tempfile.TemporaryDirectory(prefix="youer-stream-") as tmp:
        directory = Path(tmp)
        snapshot = fixture(directory, args, results)
        for unload in (False, True):
            for pair in range(args.pairs):
                reverse = bool(pair % 2)
                for flavor in (servers[::-1] if reverse ^ unload else servers):
                    print("STREAM START", flavor, pair, "unload", unload, flush=True)
                    try:
                        trial = measure(directory, snapshot, args, flavor, reverse, unload)
                        results["trials"].append(dict(trial, flavor=flavor, pair=pair, unload=unload))
                    except Exception as exc:
                        results["failures"].append([flavor, pair, unload, str(exc)])
                        print("STREAM FAILED", results["failures"][-1], flush=True)
                    Path("stream-results.json").write_text(json.dumps(results, indent=2))
            summarize(results["trials"], unload, servers)
    if results["failures"]:
        raise RuntimeError(results["failures"])


if __name__ == "__main__":
    main()
