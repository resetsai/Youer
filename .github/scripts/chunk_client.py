"""Minimal Minecraft 1.21.1 loopback client for the disposable test world only."""
from contextlib import contextmanager
from io import BytesIO
import select
import socket
import struct
import time
import uuid


def varint(number):
    data = bytearray()
    while number >= 128:
        data.append((number & 127) | 128)
        number >>= 7
    data.append(number)
    return bytes(data)


def string(value):
    encoded = value.encode("utf-8")
    return varint(len(encoded)) + encoded


def read_int(stream):
    result = 0
    for bit in range(0, 35, 7):
        byte = stream.read(1)
        if not byte:
            raise EOFError("Server closed the connection")
        result |= (byte[0] & 127) << bit
        if byte[0] < 128:
            return result
    raise ValueError("Invalid packet integer")


@contextmanager
def session(port, name, identity, view_distance, connected=None):
    with socket.create_connection(("127.0.0.1", port), timeout=10) as client, client.makefile("rb", buffering=0) as stream:
        if connected is not None:
            connected(client)
        client.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        deadline = time.monotonic() + 60

        def send(kind, payload=b""):
            data = varint(kind) + payload
            client.sendall(varint(len(data)) + data)

        def receive():
            if deadline is not None:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise TimeoutError("Login and configuration timed out")
                client.settimeout(min(10, remaining))
            length = read_int(stream)
            if not 0 < length <= 2_097_152:
                raise ValueError(f"Bad packet length {length}")
            packet = bytearray()
            while len(packet) < length:
                part = stream.read(length - len(packet))
                if not part:
                    raise EOFError("Truncated packet")
                packet.extend(part)
            data = BytesIO(packet)
            return read_int(data), data.read()

        send(0, varint(767) + string("localhost") + struct.pack(">HB", port, 2))
        send(0, string(name) + identity.bytes)
        while True:
            kind, payload = receive()
            if kind == 2:
                send(3)
                break
            if kind == 3:
                raise RuntimeError("The test server must disable network compression")
            if kind == 4:
                send(2, varint(read_int(BytesIO(payload))) + b"\x00")
            else:
                raise RuntimeError(f"Unexpected login reply {kind} {payload[:220]!r}")
        send(0, string("en_us") + bytes([view_distance, 0, 1, 127, 1, 0, 0]))
        while time.monotonic() < deadline:
            kind, payload = receive()
            if kind == 2:
                raise RuntimeError(f"Configuration disconnect {payload[:220]!r}")
            if kind == 3:
                send(3)
                break
            if kind in (4, 5):
                send(kind, payload)
            if kind == 14:
                send(7, b"\x00")
        else:
            raise TimeoutError("Configuration timed out")

        deadline = None
        client.settimeout(10)
        yield client, send, receive


def marker_light(packet):
    # Protocol 767. Overworld section Y -5 is the first light section.
    def mask():
        return sum(struct.unpack(">Q", packet.read(8))[0] << (64 * i) for i in range(read_int(packet)))

    sky, block, empty_sky, empty_block = (mask() for _ in range(4))
    if sky & empty_sky or block & empty_block:
        raise AssertionError("Overlapping light masks")
    value = 0 if empty_block & (1 << 8) else None
    for layer, bits in (("sky", sky), ("block", block)):
        if read_int(packet) != bits.bit_count():
            raise AssertionError("Light array count does not match mask")
        while bits:
            index = (bits & -bits).bit_length() - 1
            bits &= bits - 1
            size = read_int(packet)
            data = packet.read(size)
            if size != 2048 or len(data) != size:
                raise AssertionError("Invalid light array")
            if layer == "block" and index == 8:
                # The sea lantern is at (505,48,82), local nibble 41.
                value = data[20] >> 4
    if packet.read(1):
        raise AssertionError("Trailing light packet bytes")
    return value


