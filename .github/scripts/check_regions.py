"""Offline checks for the unencrypted disposable Anvil fixtures. No game classes are loaded."""
import io
from pathlib import Path
import struct
import uuid
import zlib


class Nbt:
    def __init__(self, data):
        self.data = io.BytesIO(data)

    def take(self, length):
        if length < 0 or length > 16 * 1024 * 1024:
            raise ValueError(f"Bad NBT field length {length}")
        result = self.data.read(length)
        if len(result) != length:
            raise ValueError("Truncated NBT field")
        return result

    def count(self):
        size = int.from_bytes(self.take(4), "big", signed=True)
        if not 0 <= size <= 4 * 1024 * 1024:
            raise ValueError(f"Bad NBT collection length {size}")
        return size

    def string(self):
        # The structural keys used here are all ASCII. Other values can use Java modified UTF-8.
        return self.take(int.from_bytes(self.take(2), "big")).decode("utf-8", "replace")

    def read(self, kind, depth=0, keys=None):
        if depth > 64:
            raise ValueError("Excessive fixture depth")
        if 1 <= kind <= 6:
            size = (0, 1, 2, 4, 8, 4, 8)[kind]
            return struct.unpack(">" + "_bhiqfd"[kind], self.take(size))[0]
        if kind in (7, 11, 12):
            return self.take(self.count() * {7: 1, 11: 4, 12: 8}[kind])
        if kind == 8:
            return self.string()
        if kind == 9:
            child = self.take(1)[0]
            count = self.count()
            if child == 0 and count:
                raise ValueError("Non-empty end tag list")
            return [self.read(child, depth + 1) for _ in range(count)]
        if kind == 10:
            result = {}
            while child := self.take(1)[0]:
                key = self.string()
                result[key] = self.read(child, depth + 1)
                if keys and keys <= result.keys():
                    break
            return result
        raise ValueError(f"Unknown NBT tag {kind}")


def chunk(directory: Path, x, z, keys=None):
    region = directory / f"r.{x >> 5}.{z >> 5}.mca"
    if not region.exists():
        return None
    with region.open("rb") as stream:
        stream.seek(4 * ((x & 31) + 32 * (z & 31)))
        location, = struct.unpack(">I", stream.read(4))
        if not location:
            return None
        sector, sectors = location >> 8, location & 255
        if sector < 2 or not sectors:
            raise ValueError(f"Invalid region entry {region} {x} {z}")
        stream.seek(sector * 4096)
        length, compression = struct.unpack(">IB", stream.read(5))
        if not 1 <= length <= sectors * 4096 - 4:
            raise ValueError(f"Invalid chunk length in {region} {x} {z}")
        if compression & 128:
            raw = (directory / f"c.{x}.{z}.mcc").read_bytes()
            compression &= 127
        else:
            raw = stream.read(length - 1)
            if len(raw) != length - 1:
                raise ValueError(f"Truncated data in {region} {x} {z}")
    if compression == 3:
        data = raw
    elif compression in (1, 2):
        decoder = zlib.decompressobj(31 if compression == 1 else 15)
        data = decoder.decompress(raw, 16 * 1024 * 1024)
        if not decoder.eof:
            raise ValueError(f"Truncated or oversized chunk {region} {x} {z}")
    else:
        raise ValueError(f"Unexpected compression {compression} in {region}")
    nbt = Nbt(data)
    if nbt.take(1) != b"\x0a":
        raise ValueError(f"Expected root compound in {region}")
    nbt.string()
    return nbt.read(10, keys=keys)


def saved_entities(world):
    empty = 0
    for path in sorted((world / "entities").glob("r.*.*.mca")):
        _, rx, rz, _ = path.name.split(".")
        with path.open("rb") as entries:
            header = entries.read(8192)
            # RegionFile opens with CREATE, but writes the two header sectors
            # only on its first mutation. Reject every non-empty short header.
            if not header:
                empty += 1
                continue
            if len(header) != 8192:
                raise ValueError(f"Truncated entity header in {path} ({len(header)} bytes)")
            locations = struct.unpack_from(">1024I", header)
        for index, location in enumerate(locations):
            if not location:
                continue
            x, z = (int(rx) << 5) + index % 32, (int(rz) << 5) + index // 32
            record = chunk(path.parent, x, z)
            if record["Position"] != struct.pack(">ii", x, z):
                raise AssertionError(f"Misplaced entity record in {path} {x} {z}")
            entities = list(record["Entities"])
            while entities:
                entity = entities.pop()
                entities.extend(entity.get("Passengers", ()))
                yield x, z, entity
    print("CHUNK_PROBE ENTITY_REGIONS", world.name, "empty", empty, flush=True)


def check_transfer(world, value, present):
    target = uuid.UUID(value).bytes
    matches, witnesses = [], []
    for x, z, entity in saved_entities(world):
        if "cold-probe" in entity.get("Tags", ()):
            witnesses.append((x, z, entity["id"], entity["Pos"]))
        if entity.get("UUID") == target:
            matches.append((x, z, entity["id"], entity["Pos"]))
    expected = [(63, 64, "minecraft:armor_stand", [1023.75, 107.0, 1030.5])] if present else []
    if matches != expected:
        raise AssertionError(f"Unexpected stored entity {value} {matches}, expected {expected}")
    # Still require a positive match after the transferred entity is removed.
    if witnesses != [(-1, 64, "minecraft:armor_stand", [-7.5, 107.0, 1030.5])]:
        raise AssertionError(f"Cold entity missing or duplicated: {witnesses}")
    print("CHUNK_PROBE DISK_ENTITY matches", len(matches), "cold", len(witnesses), flush=True)


