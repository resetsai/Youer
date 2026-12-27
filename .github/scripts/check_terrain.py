"""Compare exact, untimed terrain samples across fresh temporary NeoForge installations."""
import argparse
import hashlib
import json
from pathlib import Path
import tempfile

from benchmark_chunks import install, run

ENVIRONMENTS = (
    ("original", "original", ()),
    ("youer", "youer", ()),
    ("worker1", "youer", ("-DMoonrise.WorkerThreadCount=1", "-Dyouer.parallelPopulation=false")),
    ("parallel", "youer", ("-DMoonrise.WorkerThreadCount=4", "-Dyouer.parallelPopulation=true")),
    ("neoforge", "neoforge", ()),
)
FIELDS = ("blocks", "biomes", "structures", "postprocessing", "structure_entries")


def read_rows(lines, phase):
    values = {}
    for line in lines:
        stage, x, z, *row = line.split("\t")
        key = f"{stage}/{x}/{z}"
        if len(row) != len(FIELDS) or key in values or any(len(v) != 64 for v in row[:-1]):
            raise ValueError(f"Bad terrain row {key}")
        values[key] = row
    if sum(k.startswith("full/") for k in values) != 150 or len(values) != (300 if phase == "write" else 150):
        raise ValueError(f"Bad terrain sample count {len(values)}")
    if phase == "write" and {k[8:] for k in values if k.startswith("surface/")} != {k[5:] for k in values if k.startswith("full/")}:
        raise ValueError("Surface and full coordinates differ")
    return values


def compare(label, left, right, stage):
    a = {k for k in left if k.startswith(stage + "/")}
    b = {k for k in right if k.startswith(stage + "/")}
    if not a or a != b:
        raise ValueError(f"Different or empty sets in {label} {stage}")
    diffs = {field: sorted(k for k in a if left[k][i] != right[k][i]) for i, field in enumerate(FIELDS)}
    print("TERRAIN DIFF", label, stage, "compared", len(a),
          {k: len(v) for k, v in diffs.items()}, "first", {k: v[:3] for k, v in diffs.items() if v}, flush=True)
    return {k: v for k, v in diffs.items() if v}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--accept-eula", required=True, action="store_true",
                        help="You must have agreed to https://aka.ms/MinecraftEULA")
    for option in ("original", "youer", "fixtures"):
        parser.add_argument("--" + option, type=Path, required=True)
    args = parser.parse_args()
    args.profile, args.rounds, args.side = False, 0, 7
    out = Path("terrain-results")
    out.mkdir(exist_ok=True)
    values = {}
    failures = []
    summary = {}
    for label, flavor, settings in ENVIRONMENTS:
        print("TERRAIN START", label, flush=True)
        try:
            with tempfile.TemporaryDirectory(prefix="youer-terrain-") as directory:
                root = Path(directory) / "server"
                launch, jar = install(root, flavor, "neo", args)
                item = summary[label] = {"binary": jar, "settings": settings}
                for phase in ("write", "read"):
                    rows = run(root, launch, flavor, phase, args, settings, terrain=True)
                    data = read_rows(rows, phase)
                    encoded = ("\n".join(sorted(rows)) + "\n").encode()
                    (out / f"{label}-{phase}.tsv").write_bytes(encoded)
                    item[phase] = hashlib.sha256(encoded).hexdigest()
                    print("TERRAIN HASH", label, phase, item[phase], "structures",
                          sum(int(row[-1]) for row in data.values()), flush=True)
                    if phase == "write":
                        values[label] = data
                        if not any(int(row[-1]) for row in data.values()):
                            failures.append(label + " no structure samples")
                    else:
                        differences = compare(label + "/restart", values[label], data, "full")
                        item["restart"] = differences
                        if differences:
                            failures.append(label + "/restart")
            if label != "original" and "original" in values:
                for stage in ("surface", "full"):
                    differences = compare(label + "/original", values["original"], values[label], stage)
                    item["original_" + stage] = differences
                    if differences:
                        failures.append(label + "/original/" + stage)
        except Exception as error:
            print("TERRAIN ERROR", label, repr(error), flush=True)
            failures.append(label)
        finally:
            (out / "summary.json").write_text(json.dumps(summary, indent=2) + "\n")
    if failures:
        raise SystemExit(f"Terrain checks failed: {failures}")


if __name__ == "__main__":
    main()