def walk(port):
    with session(port, "ChunkCI", uuid.UUID("1407b29f-08bf-4fed-9e36-343ac6f73cb0"), 3) as (client, send, receive):
        deadline = time.monotonic() + 60
        loaded = set()
        centers = set()
        unloaded = set()
        location = None
        next_move = 0
        steps = 0
        delta = 0
        checked_delta = False
        pairs = 0
        light_packets = 0
        observed = []
        checking_light = False
        gui = None
        states = []
        stale_at = None
        closed = False
        repaired = False
        while time.monotonic() < deadline:
            now = time.monotonic()
            if stale_at is not None and now >= stale_at:
                # Replay the first window revision after the completed redraw.
                send(0x0E, bytes([gui]) + varint(states[0]) + struct.pack(">hb", 4, 0) + b"\x00\x00\x00")
                stale_at = None
            if location is not None and now >= next_move:
                x, y, z = location
                if x >= 625.5 and (39, 5) in centers and (39, 5) in loaded and (31, 5) in unloaded:
                    if not checked_delta:
                        raise AssertionError("Missing initial-send dependency check")
                    print(f"CHUNK_CLIENT PASS moves={steps} loaded={len(loaded)} centers={len(centers)} unloaded={len(unloaded)}", flush=True)
                    return
                if closed and repaired and pairs == 1 and x < 625.5 and (31, 5) in (loaded | unloaded) and (int(x + 1) >> 4, 5) in loaded:
                    x += 1
                    steps += 1
                    send(0x1A, struct.pack(">ddd?", x, y, z, True))
                    location = x, y, z
                next_move = now + 0.1
            if not select.select([client], [], [], 0.025)[0]:
                continue
            kind, payload = receive()
            if kind == 0x33 and b"ProbeWindow" in payload:
                gui = read_int(BytesIO(payload))
                if not 101 <= gui <= 127:
                    raise AssertionError(f"Bad virtual container {gui}")
            elif kind == 0x13 and gui is not None and payload[0] == gui and not closed:
                content = BytesIO(payload[1:])
                states.append(read_int(content))
                if states != list(range(1, len(states) + 1)) or read_int(content) != 45:
                    raise AssertionError(f"Invalid virtual content {states}")
                if len(states) == 1:
                    send(0x0E, bytes([gui]) + varint(states[0]) + struct.pack(">hb", 4, 0) + b"\x00\x00\x00")
                elif len(states) == 2:
                    stale_at = time.monotonic() + 0.15
                elif len(states) == 3:
                    send(0x0F, bytes([gui]))
            elif kind == 0x12 and gui is not None and payload == bytes([gui]):
                if states != [1, 2, 3]:
                    raise AssertionError(f"Early virtual close {states}")
                closed = True
                print(f"CHUNK_CLIENT virtual click, stale revision, close {states}", flush=True)
            elif kind == 0x40:
                location = struct.unpack_from(">ddd", payload)
                print("CHUNK_CLIENT spawn", location, flush=True)
                if location != (511.5, -60.0, 80.5):
                    raise AssertionError(f"Unexpected player correction {location}")
                send(0, payload[33:])
                send(0x1A, struct.pack(">ddd?", *location, True))
                next_move = time.monotonic() + 1.7
            elif kind == 0x01:
                spawn = BytesIO(payload)
                read_int(spawn)
                spawn.read(16)
                read_int(spawn)
                x, y, z = struct.unpack(">ddd", spawn.read(24))
                if (x, z) == (509.5, 82.5):
                    raise AssertionError("Received a cancelled entity spawn")
                if (x, z) == (508.5, 82.5):
                    if (31, 5) not in loaded or pairs or steps:
                        raise AssertionError("Duplicate or misordered spawn before the player moved")
                    pairs += 1
                    print("CHUNK_CLIENT paired stationary entity after its chunk", flush=True)
            elif kind == 0x0C:
                send(8, struct.pack(">f", 8.0))
            elif kind == 0x26:
                send(0x18, payload)
            elif kind == 0x35:
                send(0x27, payload)
            elif kind == 0x09 and struct.unpack_from(">Q", payload)[0] == (506 << 38 | 83 << 12 | 216):
                if (31, 5) not in loaded:
                    raise AssertionError("Block delta arrived before the chunk")
                delta += 1
            elif kind == 0x6C and b"CHUNK_PROBE_DELTA_SENT" in payload:
                if delta != 1:
                    raise AssertionError(f"Expected a block change while the initial-send gate is closed, got {delta}")
                checked_delta = True
                print("CHUNK_CLIENT received delta during pending send", flush=True)
            elif kind == 0x27:
                key = struct.unpack_from(">ii", payload)
                if key == (31, 5) and key in loaded:
                    raise AssertionError("Duplicate initial chunk")
                loaded.add(key)
            elif kind == 0x21:
                z, x = struct.unpack(">ii", payload)
                if (x, z) in loaded:
                    unloaded.add((x, z))
                    loaded.remove((x, z))
            elif kind == 0x2A:
                position = BytesIO(payload)
                if (read_int(position), read_int(position)) == (31, 5):
                    if (31, 5) not in loaded:
                        raise AssertionError("Light packet without its chunk")
                    if checking_light:
                        light_packets += 1
                        value = marker_light(position)
                        if value is not None:
                            observed.append(value)
            elif kind == 0x6C and b"CHUNK_PROBE_BEGIN_DARK" in payload:
                checking_light = True
                observed.clear()
            elif kind == 0x6C and b"CHUNK_PROBE_BEGIN_RELIGHT" in payload:
                if light_packets != 1 or observed != [0]:
                    raise AssertionError(f"Missing dark update {observed}")
                observed.clear()
            elif kind == 0x6C and b"CHUNK_PROBE_REPAIR_FAILED" in payload:
                raise AssertionError("Light repair failed on server")
            elif kind == 0x6C and b"CHUNK_PROBE_REPAIRED" in payload:
                if light_packets != 2 or observed != [15]:
                    raise AssertionError(f"Expected one packet per repair, got {light_packets} and {observed}")
                checking_light = False
                print(f"CHUNK_CLIENT repair delivered packets={light_packets} light=0,15", flush=True)
                repaired = True
            elif kind == 0x54:
                position = BytesIO(payload)
                centers.add((read_int(position), read_int(position)))
            elif kind == 0x1D:
                raise RuntimeError(f"Play disconnect {payload[:220]!r}")
        raise TimeoutError(f"Movement timed out {pairs=} {steps=} {location=} {centers=} chunks={len(loaded)} unloaded={len(unloaded)}")