def check_world_transfer(root, ids):
    roles = {uuid.UUID(value).bytes: role for role, value in ids.items()}
    if len(roles) != 2:
        raise AssertionError("Expected distinct transfer UUIDs")
    matches = {"move": [], "stay": []}
    for name in ("probe-extra", "async-ci"):
        for x, z, entity in saved_entities(root / name):
            role = roles.get(entity.get("UUID"))
            label = entity.get("BukkitValues", {}).get("chunkprobe:crossworld")
            if role is None and label is None:
                continue
            if label != role or entity.get("id") != "minecraft:armor_stand":
                raise AssertionError(f"Transfer identity mismatch in {name}, role={role}, PDC={label}")
            token = entity.get("neoforge:attachments", {}).get("youer_probe:token")
            matches[role].append((name, x, z, entity["Pos"], token))
    expected = {"move": [("async-ci", 8, 8, [138.5, 108.0, 134.5], 81)],
                "stay": [("probe-extra", 0, 0, [10.5, 108.0, 9.5], 82)]}
    if matches != expected:
        raise AssertionError(f"Cross-world duplicates, data loss or misplaced entities: {matches}")
    print("CHUNK_PROBE DISK_TRANSFER verified two worlds and both data formats", flush=True)


def check_terrain(world, rounds, side):
    keys = {"xPos", "zPos", "Status"}
    total = 0
    for group in range(-1, rounds):
        for x in range(249 + 32 * group, 253 + side + 32 * group):
            for z in range(249, 253 + side):
                record = chunk(world / "region", x, z, keys)
                if not record or (record["xPos"], record["zPos"], record["Status"]) != (x, z, "minecraft:full"):
                    raise AssertionError(f"Missing, misplaced or incomplete saved chunk at {x},{z}")
                total += 1
    print("BENCH DISK verified FULL positions", total, flush=True)
    return total


def check_stale_edge(regions):
    # The inset lamp has been removed. The saved source has already been
    # relit, but its north-west diagonal still contains the original light.
    source = chunk(regions, 39, 30)
    diagonal = chunk(regions, 38, 29)
    stamp = source.get("youer.light_revision", 0)
    if not stamp or source.get("starlight.light_version") != 9 or diagonal.get("starlight.light_version") != 9:
        raise AssertionError("Both cold chunks must have independently trusted light")
    seen = struct.unpack(">8q", diagonal.get("youer.light_neighbours", bytes(64)))
    section = next(entry for entry in diagonal["sections"] if entry["Y"] == 180 >> 4)
    index = ((180 & 15) << 8) | ((479 & 15) << 4) | (623 & 15)
    value = (section.get("BlockLight", bytes(2048))[index >> 1] >> ((index & 1) * 4)) & 15
    if seen[7] == stamp or value != 4:
        raise AssertionError(f"Stale diagonal not reproduced before restart, brightness={value}")
    print("CHUNK_PROBE STALE_EDGE (38,29) brightness=4 source=(39,30) relit")


def check_cold_saves(regions):
    for x in (180, 204, 228):
        raw = chunk(regions, x, 222)
        chest, = [v for v in raw["block_entities"] if v["id"] == "minecraft:chest"]
        barrels = [(v["x"] & 15, v["Items"][0]["count"]) for v in raw["block_entities"] if v["id"] == "minecraft:barrel"]
        if sorted(barrels) != ([] if x == 228 else [(4, 7), (8, 41)]):
            raise AssertionError(f"Stale deferred barrels in {x},222: {barrels}")
        for key, name in (("block_ticks", "minecraft:stone"), ("fluid_ticks", "minecraft:water")):
            expected = {"i": name, "x": x * 16 + 2, "z": 222 * 16 + 7, "y": 127, "t": 617, "p": -2}
            if raw.get(key) != [expected]:
                raise AssertionError(f"Pending {key} in {x},222: {raw.get(key)}")
        item, = chest["Items"]
        stand, = raw["entities"]
        clean = x == 228
        if (raw["Status"] != "minecraft:full" or chest["id"] != "minecraft:chest"
                or (item["Slot"], item["id"], item["count"]) != (7, "minecraft:emerald", 17)
                or stand["id"] != "minecraft:armor_stand"
                or raw["neoforge:attachments"]["youer_probe:token"] != (91 if clean else 92)
                or raw.get("ChunkBukkitValues", {}).get("youer_probe:cold") != (None if clean else x)
                or bool(raw.get("neoforge:aux_lights")) != clean):
            raise AssertionError(f"Incorrect partial save at {x},222")
    print("CHUNK_PROBE COLD_DISK verified EMPTY, INITIALIZE_LIGHT and clean control")


def check_cold_migration(regions):
    for x in (180, 204, 228):
        raw = chunk(regions, x, 222)
        barrels = [(v["x"] & 15, v["Items"][0]["count"]) for v in raw["block_entities"] if v["id"] == "minecraft:barrel"]
        if barrels != ([] if x == 228 else [(8, 43)]):
            raise AssertionError(f"Stale barrels after promotion at {x},222: {barrels}")
        if raw.get("entities"):
            raise AssertionError(f"Stale legacy entities after FULL promotion at {x},222")
        expected = struct.pack(">QQ", 0x2BBCC787EEB045E9, x)
        record = chunk(regions.parent / "entities", x, 222)
        matches = [row for row in (record or {}).get("Entities", []) if row["UUID"] == expected]
        if len(matches) != int(x != 180) or (matches and f"migrated-{x}" not in matches[0].get("Tags", [])):
            raise AssertionError(f"Entity ownership after migration at {x},222")
    print("CHUNK_PROBE COLD_MIGRATION deletion and two updated entities persisted")
