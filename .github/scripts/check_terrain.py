"""Compare exact, untimed terrain samples across fresh temporary NeoForge installations."""
import argparse
from collections import Counter
import gzip
import shutil
import hashlib
import json
from pathlib import Path
import tempfile

from benchmark_chunks import install, run

ENVIRONMENTS = (
    ("original", "original", ()),
    ("repeat", "original", ()),
    ("youer", "youer", ()),
    ("worker1", "youer", ("-DMoonrise.WorkerThreadCount=1", "-Dyouer.parallelPopulation=false")),
    ("parallel", "youer", ("-DMoonrise.WorkerThreadCount=4", "-Dyouer.parallelPopulation=true")),
    ("transform", "youer", ("-Dbench.transform=true",)),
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
    if sum(k.startswith("full/") for k in values) != 150 or len(values) != (450 if phase == "write" else 150):
        raise ValueError(f"Bad terrain sample count {len(values)}")
    if phase == "write":
        for stage in ("surface", "carvers"):
            if {k.split("/", 1)[1] for k in values if k.startswith(stage + "/")} != {k[5:] for k in values if k.startswith("full/")}:
                raise ValueError(f"{stage} and full coordinates differ")
    return values


def positions(path, keys):
    with gzip.open(path, "rt") as stream:
        active = False
        for line in stream:
            value, data = line.rstrip().split(" ", 1)
            if value.startswith("@"):
                active = "full/" + value[1:] in keys
                x, z = (int(coord) * 16 for coord in value[1:].split("/"))
                y = int(data)
                offset = 0
            elif active:
                for i in range(offset, offset + int(value)):
                    yield (x + (i & 15), y + (i >> 8), z + ((i >> 4) & 15)), data
                offset += int(value)


# Vanilla and Biomes O' Plenty contain the same three waterlogged chests on
# pure NeoForge. The legacy Youer baseline stored them dry. Its independent
# post-processing difference was observed at exactly twelve coordinates.
REFERENCE_CHESTS = {(-4091, 52, -4072), (-4093, 51, -4056), (-4090, 52, -4061)}
REFERENCE_POSTPROCESSING = {
    "full/-33/192", "full/-33/193", "full/-33/194", "full/-34/190", "full/-34/191", "full/-34/192",
    "full/-34/193", "full/-34/194", "full/-95/4098", "full/-96/4098", "full/-99/4098", "full/520/-35"
}
AIR = "Block{minecraft:air}"
NEST = "Block{minecraft:bee_nest}[facing=south,honey_level=0]"


def supports(pos):
    x, y, z = pos
    # BeehiveDecorator shuffles the three sides of the trunk with Collections.shuffle.
    return {(x + 1, y, z), (x - 1, y, z), (x, y, z - 1)}


def verify_nests(left, right, lost, gained):
    if len(lost) != len(gained):
        raise AssertionError(f"Bee nest count changed {lost} -> {gained}")
    if not lost:
        return []
    trunks = set().union(*(supports(pos) for pos in lost))
    keys = {f"full/{x >> 4}/{z >> 4}" for x, y, z in trunks}
    trees = [{pos: state for pos, state in positions(file, keys) if pos in trunks and "_log}" in state}
             for file in (left, right)]
    matched = []
    for pos in lost:
        for new in gained:
            common = supports(pos) & supports(new)
            if any(parent in trees[0] and trees[0][parent] == trees[1].get(parent) for parent in common):
                matched.append((pos, new))
                gained.remove(new)
                break
        else:
            raise AssertionError(f"Nest moved away from its original trunk {pos} -> {gained}")
    return matched


def diagnose(left, right, changed, pure):
    keys = set(changed)
    counts, examples = Counter(), []
    lost, gained, waterlogged = [], [], []
    unexplained = 0
    for (pos, old), (other, new) in zip(positions(left, keys), positions(right, keys), strict=True):
        if pos != other:
            raise ValueError("Block samples are misaligned")
        if old != new:
            counts[(old, new)] += 1
            if (old, new) == (NEST, AIR):
                lost.append(pos)
            elif (old, new) == (AIR, NEST):
                gained.append(pos)
            elif pure and old.startswith("Block{minecraft:chest}") and old.replace("waterlogged=false", "waterlogged=true") == new:
                waterlogged.append(pos)
            else:
                unexplained += 1
            if len(examples) < 3:
                examples.append((pos, old, new))
    print("TERRAIN BLOCKS", counts.total(), "most frequent", counts.most_common(10), "examples", examples, flush=True)
    if unexplained or not counts:
        raise AssertionError(f"Unexpected block differences: {unexplained}")
    return dict(nests=verify_nests(left, right, lost, gained), waterlogged_chests=waterlogged)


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
    reference_noise = None
    reference_climate = None
    for label, flavor, settings in ENVIRONMENTS:
        print("TERRAIN START", label, flush=True)
        try:
            with tempfile.TemporaryDirectory(prefix="youer-terrain-") as directory:
                root = Path(directory) / "server"
                launch, jar = install(root, flavor, "neo", args)
                if label == "transform":
                    shutil.copyfile(args.fixtures / "ShipwreckProbe.jar", root / "plugins/ShipwreckProbe.jar")
                item = summary[label] = {"binary": jar, "settings": settings}
                for phase in ("write", "read"):
                    rows = run(root, launch, flavor, phase, args, settings, terrain=True)
                    loot = (root / f"{phase}-shipwreck.txt").read_text().splitlines()
                    if len(loot) != 3 or item.setdefault("shipwreck", loot) != loot:
                        raise AssertionError(f"Shipwreck loot changed on restart: {loot}")
                    if label == "transform":
                        control = summary["youer"]["shipwreck"]
                        expected = [control[0], "- 0", control[2].split()[0] + " 417109"]
                        if loot != expected:
                            raise AssertionError(f"Transformed loot {loot} != {expected}")
                    elif label in ("youer", "worker1", "parallel", "neoforge"):
                        if any(not entry.startswith("minecraft:chests/shipwreck_") for entry in loot):
                            raise AssertionError(f"Missing shipwreck table: {loot}")
                        if loot != summary["youer"]["shipwreck"]:
                            raise AssertionError(f"Stock and Youer loot diverged: {loot}")
                    if phase == "write":
                        climate = (root / "climate.bin").read_bytes()
                        if len(climate) != 4 * 8 * 131072:
                            raise AssertionError(f"Truncated climate samples {len(climate)}")
                        if label == "original":
                            reference_climate = climate
                        if reference_climate is None:
                            raise AssertionError("Missing original tree sample")
                        if climate != reference_climate:
                            first = next(i for i, pair in enumerate(zip(climate, reference_climate)) if pair[0] != pair[1])
                            tree, offset = divmod(first // 4, 131072)
                            raise AssertionError(f"Climate winner changed at tree {tree}, sample {offset}")
                        item["climate"] = hashlib.sha256(climate).hexdigest()
                        print("TERRAIN TREE", label, len(climate) // 4, item["climate"], flush=True)
                        noise = (root / "noise.bin").read_bytes()
                        if len(noise) != 8 * 16 * 65537:
                            raise AssertionError(f"Truncated noise samples {len(noise)}")
                        if label == "original":
                            reference_noise = noise
                        if reference_noise is None:
                            raise AssertionError("Missing original noise sample")
                        if noise != reference_noise:
                            first = next(i for i, pair in enumerate(zip(noise, reference_noise)) if pair[0] != pair[1])
                            seed, offset = divmod(first // 8, 65537)
                            raise AssertionError(f"Noise changed at seed {seed}, sample {offset - 1} (-1 is RNG)")
                        item["noise"] = hashlib.sha256(noise).hexdigest()
                        print("TERRAIN NOISE", label, 16 * 65536, item["noise"], flush=True)
                    data = read_rows(rows, phase)
                    encoded = ("\n".join(sorted(rows)) + "\n").encode()
                    (out / f"{label}-{phase}.tsv").write_bytes(encoded)
                    item[phase] = hashlib.sha256(encoded).hexdigest()
                    print("TERRAIN HASH", label, phase, item[phase], "structures",
                          sum(int(row[-1]) for row in data.values()), flush=True)
                    if phase == "write":
                        values[label] = data
                        shutil.copyfile(root / "states.gz", out / f"{label}-states.gz")
                        if not any(int(row[-1]) for row in data.values()):
                            failures.append(label + " no structure samples")
                    else:
                        differences = compare(label + "/restart", values[label], data, "full")
                        item["restart"] = differences
                        if differences:
                            failures.append(label + "/restart")
            if label != "original" and "original" in values:
                for stage in ("surface", "carvers", "full"):
                    differences = compare(label + "/original", values["original"], values[label], stage)
                    item["original_" + stage] = differences
                    pending = set(differences)
                    if stage == "full" and "blocks" in differences:
                        item["changes"] = diagnose(out / "original-states.gz", out / f"{label}-states.gz",
                                                   differences["blocks"], label != "repeat")
                        print("TERRAIN VERIFIED", label, item["changes"], flush=True)
                        pending.remove("blocks")
                    if stage == "full" and label != "repeat":
                        changes = item.get("changes", {})
                        if set(changes.get("waterlogged_chests", [])) != REFERENCE_CHESTS:
                            raise AssertionError("Unexpected shipwreck comparison " + label)
                        actual = set(differences.get("postprocessing", []))
                        print("TERRAIN POSTPROCESSING", label, sorted(actual), flush=True)
                        if actual != REFERENCE_POSTPROCESSING:
                            raise AssertionError("Unexpected post-processing difference " + label)
                        if label == "neoforge":
                            for candidate in ("youer", "worker1", "parallel", "transform"):
                                if candidate not in values:
                                    continue  # The failed trial already has an error of its own.
                                delta = {k for k in values[label] if k.startswith("full/")
                                         and values[label][k][3] != values[candidate][k][3]}
                                if delta:
                                    raise AssertionError(f"Different post-processing on {candidate}: {sorted(delta)}")
                        pending.discard("postprocessing")
                    if pending:
                        failures.append(label + "/original/" + stage)
        except Exception as error:
            print("TERRAIN ERROR", label, repr(error), flush=True)
            failures.append(label)
        finally:
            (out / "summary.json").write_text(json.dumps(summary, indent=2) + "\n")
    if failures:
        raise SystemExit(f"Terrain checks failed: {failures}")

    # Keep a taller data-pack dimension separate from all timing and digest worlds.
    for flavor in ("neoforge", "youer"):
        with tempfile.TemporaryDirectory(prefix="youer-height-") as directory:
            root = Path(directory) / "server"
            launch, _ = install(root, flavor, "neo", args)
            pack = root / "workload/datapacks/heights"
            definitions = pack / "data/minecraft/dimension_type"
            definitions.mkdir(parents=True)
            (pack / "pack.mcmeta").write_text(json.dumps({"pack": {"pack_format": 48, "description": "Height check"}}))
            dimension = {
                "min_y": -128, "height": 512, "logical_height": 512, "ambient_light": 0.0,
                "bed_works": True, "coordinate_scale": 1.0, "effects": "minecraft:overworld",
                "has_ceiling": False, "has_raids": True, "has_skylight": True,
                "infiniburn": "#minecraft:infiniburn_overworld", "monster_spawn_block_light_limit": 0,
                "monster_spawn_light_level": {"type": "minecraft:uniform", "min_inclusive": 0, "max_inclusive": 7},
                "natural": True, "piglin_safe": False, "respawn_anchor_works": False, "ultrawarm": False,
            }
            (definitions / "overworld.json").write_text(json.dumps(dimension))
            traces = {}
            for phase in ("height-write", "height-read"):
                if run(root, launch, flavor, phase, args, terrain=True) != ["-128 384 32"]:
                    raise AssertionError(f"Height test failed on {flavor} {phase}")
                trace = (root / f"{phase}-tickets.txt").read_text()
                if len(trace) != 9 or not trace.startswith("111111") or (flavor == "youer" and trace != "111111000"):
                    raise AssertionError(f"Wrong force index on {flavor} {phase}: {trace}")
                traces[phase] = trace
            summary[flavor]["ticket_expiry"] = dict(last_active_age=[5, 5, 7, 1], force_index=traces)
            summary[flavor]["height_restart"] = dict(min_y=-128, height=512, sections=32)
            (out / "summary.json").write_text(json.dumps(summary, indent=2) + "\n")


if __name__ == "__main__":
    main()