def rejected_login(port):
    """The mod refuses only the first admission for this identity."""
    with session(port, "WarpCI", uuid.UUID("249e9798-a268-48d0-b008-abeb02a2b11c"), 3) as (_, send, receive):
        until = time.monotonic() + 15
        while time.monotonic() < until:
            kind, payload = receive()
            if kind in (0x27, 0x47) or b"CHUNK_PROBE_WARP_START" in payload:
                raise AssertionError("Rejected player entered the world")
            if kind == 0x1D:
                if b"multiplayer.disconnect.invalid_player_data" not in payload:
                    raise AssertionError(f"Unexpected rejection {payload[:220]!r}")
                print("CHUNK_CLIENT LOGIN_DENIED no chunks", flush=True)
                return
            if kind == 0x26:
                send(0x18, payload)
        raise TimeoutError("Missing world admission rejection")


def warp(port, target):
    """Observe the actual respawn packets, centre, chunk and movement after a mod veto."""
    with session(port, "WarpCI", uuid.UUID("249e9798-a268-48d0-b008-abeb02a2b11c"), 3) as (client, send, receive):
        deadline = time.monotonic() + 55
        state = "login"
        teleports = 0
        respawns = 0
        approved = False
        locked = reset = False
        radii = {}
        centers, chunks = set(), set()
        while time.monotonic() < deadline:
            if state == "ready" and teleports == 1 and (8, 8) in centers & chunks:
                send(0x1A, struct.pack(">ddd?", 137.5, -60.0, 136.5, True))
                state = "veto"
            if state == "target" and approved and teleports == 2 and (0, 0) in centers & chunks:
                send(0x1A, struct.pack(">ddd?", 8.5, 90.0, 7.5, True))
                state = "moved"
            if not select.select([client], [], [], 0.1)[0]:
                continue
            kind, payload = receive()
            if kind == 0x40:
                position = struct.unpack_from(">ddd", payload)
                expected = (7.5, 90.0, 7.5) if respawns else (136.5, -60.0, 136.5)
                if position != expected or teleports != respawns:
                    raise AssertionError(f"Unexpected transfer correction {position} during {state}")
                send(0, payload[33:])
                send(0x1A, struct.pack(">ddd?", *position, True))
                teleports += 1
            elif kind == 0x47:
                info = BytesIO(payload)
                read_int(info)
                world = info.read(read_int(info)).decode()
                if world != target or state != "allowed" or respawns:
                    raise AssertionError(f"Unexpected respawn {world} during {state}, expected {target}")
                centers.clear()
                chunks.clear()
                radii.clear()
                respawns += 1
                state = "target"
            elif kind in (0x55, 0x62):
                radii[kind] = read_int(BytesIO(payload))
                if locked and not reset and radii[kind] != 2:
                    raise AssertionError(f"Player override replaced by a world broadcast {radii}")
            elif kind == 0x6C:
                if b"CHUNK_PROBE_VIEW_LOCK" in payload:
                    if radii != {0x55: 2, 0x62: 2}:
                        raise AssertionError(f"Missing player overrides {radii}")
                    locked = True
                elif b"CHUNK_PROBE_VIEW_RESET" in payload:
                    if not locked or not respawns or radii != {0x55: 2, 0x62: 2}:
                        raise AssertionError(f"Lost view state during world transfer {radii}")
                    reset = True
                elif b"CHUNK_PROBE_WARP_START" in payload:
                    if state != "login":
                        raise AssertionError(f"Duplicate startup barrier {state}")
                    state = "ready"
                elif b"CHUNK_PROBE_WARP_DENIED" in payload:
                    if state != "veto" or respawns or teleports != 1:
                        raise AssertionError("Veto lost the original client world")
                    send(0x1A, struct.pack(">ddd?", 138.5, -60.0, 136.5, True))
                    state = "allowed"
                elif b"CHUNK_PROBE_WARP_APPROVED" in payload:
                    if state != "target" or not respawns:
                        raise AssertionError("Player moved before respawn")
                    approved = True
                elif b"CHUNK_PROBE_WARP_DONE" in payload:
                    if state != "moved" or (teleports, respawns) != (2, 1):
                        raise AssertionError(f"Bad transfer sequence {state} {teleports} {respawns}")
                    if not reset or radii != {0x55: 3, 0x62: 3}:
                        raise AssertionError(f"Missing default view packets {radii}")
                    print("CHUNK_CLIENT WARP_PASS veto=1 respawn=1 movement=3 view=2,3", flush=True)
                    return
            elif kind == 0x54:
                position = BytesIO(payload)
                centers.add((read_int(position), read_int(position)))
            elif kind == 0x27:
                chunks.add(struct.unpack_from(">ii", payload))
            elif kind == 0x21:
                z, x = struct.unpack(">ii", payload)
                chunks.discard((x, z))
            elif kind == 0x0C:
                send(8, struct.pack(">f", 8.0))
            elif kind == 0x26:
                send(0x18, payload)
            elif kind == 0x35:
                send(0x27, payload)
            elif kind == 0x1D:
                raise RuntimeError(f"Player transfer disconnect {payload[:220]!r}")
        raise TimeoutError(f"Transfer stalled {state=} {respawns=} {teleports=} {centers=} chunks={len(chunks)}")


