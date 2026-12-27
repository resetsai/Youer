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


def walk(port):
    with session(port, "ChunkCI", uuid.UUID("1407b29f-08bf-4fed-9e36-343ac6f73cb0"), 3) as (client, send, receive):
        deadline = time.monotonic() + 60
        loaded = set()
        centers = set()
        unloaded = set()
        location = None
        next_move = 0
        steps = 0
        pairs = 0
        light_packets = 0
        repaired = False
        while time.monotonic() < deadline:
            now = time.monotonic()
            if location is not None and now >= next_move:
                x, y, z = location
                if x >= 625.5 and (39, 5) in centers and (39, 5) in loaded and (31, 5) in unloaded:
                    print(f"CHUNK_CLIENT PASS moves={steps} loaded={len(loaded)} centers={len(centers)} unloaded={len(unloaded)}", flush=True)
                    return
                if repaired and pairs == 1 and x < 625.5 and (31, 5) in (loaded | unloaded) and (int(x + 1) >> 4, 5) in loaded:
                    x += 1
                    steps += 1
                    send(0x1A, struct.pack(">ddd?", x, y, z, True))
                    location = x, y, z
                next_move = now + 0.1
            if not select.select([client], [], [], 0.025)[0]:
                continue
            kind, payload = receive()
            if kind == 0x40:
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
            elif kind == 0x27:
                loaded.add(struct.unpack_from(">ii", payload))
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
                    light_packets += 1
            elif kind == 0x6C and b"CHUNK_PROBE_REPAIR_FAILED" in payload:
                raise AssertionError("Light repair failed on server")
            elif kind == 0x6C and b"CHUNK_PROBE_REPAIRED" in payload:
                if light_packets < 2:
                    raise AssertionError("Repair completed before both light packets")
                print(f"CHUNK_CLIENT repair delivered packets={light_packets}", flush=True)
                repaired = True
            elif kind == 0x54:
                position = BytesIO(payload)
                centers.add((read_int(position), read_int(position)))
            elif kind == 0x1D:
                raise RuntimeError(f"Play disconnect {payload[:220]!r}")
        raise TimeoutError(f"Movement timed out {pairs=} {steps=} {location=} {centers=} chunks={len(loaded)} unloaded={len(unloaded)}")
