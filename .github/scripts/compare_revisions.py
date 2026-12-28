"""Pair independent JVMs on one runner, keeping both successes and incomplete trials."""
import argparse
import json
from math import comb, isfinite
import os
from pathlib import Path
from statistics import median
import subprocess
import sys


def measures(rows, driver, control, phase):
    for flavor in ("youer", control):
        if driver == "players":
            entry = rows[f"{phase}/bukkit/{flavor}"]
            sample = entry["summary"]["moving"]
            if not sample["comparable"]:
                raise AssertionError(f"Unmatched player workload {phase}/{flavor}")
            value = sample["p95_ms"]
        else:
            entry = rows[f"{driver}/{flavor}"]
            value = entry[phase]["summary"]["chunks_s"]
        if not isfinite(value) or value <= 0:
            raise AssertionError(f"Invalid observation {phase}/{flavor}: {value}")
        yield entry["jar_sha256"], value


def compare(samples, driver, control):
    phases = {"players": ("spread", "dense"), "neo": ("write", "read"),
              "bukkit": ("write", "read", "direct", "resident")}[driver]
    identities = None
    for phase in phases:
        gains = []
        for trial in samples:
            (current, a), (prior, b) = measures(trial["results"], driver, control, phase)
            if current == prior or (identities is not None and (current, prior) != identities):
                raise AssertionError("Expected the same two distinct server binaries for all pairs")
            identities = current, prior
            gains.append((1 - a / b if driver == "players" else a / b - 1) * 100)
        wins = sum(d > 0 for d in gains)
        n = wins + sum(d < 0 for d in gains)
        # Exact two-sided sign test, excluding ties. The unit is a paired run,
        # never a chunk, a tick, or multiple windows from the same JVM.
        tail = sum(comb(n, i) for i in range(min(wins, n - wins) + 1))
        p = min(1.0, 2 * tail / (2 ** n))
        yield dict(phase=phase, gain_pct=gains, median_pct=median(gains), wins=wins, non_ties=n, sign_p=p)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--accept-eula", action="store_true", required=True, help="Accept https://aka.ms/MinecraftEULA")
    parser.add_argument("--driver", choices=("players", "bukkit", "neo"), required=True)
    parser.add_argument("--youer", type=Path, required=True)
    parser.add_argument("--fixtures", type=Path, required=True)
    parser.add_argument("--baseline", type=Path, required=True)
    parser.add_argument("--pairs", type=int, choices=(2, 4, 6, 8), default=8)
    args = parser.parse_args()
    control = "fixed" if args.driver == "bukkit" else "original"
    players = args.driver == "players"
    script = Path(__file__).with_name("check_players.py" if players else "benchmark_chunks.py")
    run = [sys.executable, "-u", str(script), "--accept-eula", "--youer", str(args.youer),
           "--fixtures", str(args.fixtures), f"--{control}", str(args.baseline),
           "--drivers", "bukkit" if players else args.driver, "--servers", control, "youer"]
    if not players:
        run += ["--support", "--rounds", "7", "--side", "10"]
        if args.driver == "bukkit":
            run += ["--direct", "--resident"]
    source = Path("players-results.json" if players else "benchmark-results.json")
    target = Path("paired-results.json")
    samples = []
    results = dict(driver=args.driver, control=control, pairs=args.pairs, samples=samples)
    for index in range(args.pairs):
        reverse = bool(index % 2)
        print("PAIRED START", args.driver, index + 1, "reverse", reverse, flush=True)
        subprocess.run(run + (["--reverse"] if reverse else []), check=True)
        sample = json.loads(source.read_text())
        if sample["environment"]["reverse"] != reverse:
            raise AssertionError("Unexpected launch order")
        samples.append(sample)
        target.write_text(json.dumps(results, indent=2) + "\n")

    results["metrics"] = list(compare(samples, args.driver, control))
    for metric in results["metrics"]:
        print("PAIRED RESULT", args.driver, json.dumps(metric))
    target.write_text(json.dumps(results, indent=2) + "\n")

    if path := os.environ.get("GITHUB_STEP_SUMMARY"):
        metric = "moving p95 tick time reduction" if players else "throughput increase"
        with open(path, "a") as out:
            print(f"## {args.driver} {metric} vs {control} Youer\n", file=out)
            print("| Workload | Median gain | Wins / non-ties | Two-sided sign p |", file=out)
            print("| --- | ---: | ---: | ---: |", file=out)
            for row in results["metrics"]:
                print(f"| {row['phase']} | {row['median_pct']:+.2f}% | {row['wins']} / {row['non_ties']} "
                      f"| {row['sign_p']:.5f} |", file=out)
            print("\nOne observation per JVM pair on this runner. P-values are unadjusted. "
                  "See paired-results.json for all samples and binary hashes.", file=out)


if __name__ == "__main__":
    main()