def round_trip(port, target):
    """The first Bukkit packet listener returns to the same position in a new loader."""
    with session(port, "RoundCI", uuid.UUID("854157ba-b9bb-47ec-bd87-e946c12c95b2"), 3) as (_, send, receive):
        until = time.monotonic() + 35
        worlds, centers, arrivals = [], [0, 0, 0], []
        while time.monotonic() < until:
            kind, payload = receive()
            if kind == 0x47:
                info = BytesIO(payload)
                read_int(info)
                worlds.append(info.read(read_int(info)).decode())
                if len(worlds) > 2 or worlds[0] != target:
                    raise AssertionError(f"Unexpected round trip {worlds}")
            elif kind == 0x40:
                send(0, payload[33:])
                if worlds:
                    arrivals.append(struct.unpack_from(">ddd", payload))
            elif kind == 0x27:
                pos = struct.unpack_from(">ii", payload)
                if len(worlds) == 1:
                    raise AssertionError(f"Unexpected intermediate chunk {pos}")
                if pos == (8, 8):
                    centers[len(worlds)] += 1
            elif kind == 0x6C and b"CHUNK_PROBE_ROUND_OK" in payload:
                if (len(worlds) != 2 or worlds[1] == target or worlds[1].encode() not in payload
                        or centers != [1, 0, 1] or arrivals != [(7.5, 90.0, 7.5), (136.5, -60.0, 136.5)]):
                    raise AssertionError(f"Wrong round trip {worlds} {centers} {arrivals}")
                print("CHUNK_CLIENT ROUND_PASS centers=1,0,1", flush=True)
                return
            elif kind == 0x0C:
                send(8, struct.pack(">f", 8.0))
            elif kind == 0x26:
                send(0x18, payload)
            elif kind == 0x35:
                send(0x27, payload)
            elif kind == 0x1D:
                raise RuntimeError(f"Play disconnect {payload[:220]!r}")
        raise TimeoutError(f"Round trip timed out {worlds} {centers} {arrivals}")


