"""Verify the same real world-generation mods on pristine NeoForge and both Youer builds."""
import argparse
import gzip
import hashlib
import struct
import shutil
import tempfile
from pathlib import Path

from benchmark_chunks import install, run
from check_terrain import REFERENCE_CHESTS, diagnose, read_rows
from server_artifacts import install_biomes


def fingerprint(rows):
    return hashlib.sha256(("\n".join(sorted(rows)) + "\n").encode()).hexdigest()


def lighting(path):
    rows = {}
    with gzip.open(path, "rb") as source:
        for i in range(150):
            x, z, y, length = struct.unpack(">4i", source.read(16))
            key = f"full/{x}/{z}"
            if key in rows or y != -64 or length != 384 * 256:
                raise ValueError(f"{path} light header {i} {x} {z} {y} {length}")
            samples = source.read(length)
            if len(samples) != length:
                raise ValueError(f"Truncated light volume {path} {key}")
            rows[key] = samples
        if source.read(1):
            raise ValueError(f"Trailing data in {path}")
    return rows


def light_differences(left, right):
    previous, current = lighting(left), lighting(right)
    changes, examples = 0, []
    for key, old in previous.items():
        new = current[key]
        if old == new:
            continue
        x, z = map(int, key.split("/")[1:])
        for i, (a, b) in enumerate(zip(old, new, strict=True)):
            if a != b:
                changes += 1
                if len(examples) < 10:
                    examples.append(((16*x + (i & 15), (i >> 8) - 64, 16*z + (i >> 4 & 15)),
                                     (a & 15, a >> 4), (b & 15, b >> 4)))
    print("MODDED LIGHT CHANGES", left.name, right.name, changes, "xyz and (block,sky)", examples, flush=True)


def measure(args, flavor, root, out):
    settings = ("-Dbench.biomes=true",)
    launch, jar = install(root, flavor, "neo", args)
    install_biomes(root)
    print("MODDED START", flavor, jar, flush=True)
    reference = None
    for attempt in range(3):
        phase = "read" if attempt else "write"
        prefix = f"{flavor}-{attempt}"
        for suffix in (".tsv", "-light.tsv", "-light.bin.gz", "-blocks.txt", "-biomes.txt"):
            (root / (phase + suffix)).unlink(missing_ok=True)
        rows = run(root, launch, flavor, phase, args, settings, terrain=True)
        data = read_rows(rows, phase)
        full = {k: v for k, v in data.items() if k.startswith("full/")}
        light = (root / (phase + "-light.tsv")).read_text().splitlines()
        biomes = (root / (phase + "-biomes.txt")).read_text().splitlines()
        blocks = (root / (phase + "-blocks.txt")).read_text().splitlines()
        actual = {}
        for line in light:
            x, z, digest = line.split("\t")
            key = f"full/{x}/{z}"
            if len(digest) != 64 or key in actual:
                raise ValueError(f"Bad light sample {key}")
            actual[key] = digest
        volume = lighting(root / (phase + "-light.bin.gz"))
        if {key: hashlib.sha256(raw).hexdigest() for key, raw in volume.items()} != actual:
            raise AssertionError(f"Incorrect full-volume light digest {prefix}")
        if actual.keys() != full.keys() or len(set(biomes)) < 4 or not blocks:
            raise AssertionError(f"Missing modded evidence in {prefix}")
        if not all(name.startswith("biomesoplenty:") for name in biomes + blocks):
            raise AssertionError(f"Unexpected registry names in {prefix}")
        for suffix in (".tsv", "-light.tsv", "-light.bin.gz", "-blocks.txt", "-biomes.txt"):
            shutil.copyfile(root / (phase + suffix), out / (prefix + suffix))
        print("MODDED SAMPLE", prefix, len(full), "biomes", len(biomes), "blocks", len(blocks),
              "light", fingerprint(light), "rows", fingerprint(rows), flush=True)
        if not attempt:
            reference = (full, actual, biomes, blocks)
            shutil.copyfile(root / "states.gz", out / (flavor + "-states.gz"))
        elif reference != (full, actual, biomes, blocks):
            different = [k for k in full if reference[0].get(k) != full[k]]
            lights = [k for k in actual if reference[1].get(k) != actual[k]]
            if lights:
                light_differences(out / f"{flavor}-0-light.bin.gz", out / f"{prefix}-light.bin.gz")
            raise AssertionError(f"Restart changed {prefix} chunks={different[:12]} lights={lights[:12]}"
                                 f" biomes={reference[2] != biomes} blocks={reference[3] != blocks}")
    print("MODDED RESTART PASS", flavor, flush=True)
    return reference


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--accept-eula", required=True, action="store_true", help="Accept https://aka.ms/MinecraftEULA")
    for option in ("youer", "original", "fixtures"):
        parser.add_argument("--" + option, required=True, type=Path)
    args = parser.parse_args()
    args.profile, args.rounds, args.side = False, 0, 7
    out = Path("biome-results")
    out.mkdir(exist_ok=True)
    samples, errors = {}, []
    for flavor in ("youer", "neoforge", "original"):
        with tempfile.TemporaryDirectory(prefix="youer-biomes-") as directory:
            try:
                samples[flavor] = measure(args, flavor, Path(directory) / "server", out)
            except Exception as exc:
                print("MODDED FAIL", flavor, exc, flush=True)
                errors.append(f"{flavor} {exc}")
    if "youer" in samples:
        full, light, biomes, blocks = samples["youer"]
        for flavor in ("neoforge", "original"):
            if flavor not in samples:
                continue
            other, other_light, other_biomes, other_blocks = samples[flavor]
            if full.keys() != other.keys():
                errors.append(f"{flavor} selected different coordinates")
                continue
            difference = {name: sum(row[i] != other[key][i] for key, row in full.items())
                          for i, name in enumerate(("blocks", "biomes", "structures", "postprocessing", "pieces"))}
            difference["light"] = sum(other_light[key] != value for key, value in light.items())
            print("MODDED COMPARE", flavor, difference, "biome names", sorted(set(biomes) ^ set(other_biomes)),
                  "block names", sorted(set(blocks) ^ set(other_blocks)), flush=True)
            if difference["light"]:
                light_differences(out / f"{flavor}-0-light.bin.gz", out / "youer-0-light.bin.gz")
            if any(difference[name] for name in ("biomes", "structures", "pieces", "postprocessing", "light")):
                errors.append(f"{flavor} divergent terrain, structure or light data")
            if biomes != other_biomes or blocks != other_blocks:
                errors.append(f"{flavor} divergent mod registry entries")
            if flavor == "original" and not difference["blocks"]:
                errors.append("Original chest baseline changed")
            if difference["blocks"]:
                changed = [key for key, row in full.items() if row[0] != other[key][0]]
                try:
                    left, right = out / (flavor + "-states.gz"), out / "youer-states.gz"
                    details = diagnose(left, right, changed, flavor == "original")
                    print("MODDED BLOCK DETAILS", flavor, details, flush=True)
                    if set(details["waterlogged_chests"]) != (REFERENCE_CHESTS if flavor == "original" else set()):
                        errors.append(f"{flavor} unexpected chest positions {details['waterlogged_chests']}")
                    if flavor == "original" and details["nests"]:
                        print("MODDED VERIFIED nest relocation", details["nests"], flush=True)
                except (AssertionError, ValueError) as exc:
                    errors.append(f"{flavor} {exc}")
    if errors:
        raise RuntimeError(errors)


if __name__ == "__main__":
    main()
