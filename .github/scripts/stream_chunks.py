"""Replay the same prebuilt region bytes in sequential loopback JVMs with a sliding window."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import statistics
import tempfile

from benchmark_cpu import cpu_capacity
from benchmark_chunks import callback_evidence, install, job_summary, profile, run, worker_settings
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


def measure(directory, snapshot, args, flavor, reverse, unload, rotation, context):
    with tempfile.TemporaryDirectory(dir=directory) as tmp:
        root = Path(tmp) / "server"
        launch, jar = setup(root, flavor, args)
        context["sha256"] = jar
        shutil.copytree(snapshot, root / "workload")
        settings = ("-Dbench.reverse=" + str(reverse).lower(), "-Dbench.unload=" + str(unload).lower(),
                    f"-Dbench.window={args.window}", f"-Dbench.rotation={rotation}",
                    "-Dbench.reverseTargets=" + str(args.reverse_targets).lower(),
                    "-Dbench.cpuProfile=" + str(args.cpu_profile).lower())
        log = root / "stream.log"
        try:
            rows = run(root, launch, flavor, "stream", args, settings)
        except Exception as error:
            if log.is_file():
                output = log.read_text(errors="replace")
                context["threads"] = worker_settings(output, settings)
                context["callbacks"] = callback_evidence(output)
                if context["callbacks"]:
                    raise AssertionError(context["callbacks"][0]["detail"]) from error
            raise
        threads = context["threads"] = worker_settings(log.read_text(errors="replace"), settings)
        if threads.get("workers") != 2 or threads.get("io") != 1:
            raise AssertionError(f"Unmatched threads {flavor}: {threads}")
        if (len(rows) != 7 or rows[0]["kind"] != "session" or rows[-1].get("errors") != 0):
            raise AssertionError(f"Incomplete stream {flavor}: {rows}")
        session = rows.pop(0)
        if (session["targets"] != 4096 or session["processors"] < 1 or session["elapsed_ms"] <= 0
                or session["main_ms"] <= 0 or session["cpu_ms"] <= 0 or session["tail_ms"] <= 0):
            raise AssertionError(f"Invalid stream totals {session}")
        session["quiet_and_unloaded"] = bool(session["quiet"] and session["remaining"] == session["balance"] == 0)
        session["cpu_floor_ms"] = max(session["main_ms"], session["cpu_ms"] / args.capacity["effective"])
        session["cpu_floor_fraction"] = round(session["cpu_floor_ms"] / session["elapsed_ms"], 4)
        session["targets_s"] = round(1000 * session["targets"] / session["elapsed_ms"], 3)
        if session["quiet_and_unloaded"]:
            session["targets_s_through_unload"] = round(1000 * session["targets"]
                                                          / (session["elapsed_ms"] + session["tail_ms"]), 3)
        print("STREAM SESSION", flavor, session, flush=True)
        if not session["quiet_and_unloaded"]:
            raise AssertionError(f"Unfinished unload after bounded drain: {session}")
        for stage, row in enumerate(rows[:-1]):
            expected = 20 if ((stage in (2, 3)) ^ reverse) else 5
            if (row["kind"] != "stream" or row["stage"] != stage or row["hold"] != expected
                    or row["callbacks"] != 1024 or row["removed"] != 1024 or row["hits"] != 0
                    or not 0 < row["steady_ms"] <= row["elapsed_ms"] <= row["release_ms"] < row["observed_ms"]
                    or not 1024 <= row["full"] - row["repeats"] <= 1600):
                raise AssertionError(f"Invalid stream row {row}")
            row["distinct_full"] = row["full"] - row["repeats"]
        result = {"sha256": jar, "threads": threads, "session": session, "resources": args.resources,
                  "warmup": rows[0], "samples": rows[1:-1]}
        if args.profile:
            result["profile"] = profile(root / "stream.jfr", require_worker=False,
                                        stream=session if args.cpu_profile else None)
        return result


def balanced_trials(results, servers, unload, expected):
    # Trials 2k and 2k+1 use the same fixture rotation in opposite server orders.
    # Preserve all raw trials, but exclude BOTH orders from the balanced ratio
    # when one is incomplete. Never let a comparison hide a failed server.
    rows = {name: {trial["pair"]: trial["session"] for trial in results["trials"]
                   if trial["flavor"] == name and trial["unload"] == unload} for name in servers}
    report = ["## Streaming, " + ("explicit unload" if unload else "ticket release"), "",
              "| Engine | Completed | Confirmed unloads before callback | Paired in both orders | Youer throughput gain |",
              "|---|---:|---:|---:|---:|"]
    for name in servers:
        valid = rows[name].keys() & rows["youer"].keys()
        balanced = sorted(i for i in valid if (i ^ 1) in valid)
        def elapsed(server, index):
            s = rows[server][index]
            return s["elapsed_ms"] + s["tail_ms"]
        ratios = [elapsed(name, i) / elapsed("youer", i) for i in balanced]
        enough = name != "youer" and len(balanced) >= 4
        gain = round(100 * (statistics.median(ratios) - 1), 2) if enough else None
        confirmed = sum(e["unloaded_before_callback"] for f in results["failure_evidence"]
                        if f["flavor"] == name and f["unload"] == unload for e in f.get("callbacks", []))
        record = dict(flavor=name, unload=unload, completed=len(rows[name]), planned=expected,
                      confirmed=confirmed, balanced=balanced, gain_pct=gain)
        results["balanced"].append(record)
        print("STREAM BALANCED", record, flush=True)
        label = "—" if name == "youer" else "insufficient" if gain is None else f"{gain:+.2f}%"
        report.append(f"| {name} | {len(rows[name])}/{expected} | {confirmed} | {len(balanced)} | {label} |")
    # For a multi-engine table also use exactly the same observations in every
    # column. The per-engine comparisons above keep all usable matched pairs.
    if len(servers) > 2:
        common = set.intersection(*(set(group) for group in rows.values()))
        indices = sorted(i for i in common if (i ^ 1) in common)
        table = dict(unload=unload, indices=indices, medians={})
        if len(indices) >= 4:
            report.extend(["", "Shared rotations through unload", "",
                           "| Engine | Trials | Targets/s | CPU ms/target | Main ms/target |",
                           "|---|---:|---:|---:|---:|"])
            for name in servers:
                sessions = [rows[name][i] for i in indices]
                rate = statistics.median(1000 * s["targets"] / (s["elapsed_ms"] + s["tail_ms"]) for s in sessions)
                cpu = statistics.median((s["cpu_ms"] + s["tail_cpu_ms"]) / s["targets"] for s in sessions)
                main = statistics.median((s["main_ms"] + s["tail_main_ms"]) / s["targets"] for s in sessions)
                table["medians"][name] = dict(targets_s=rate, cpu_ms=cpu, main_ms=main)
                report.append(f"| {name} | {len(indices)} | {rate:.3f} | {cpu:.4f} | {main:.4f} |")
        results.setdefault("shared", []).append(table)
        print("STREAM SHARED", table, flush=True)
    job_summary(report + ["", "Each gain uses at least two complete forward/reverse pairs, through unload. "
                          "Any failed trial still fails the job.", ""])


def summarize(data, unload, servers, window):
    # Retain complete multi-server comparisons and report each independent matched pair.
    # A failed trial must never be treated as a zero, repeated or silently dropped.
    grouped = {}
    for trial in data:
        if trial["unload"] == unload:
            grouped.setdefault(trial["pair"], {})[trial["flavor"]] = trial["samples"]
    sessions_by_pair = {}
    for trial in data:
        if trial["unload"] == unload:
            sessions_by_pair.setdefault(trial["pair"], {})[trial["flavor"]] = trial["session"]
    for other in servers[1:]:
        common = {i: p for i, p in sessions_by_pair.items() if "youer" in p and other in p}
        for metric in ("elapsed_ms", "through_unload_ms", "cpu_ms", "main_ms"):
            def value(session):
                if metric == "through_unload_ms":
                    return session["elapsed_ms"] + session["tail_ms"]
                return session[metric]
            ratios = [value(common[i][other]) / value(common[i]["youer"]) for i in sorted(common)]
            if ratios:
                print("STREAM SESSION RATIO", other + "/youer", "unload", unload, metric,
                      "pairs", sorted(common), [round(x, 4) for x in ratios], "median", round(statistics.median(ratios), 4),
                      "wins", sum(x > 1 for x in ratios), flush=True)
    pairs = [samples for samples in grouped.values() if all(server in samples for server in servers)]
    for hold in (5, 20):
        for other in servers[1:]:
            valid = {index: pair for index, pair in grouped.items() if "youer" in pair and other in pair}
            def total(pair, flavor, field):
                return sum(r[field] for r in pair[flavor] if r["hold"] == hold)
            print("STREAM PAIRED", other + "/youer", "unload", unload, "hold", hold, "pairs", sorted(valid), {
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
        sessions = [row["session"] for row in data if row["flavor"] == flavor and row["unload"] == unload
                    and all(name in grouped[row["pair"]] for name in servers)]
        if sessions:
            targets = sum(s["targets"] for s in sessions)
            elapsed = sum(s["elapsed_ms"] for s in sessions)
            tail = sum(s["tail_ms"] for s in sessions)
            complete = all(s["quiet_and_unloaded"] for s in sessions)
            print("STREAM COMPLETE TRIALS", flavor, "unload", unload, {
                "trials": len(sessions), "targets": targets,
                "targets_s": round(1000 * targets / elapsed, 3),
                "cpu_ms_target": round(sum(s["cpu_ms"] for s in sessions) / targets, 4),
                "main_ms_target": round(sum(s["main_ms"] for s in sessions) / targets, 4),
                "cpu_floor_fraction": round(sum(s["cpu_floor_ms"] for s in sessions) / elapsed, 4),
                "unloaded_all": complete, "median_tail_ms": statistics.median(s["tail_ms"] for s in sessions),
                "tail_cpu_ms_target": round(sum(s["tail_cpu_ms"] for s in sessions) / targets, 4),
                "through_unload_s": round(1000 * targets / (elapsed + tail), 3) if complete else None,
            }, flush=True)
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
                "total_full": sum(r["full"] for r in rows), "total_repeats": sum(r["repeats"] for r in rows),
                "total_distinct_full": sum(r["distinct_full"] for r in rows),
                **{"median_" + k: round(statistics.median(r[k] for r in rows), 3)
                   for k in ("gap95_ms", "callback95_ms", "hold50_ms", "hold95_ms", "peak", "dispatch_ms",
                             "hits", "resident", "unloaded", "late_full", "late_unloaded")}}, flush=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--accept-eula", required=True, action="store_true", help="Accept https://aka.ms/MinecraftEULA")
    parser.add_argument("--youer", type=Path, required=True)
    parser.add_argument("--fixtures", type=Path, required=True)
    parser.add_argument("--control", type=Path)
    parser.add_argument("--window", type=int, default=128, choices=(32, 64, 128, 256))
    parser.add_argument("--reverse-targets", action="store_true", help="Reverse the 256 requests inside each square")
    parser.add_argument("--pairs", type=int, default=2, choices=(2, 4, 6, 8))
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--cpu-profile", action="store_true", help="Sample CPU exclusively between session boundaries")
    mode.add_argument("--profile", action="store_true", help="Collect method and allocation samples after warmup")
    parser.add_argument("--lifetime", choices=("both", "ticket", "unload"), default="both")
    args = parser.parse_args()
    args.rounds, args.side = 20, 16
    args.capacity = cpu_capacity()
    print("STREAM CPU", args.capacity, flush=True)
    profiling = args.profile or args.cpu_profile
    args.profile = False
    servers = ["youer", "control"] if args.control else ["youer", "paper", "purpur"]
    results = {"trials": [], "failures": [], "balanced": [], "failure_evidence": [],
               "commit": os.getenv("GITHUB_SHA"), "control": os.getenv("CONTROL_SHA"),
               "window": args.window, "profiled": profiling, "reverse_targets": args.reverse_targets,
               "cpu_only": args.cpu_profile, "lifetime": args.lifetime, "capacity": args.capacity}
    print("STREAM WINDOW", args.window, "reverse_targets", args.reverse_targets, flush=True)
    with tempfile.TemporaryDirectory(prefix="youer-stream-") as tmp:
        directory = Path(tmp)
        snapshot = fixture(directory, args, results)
        args.profile = profiling
        for unload in {"both": (False, True), "ticket": (False,), "unload": (True,)}[args.lifetime]:
            for pair in range(args.pairs):
                reverse = bool(pair % 2)
                rotation = (pair // 2) % 4
                offset = (pair // 2 + int(unload)) % len(servers)
                order = servers[offset:] + servers[:offset]
                for flavor in (order[::-1] if reverse ^ unload else order):
                    print("STREAM START", flavor, pair, "unload", unload, "rotation", rotation, flush=True)
                    context = dict(flavor=flavor, pair=pair, unload=unload, rotation=rotation, reverse=reverse)
                    try:
                        trial = measure(directory, snapshot, args, flavor, reverse, unload, rotation, context)
                        results["trials"].append(dict(trial, flavor=flavor, pair=pair, unload=unload, rotation=rotation))
                    except Exception as exc:
                        results["failure_evidence"].append(dict(context, error=str(exc)))
                        results["failures"].append([flavor, pair, unload, str(exc)])
                        print("STREAM FAILED", results["failures"][-1], flush=True)
                    Path("stream-results.json").write_text(json.dumps(results, indent=2))
            balanced_trials(results, servers, unload, args.pairs)
            Path("stream-results.json").write_text(json.dumps(results, indent=2))
            summarize(results["trials"], unload, servers, args.window)
    if results["failures"]:
        raise RuntimeError(results["failures"])


if __name__ == "__main__":
    main()