def watch_transfer(port, target, name="WatchCI"):
    """Move inside Watch, initial getUpdateTag or a refresh getUpdateTag."""
    allowed = int(name == "RefreshCI")
    delivered = 0
    with session(port, name, uuid.uuid5(uuid.NAMESPACE_DNS, name), 3) as (_, send, receive):
        until = time.monotonic() + 35
        moved = arrived = False
        while time.monotonic() < until:
            kind, payload = receive()
            if kind == 0x47:
                info = BytesIO(payload)
                read_int(info)
                world = info.read(read_int(info)).decode()
                if moved or world != target:
                    raise AssertionError(f"Unexpected Watch transfer to {world}")
                moved = True
            elif kind == 0x40:
                send(0, payload[33:])
                if moved:
                    if arrived or struct.unpack_from(">ddd", payload) != (7.5, 90.0, 7.5):
                        raise AssertionError("Wrong target after Watch transfer")
                    arrived = True
            elif kind == 0x27:
                x, z = struct.unpack_from(">ii", payload)
                if not moved and (x, z) == (8, 8) and delivered < allowed:
                    delivered += 1
                    continue
                if not arrived or max(abs(x), abs(z)) > 4:
                    raise AssertionError(f"Source chunk delivered across {name} transfer {x} {z}")
                if (x, z) == (0, 0):
                    if delivered != allowed:
                        raise AssertionError(f"{name} initial delivery {delivered} expected {allowed}")
                    print(f"CHUNK_CLIENT {name[:-2].upper()}_PASS source={delivered} target=1", flush=True)
                    return
            elif kind == 0x0C:
                send(8, struct.pack(">f", 8.0))
            elif kind == 0x26:
                send(0x18, payload)
            elif kind == 0x35:
                send(0x27, payload)
            elif kind == 0x1D:
                raise RuntimeError(f"Watch transfer disconnected {payload[:220]!r}")
        raise TimeoutError("Watch transfer did not publish the new world")


def tracking_transfer(port, target, same_slice=False):
    """The first of three observers changes worlds from inside StartTracking."""
    from concurrent.futures import ThreadPoolExecutor

    def observe(index):
        name = f"TrackCI{index + (3 if same_slice else 0)}"
        with session(port, name, uuid.uuid5(uuid.NAMESPACE_DNS, name), 3) as (_, send, receive):
            until = time.monotonic() + 40
            actor = nested = None
            nested_order = []
            changed = removed = loaded = False
            while time.monotonic() < until:
                kind, payload = receive()
                if kind == 0x40:
                    send(0, payload[33:])
                elif kind == 0x27 and struct.unpack_from(">ii", payload) == (8 if same_slice else 9, 8):
                    loaded = True
                elif kind == 0x01:
                    data = BytesIO(payload)
                    entity = read_int(data)
                    data.read(16)
                    read_int(data)
                    position = struct.unpack(">ddd", data.read(24))
                    if position == (141.5, -60.0, 138.5):
                        if nested is not None and nested != entity:
                            raise AssertionError("Unexpected replacement of a tracked entity")
                        nested = entity
                        nested_order.append("add")
                    if position in ((139.25, -60.0, 138.5), (140.25, -60.0, 138.5)):
                        raise AssertionError("Discarded entity sent before pairing was ready")
                    if position == (142.5 if same_slice else 146.5, -60.0, 138.5):
                        if actor is not None or not loaded or changed:
                            raise AssertionError(f"Duplicate or premature pairing for {name}")
                        actor = entity
                elif kind == 0x42:
                    data = BytesIO(payload)
                    for _ in range(read_int(data)):
                        entity = read_int(data)
                        if entity == nested:
                            nested_order.append("remove")
                        if entity == actor:
                            if removed:
                                raise AssertionError(f"Duplicate unpairing for {name}")
                            removed = True
                elif kind == 0x47:
                    data = BytesIO(payload)
                    read_int(data)
                    if changed or actor is None or data.read(read_int(data)).decode() != target:
                        raise AssertionError(f"Unexpected transfer for {name}")
                    changed = True
                elif kind == 0x0C:
                    send(8, struct.pack(">f", 8.0))
                elif kind == 0x26:
                    send(0x18, payload)
                elif kind == 0x35:
                    send(0x27, payload)
                elif kind == 0x1D:
                    raise RuntimeError(f"Observer disconnected {name} {payload[:220]!r}")
                elif kind == 0x6C and b"CHUNK_PROBE_TRACKER_DONE" in payload:
                    if actor is None or not (removed or changed):
                        raise AssertionError(f"Missing pairing or removal for {name}")
                    if not changed and nested_order != ["add", "remove", "add", "remove"]:
                        raise AssertionError(f"Stale removal after a nested show for {name}: {nested_order}")
                    return changed
            raise TimeoutError(f"Missing tracking barrier for {name}")

    with ThreadPoolExecutor(max_workers=3) as pool:
        if sum(pool.map(observe, range(3))) != 1:
            raise AssertionError("Expected one transferring observer")
    print("CHUNK_CLIENT TRACKER_PASS paired=3 transferred=1 stayed=2", flush=True)


def respawn(port, attempt):
    """Death click, plugin respawn, mod veto and event disconnect on one identity."""
    with session(port, "RespawnCI", uuid.UUID("08310535-7e53-4f34-919f-dbd36e6703f2"), 3) as (client, send, receive):
        until = time.monotonic() + 40
        deaths = spawns = positions = moved = 0
        radii = {}
        ready = False
        while time.monotonic() < until:
            if ready and positions == spawns + 1 and spawns == moved + 1:
                send(0x1A, struct.pack(">ddd?", 137.5 + 16 * spawns, -60.0, 136.5, True))
                moved += 1
                ready = False
            if not select.select([client], [], [], 0.1)[0]:
                continue
            kind, payload = receive()
            if kind == 0x40:
                pos = struct.unpack_from(">ddd", payload)
                if pos != (136.5 + 16 * spawns, -60.0, 136.5) or positions != spawns:
                    raise AssertionError(f"Unexpected correction after respawn {attempt=} {pos=} {positions=} {spawns=}")
                send(0, payload[33:])
                send(0x1A, struct.pack(">ddd?", *pos, True))
                positions += 1
            elif kind == 0x3C:
                deaths += 1
                if attempt == 3 or deaths != moved + 1:
                    raise AssertionError(f"Unexpected death {attempt=} {deaths=} {moved=}")
                if deaths != 2:
                    send(0x09, varint(0))
            elif kind in (0x55, 0x62):
                radii[kind] = read_int(BytesIO(payload))
                if spawns and radii[kind] != 2:
                    raise AssertionError(f"Respawn replaced an individual radius {radii}")
            elif kind == 0x47:
                radii.clear()
                spawns += 1
                if attempt != 1 or spawns > 2 or spawns != deaths or positions != spawns:
                    raise AssertionError(f"Invalid respawn packet {attempt=} {deaths=} {spawns=} {positions=}")
            elif kind == 0x6C:
                if b"CHUNK_PROBE_RESPAWN_" in payload:
                    if radii != {0x55: 2, 0x62: 2}:
                        raise AssertionError(f"Missing respawn radii {radii}")
                    if not spawns or f"CHUNK_PROBE_RESPAWN_{spawns}".encode() not in payload:
                        raise AssertionError(f"Unexpected respawn callback {spawns=}")
                    ready = True
                elif b"CHUNK_PROBE_REJOINED" in payload and attempt == 3 and positions == 1:
                    if radii != {0x55: 3, 0x62: 3}:
                        raise AssertionError(f"Old view state survived logout {radii}")
                    print("CHUNK_CLIENT RESPAWN_PASS death=1 plugin=1 veto=1 kick=1 rejoin=1", flush=True)
                    return
            elif kind == 0x0C:
                send(8, struct.pack(">f", 8.0))
            elif kind == 0x26:
                send(0x18, payload)
            elif kind == 0x35:
                send(0x27, payload)
            elif kind == 0x1D:
                if (attempt == 1 and (deaths, spawns, moved) == (3, 2, 2)
                        and b"multiplayer.disconnect.invalid_player_data" in payload):
                    return
                if attempt == 2 and deaths == 1 and b"probe-callback-stop" in payload:
                    return
                raise AssertionError(f"Unexpected respawn disconnect {attempt=} {deaths=} {spawns=} {payload[:220]!r}")
        raise TimeoutError(f"Respawn stalled {attempt=} {deaths=} {spawns=} {positions=} {moved=}")


def persist_death(port, attempt):
    """Leave on the death screen and request a replacement only after logging back in."""
    with session(port, "PersistCI", uuid.UUID("cc954c11-1448-4a2d-b32a-487254301f01"), 3) as (_, send, receive):
        until = time.monotonic() + 30
        requested = restored = False
        spawns = positions = 0
        while time.monotonic() < until:
            kind, payload = receive()
            if kind == 0x40:
                pos = struct.unpack_from(">ddd", payload)
                if pos != (200.5 + 16 * spawns, -60.0, 136.5) or positions != spawns:
                    raise AssertionError(f"Unexpected position {attempt=} {pos=} {positions=}")
                send(0, payload[33:])
                positions += 1
            elif kind == 0x3C and attempt == 0 and not spawns:
                return
            elif kind == 0x47:
                if not requested or spawns:
                    raise AssertionError("Unexpected respawn before confirming saved death")
                spawns += 1
            elif kind == 0x6C and attempt in (1, 2):
                if b"CHUNK_PROBE_REJOIN_DEAD" in payload:
                    requested = True
                    send(0x09, varint(0))
                elif b"CHUNK_PROBE_DEATH_RESTORED" in payload:
                    restored = True
            elif kind == 0x0C:
                send(8, struct.pack(">f", 8.0))
            elif kind == 0x26:
                send(0x18, payload)
            elif kind == 0x35:
                send(0x27, payload)
            elif kind == 0x1D:
                if attempt == 1 and restored and positions == 2 and spawns == 1 and b"probe-save-in-death" in payload:
                    return
                raise AssertionError(f"Persisted death disconnected {payload[:220]!r}")
            if attempt == 2 and restored and positions == 2 and spawns == 1:
                print("CHUNK_CLIENT PERSIST_PASS restored XP and offhand after disconnect and mid-death kick", flush=True)
                return
        raise TimeoutError(f"Persisted death stalled {attempt=} {requested=} {positions=}")
