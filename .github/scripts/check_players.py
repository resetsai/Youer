"""Real loopback clients with a per-entity correctness barrier before measuring server tick cost."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from io import BytesIO
import json
import os
from pathlib import Path
import platform
import re
import select
import socket
import statistics
import struct
import subprocess
import tempfile
import threading
import time
import uuid

from benchmark_chunks import install, run, profile, worker_settings, parse, parse_comparison, paired_settings, verify_pair
from server_artifacts import install_releases
from benchmark_cpu import cpu_capacity
from chunk_client import read_int, session
from test_chunk_server import write

CLIENTS = 6
PER_CLIENT = 256
SERVERS = {"bukkit": ("original", "youer", "paper", "purpur"), "neo": ("original", "neoforge", "youer")}


def configure_loopback(root, port):
    write(root, "bukkit.yml", "settings:\n  allow-end: false\n  connection-throttle: -1\n")
    write(root, "server.properties", """server-ip=127.0.0.1
server-port=%d
network-compression-threshold=-1
online-mode=false
enforce-secure-profile=false
enable-query=false
enable-rcon=false
enable-status=false
view-distance=4
simulation-distance=4
allow-nether=false
generate-structures=false
level-type=minecraft:flat
generator-settings={"biome":"minecraft:plains","layers":[{"block":"minecraft:bedrock","height":1},{"block":"minecraft:dirt","height":2},{"block":"minecraft:grass_block","height":1}]}
level-seed=417109
level-name=workload
spawn-monsters=false
spawn-animals=false
spawn-npcs=false
allow-flight=true
sync-chunk-writes=true
max-tick-time=90000
""" % port)


class Clients:
    success_marker = "PLAYER_BENCH PASS"

    def __init__(self, root, dense, soak_minutes=0):
        self.soak_minutes = soak_minutes
        self.root, self.dense = root, dense
        self.token = uuid.uuid4().hex
        self.sockets = [None] * CLIENTS
        self.barriers = {name: [threading.Event() for _ in range(CLIENTS)]
                         for name in ("ready", "paused", "away", "returned", "done")}
        self.progress = [None] * CLIENTS
        self.move = threading.Event()
        self.stop = threading.Event()
        self.results = []
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            self.port = sock.getsockname()[1]
        configure_loopback(root, self.port)

    @staticmethod
    def expected_view(center_x, center_z):
        # ChunkTrackingView.isWithinDistance(..., 4, ..., true), including its outer border.
        result = set()
        for x in range(-5, 6):
            for z in range(-5, 6):
                a, b = sorted((max(0, abs(x) - 1), max(0, abs(z) - 1)))
                if a * a + max(0, b - 1) ** 2 < 16:
                    result.add((center_x + x, center_z + z))
        return result

    def serve(self, index):
        center = 1032.5 + (0 if self.dense else 256 * index)
        lane = 1032.5 + (2 * index - 5 if self.dense else 0)
        expected = {key: coord for key, (group, coord) in self.stands.items() if self.dense or index == group}
        footprint = {(int(x) >> 4, int(z) >> 4) for x, z in expected.values()}
        route = {((int(center) >> 4) + dx, 64) for dx in (-1, 0, 1)}
        home, away = (center, -60.0, lane), (center, -60.0, lane + 160)
        view = self.expected_view(int(center) >> 4, int(lane) >> 4)
        transitions, started = {}, None
        active, paired, loaded, centers = {}, set(), set(), set()
        location, next_move, steps, direction = None, 0, 0, 1
        approach, approach_time, before_walk = 0, 0, None
        before_packet, after_walk, sampled_chunks = None, None, None
        phase, early, batches, corrections, removed = "spawn", 0, 0, 0, 0
        name = f"PerfClient{index}"
        pause, finish = (self.token + "-pause").encode(), (self.token + "-finish").encode()

        def connected(client):
            self.sockets[index] = client
            if self.stop.is_set():
                raise RuntimeError("Client workload already ended")

        def confirm(stage):
            self.barriers[stage][index].set()

        with session(self.port, name, uuid.uuid5(uuid.NAMESPACE_DNS, name), 4, connected) as (client, send, receive):
            while not self.stop.is_set():
                now = time.monotonic()
                if started is not None and phase not in transitions:
                    if ((phase in ("home", "returned") and len(active) == len(expected) and footprint <= loaded)
                            or (phase == "away" and not active and not footprint.intersection(loaded)
                                and (int(center) >> 4, int(away[2]) >> 4) in loaded)):
                        transitions[phase] = round((now - started) * 1000, 3)
                # Vanilla can wait for an actual player section change before updating
                # an existing stationary entity. Walk the same short round trip in every
                # engine, before the correctness barrier and outside all sample windows.
                if (phase in ("home", "away", "returned") and approach < 21 and now >= approach_time
                        and (phase == "away" or footprint <= loaded)):
                    x, y, z = location
                    step = 0 if approach == 0 else (1 if approach <= 10 else -1)
                    if approach == 0 or (int(x + step) >> 4, int(z) >> 4) in loaded:
                        if phase == "home" and approach == 0:
                            before_packet = len(active)
                        if phase == "home" and approach == 1:
                            before_walk = len(active)
                        location = x + step, y, z
                        send(0x1A, struct.pack(">ddd?", *location, True))
                        approach += 1
                        approach_time = now + 0.1
                if approach == 21 and now >= approach_time:
                    if phase == "home" and after_walk is None:
                        after_walk = len(active)
                    if phase in ("home", "returned") and len(active) == len(expected) and footprint <= loaded:
                        confirm("ready" if phase == "home" else "returned")
                    if (phase == "away" and not active and not footprint.intersection(loaded)
                            and (int(center) >> 4, int(away[2]) >> 4) in loaded):
                        confirm("away")
                moving = phase == "home" and self.move.is_set()
                if moving and sampled_chunks is None:
                    sampled_chunks = len(loaded)
                    if loaded != view:
                        raise AssertionError(f"{name} view before movement missing={view - loaded} extra={loaded - view}")
                if moving and now >= next_move:
                    x, y, z = location
                    if abs(x - center) == 11:
                        direction = -direction
                    x += direction
                    if (int(x) >> 4, int(z) >> 4) not in loaded:
                        raise AssertionError(f"{name} moved into an unsent chunk at {x},{z}")
                    send(0x1A, struct.pack(">ddd?", x, y, z, True))
                    location = x, y, z
                    steps += 1
                    next_move = max(next_move + 0.1, now + 0.08)
                if not select.select([client], [], [], 0.015)[0]:
                    continue
                kind, data = receive()
                if kind == 0x40:
                    values = struct.unpack_from(">ddd", data)
                    flags = data[32]
                    last = location or (0, 0, 0)
                    location = tuple(v + (last[i] if flags & (1 << i) else 0) for i, v in enumerate(values))
                    # An extra immediate move here races the server's firstGood position
                    # when the NeoForge driver teleports at the end of a server tick.
                    send(0, data[33:])
                    approach, approach_time = 0, time.monotonic() + 0.5
                    started = time.monotonic()
                    if phase == "spawn":
                        if location == home:
                            phase = "home"
                    elif phase == "paused" and location == away:
                        phase = "away"
                    elif phase == "away" and location == home and self.barriers["away"][index].is_set():
                        phase = "returned"
                    else:
                        corrections += 1
                        raise AssertionError(f"{name} unexpected correction at {location} in {phase}")
                elif kind == 0x01:
                    packet = BytesIO(data)
                    entity = read_int(packet)
                    key = packet.read(16)
                    read_int(packet)
                    x, y, z = struct.unpack(">ddd", packet.read(24))
                    if key in self.stands:
                        if key not in expected or entity in active or key in paired or phase == "paused":
                            raise AssertionError(f"{name} duplicate or foreign stand {entity} in {phase}")
                        if (x, z) != expected[key] or y != -60:
                            raise AssertionError(f"{name} stand at unexpected location {(x, y, z)}")
                        if (int(x) >> 4, int(z) >> 4) not in loaded:
                            early += 1
                        active[entity] = key
                        paired.add(key)
                elif kind == 0x42:
                    packet = BytesIO(data)
                    for _ in range(read_int(packet)):
                        entity = read_int(packet)
                        if entity in active:
                            if phase not in ("paused", "away"):
                                raise AssertionError(f"{name} lost tracked stand {entity} in {phase}")
                            paired.remove(active.pop(entity))
                            removed += 1
                elif kind == 0x0C:
                    batches += 1
                    send(8, struct.pack(">f", 8.0))
                elif kind == 0x26:
                    send(0x18, data)
                elif kind == 0x35:
                    send(0x27, data)
                elif kind == 0x27:
                    loaded.add(struct.unpack_from(">ii", data))
                elif kind == 0x21:
                    z, x = struct.unpack(">ii", data)
                    loaded.discard((x, z))
                elif kind == 0x54 and moving:
                    packet = BytesIO(data)
                    centers.add((read_int(packet), read_int(packet)))
                elif kind == 0x1D:
                    raise EOFError(f"{name} play disconnect {data[:140]!r}")
                elif kind == 0x6C and pause in data:
                    if phase != "home" or steps < 235 or not route <= centers or len(active) != len(expected):
                        raise AssertionError(f"{name} incomplete movement: {phase=} {steps=} {centers=} {len(active)=}")
                    phase = "paused"
                    confirm("paused")
                elif kind == 0x6C and finish in data:
                    if (phase != "returned" or paired != expected.keys() or not footprint <= loaded
                            or len(active) != len(expected) or removed != len(expected)):
                        raise AssertionError(f"{name} failed final tracking check in {phase}")
                    confirm("done")
                    self.stop.wait(15)
                    return dict(client=index, stands=len(active), early=early, moves=steps, batches=batches,
                                centers=len(centers), corrections=corrections, removed=removed,
                                paired_again=len(paired), before_packet=before_packet, before_walk=before_walk,
                                after_walk=after_walk, sampled_chunks=sampled_chunks, transition_ms=transitions)
                self.progress[index] = (phase, len(active), removed, len(loaded), len(footprint - loaded), steps, approach)
        raise AssertionError(f"{name} stopped before final marker")

    def supervise(self, process, log):
        deadline = time.monotonic() + 210
        while b"PLAYER_BENCH READY" not in log.read_bytes():
            if process.poll() is not None or time.monotonic() > deadline:
                raise RuntimeError("Server did not start the real-client workload")
            time.sleep(0.25)
        self.stands = {}
        for line in (self.root / "stands.txt").read_text().splitlines():
            group, identity, x, z = line.split()
            self.stands[uuid.UUID(identity).bytes] = (int(group), (float(x), float(z)))
        if len(self.stands) != CLIENTS * PER_CLIENT:
            raise ValueError(f"Bad stand count {len(self.stands)}")
        deadline = time.monotonic() + 160 + self.soak_minutes * 75
        with ThreadPoolExecutor(max_workers=CLIENTS) as pool:
            clients = []
            armed = set()
            try:
                for index in range(CLIENTS):
                    clients.append(pool.submit(self.serve, index))
                    time.sleep(0.25)
                started = time.monotonic()
                offset = 0
                buffered = b""
                while time.monotonic() < deadline:
                    with log.open("rb") as stream:
                        stream.seek(offset)
                        data = buffered + stream.read()
                        offset = stream.tell()
                    if b"PLAYER_BENCH PASS" in data:
                        break
                    if process.poll() is not None or b"PLAYER_BENCH FAIL" in data:
                        raise RuntimeError("Server exited during the real-client workload")
                    for request in clients:
                        if request.done():
                            request.result()
                            raise RuntimeError("Client stopped early")
                    for stage, events in self.barriers.items():
                        if stage not in armed and all(event.is_set() for event in events):
                            (self.root / f"clients.{stage}").touch()
                            armed.add(stage)
                    if "ready" not in armed and time.monotonic() - started > 60:
                        raise TimeoutError(f"Initial pairing stalled {self.progress}")
                    if b"PLAYER_BENCH MOVE" in data:
                        self.move.set()
                    buffered = data[-48:]
                    time.sleep(0.05)
                else:
                    raise TimeoutError(f"Client scenario stalled {armed} {self.progress}")
                if "done" not in armed:
                    raise AssertionError("Server stopped before the client barrier")
            finally:
                self.stop.set()
                if "done" not in armed:
                    for sock in self.sockets:
                        if sock is not None:
                            try:
                                sock.shutdown(socket.SHUT_RDWR)
                            except OSError:
                                pass
            self.results = [request.result() for request in clients]


def summarize(output, clients, soak_minutes=0):
    samples = []
    for line in output.splitlines():
        if "PLAYER_BENCH sample " not in line:
            continue
        row = {}
        for item in line.split("PLAYER_BENCH sample ", 1)[1].split():
            key, value = item.split("=", 1)
            row[key] = value if key == "phase" else float(value)
        samples.append(row)
    summary = {}
    moving = soak_minutes * 12 if soak_minutes else 4
    if len(clients) != CLIENTS or len(samples) != 4 + moving:
        raise AssertionError(f"Bad sample count: {len(clients)} clients, {len(samples)} windows")
    for phase in ("stationary", "moving"):
        rows = [r for r in samples if r["phase"] == phase]
        expected = 4 if phase == "stationary" else moving
        if [r["window"] for r in rows] != list(range(1, expected + 1)) or any(r["ticks"] != 100 for r in rows):
            raise AssertionError("Missing or repeated windows")
        summary[phase] = {key: round(statistics.median(r[key] for r in rows), 4)
                          for key in ("p50_ms", "p95_ms", "p99_ms", "gap95_ms", "cpu_ms_tick", "main_ms_tick", "main_bytes_tick")}
        summary[phase]["moves"] = sum(int(r["moves"]) for r in rows)
        summary[phase]["gc_ms"] = sum(int(r["gc_ms"]) for r in rows)
        summary[phase]["comparable"] = (not any(row["early"] for row in clients) and
                                         all(4800 <= r["wall_ms"] <= 5200 for r in rows) and
                                         (phase == "stationary" or all(47 <= r["min_blocks"] <= r["max_blocks"] <= 53
                                                                     and 286 <= r["moves"] <= 314 for r in rows)))
        summary[phase]["max_ms"] = max(r["max_ms"] for r in rows)
        summary[phase]["max_p95_ms"] = max(r["p95_ms"] for r in rows)
        if soak_minutes:
            summary[phase]["comparable"] = False
            slow = sum(not 4800 <= r["wall_ms"] <= 5200 for r in rows)
            summary[phase]["slow_windows"] = slow
            if max(r["wall_ms"] for r in rows) > 9000 or summary[phase]["max_ms"] > 4000:
                raise AssertionError(f"Severe stall during {phase}")
            if phase == "moving" and any(c["moves"] < 550 * soak_minutes for c in clients):
                raise AssertionError("Insufficient movement during soak")
    return dict(samples=samples, clients=clients, summary=summary)


def variants(args, driver):
    if args.control:
        for index in range(args.pairs):
            order = ("control", "youer")
            if (index % 2 == 1) != args.reverse:
                order = order[::-1]
            for flavor in order:
                yield flavor, "/pair" + str(index + 1)
    else:
        entries = SERVERS[driver]
        for flavor in (reversed(entries) if args.reverse else entries):
            if not args.servers or flavor in args.servers:
                yield flavor, ""


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--accept-eula", required=True, action="store_true",
                        help="You must have agreed to https://aka.ms/MinecraftEULA")
    parser.add_argument("--original", type=Path)
    parser.add_argument("--control", type=Path, help="Pair this Moonrise Youer build with --youer, alternating order")
    parser.add_argument("--pairs", type=int, default=3, choices=range(1, 9))
    parser.add_argument("--profile", action="store_true", help="Collect diagnostic profiles outside comparative runs")
    parser.add_argument("--trace-saves", action="store_true", help="Sample the first full save in an isolated soak")
    parser.add_argument("--soak-minutes", type=int, default=0, choices=range(0, 121), metavar="N",
                        help="Stress Youer with six clients, release mods/plugins and a cold chunk rotation")
    parser.add_argument("--drivers", nargs="+", choices=tuple(SERVERS), default=tuple(SERVERS))
    parser.add_argument("--reverse", action="store_true", help="Reverse the JVM order in each driver")
    for option in ("youer", "fixtures"):
        parser.add_argument("--" + option, type=Path, required=True)
    parser.add_argument("--servers", choices=("youer", "original", "paper", "purpur", "neoforge"), nargs="+")
    parser.add_argument("--layout", choices=("dense", "spread"), nargs="+", default=("spread", "dense"))
    args = parse_comparison(parser)
    if args.trace_saves and args.soak_minutes < 6:
        parser.error("--trace-saves requires at least six minutes of soak time")
    if args.soak_minutes and (args.profile or args.control or args.servers != ["youer"] or args.drivers != ["bukkit"]
                              or len(args.layout) != 1):
        parser.error("--soak-minutes requires one layout, --servers youer --drivers bukkit, without --profile or --control")
    if args.control and (args.profile or args.servers or args.original):
        parser.error("--control runs only the two supplied jars without JFR")
    if not args.control and not args.original and (not args.servers or "original" in args.servers):
        parser.error("--original is required when the baseline is selected")
    args.rounds, args.side = 0, 0
    destination = Path("players-profile.json" if args.profile else "players-results.json")
    environment = dict(cpu=os.cpu_count(), capacity=cpu_capacity(), platform=platform.platform(), commit=os.getenv("GITHUB_SHA"),
                       players=CLIENTS, profiled=args.profile or args.trace_saves, reverse=args.reverse, entities=CLIENTS * PER_CLIENT, distance=4,
                       soak_minutes=args.soak_minutes, compare_workers=args.compare_workers, control=os.getenv("CONTROL_SHA"),
                       seed=417109, pairs=args.pairs if args.control else None, drivers=args.drivers, layouts=args.layout,
                       java=subprocess.check_output(["java", "-version"], stderr=subprocess.STDOUT, text=True))
    if Path("/proc/cpuinfo").exists():
        environment["model"] = next(line for line in Path("/proc/cpuinfo").read_text().splitlines() if line.startswith("model name"))
    print("PLAYERS ENV", environment, flush=True)
    results, failures = {}, []
    for layout in args.layout:
        for driver in args.drivers:
            for flavor, suffix in variants(args, driver):
                label = f"{layout}/{driver}/{flavor}{suffix}"
                print("PLAYERS START", label, flush=True)
                entry = results[label] = {}
                try:
                    with tempfile.TemporaryDirectory(prefix="youer-players-") as directory:
                        root = Path(directory) / "server"
                        launch, entry["jar_sha256"] = install(root, flavor, driver, args)
                        if flavor in ("paper", "purpur"):
                            with (root / "config/paper-global.yml").open("a") as out:
                                out.write("chunk-system:\n  worker-threads: 2\n  io-threads: 1\n")
                        if args.soak_minutes:
                            install_releases(root)
                        clients = Clients(root, layout == "dense", args.soak_minutes)
                        settings = ("-Dbench.players=true", "-Dbench.dense=" + str(clients.dense).lower(),
                                    "-Dbench.session=" + clients.token, f"-Dbench.soakMinutes={args.soak_minutes}")
                        if args.trace_saves:
                            settings += ("-Dbench.traceSaves=true",)
                        settings, expected = paired_settings(args.compare_workers, flavor == "control", settings)
                        server = "youer" if flavor == "control" else flavor
                        output = run(root, launch, server, "players", args, settings, clients=clients)
                        entry["resources"] = args.resources
                        threads = entry["threads"] = worker_settings(output, settings)
                        if server in ("youer", "paper", "purpur") and (
                                threads.get("workers") != expected or threads.get("io") != 1):
                            raise AssertionError(f"Unmatched worker settings {label}: {threads}")
                        if args.compare_workers:
                            observed = re.findall(r"PLAYER_BENCH workers=(\d+)", output)
                            if observed != [str(expected)]:
                                raise AssertionError(f"Unexpected live worker count {label}: {observed}")
                            entry["measured_workers"] = expected
                        entry.update(summarize(output, clients.results, args.soak_minutes))
                        if args.soak_minutes:
                            ticks = [dict((k, float(v)) for k, v in (pair.split("=", 1) for pair in line.split()))
                                     for line in re.findall(r"PLAYER_BENCH tick ([^\r\n]+)", output)]
                            entry["slow_or_saving_ticks"] = ticks
                            saves = [tick for tick in ticks if tick["saves"]]
                            if args.soak_minutes >= 6 and not saves:
                                raise AssertionError("No world save during the soak")
                            if saves:
                                print("SOAK SAVE", len(saves), "first", saves[0], "max suffix ms",
                                      max(tick["suffix_ms"] for tick in saves), flush=True)
                            if args.trace_saves:
                                entry["save_samples"] = int(re.search(r"PLAYER_BENCH save_samples=(\d+)", output)[1])
                                entry["save_sites"] = dict((site, int(count)) for site, count in
                                                           re.findall(r"PLAYER_BENCH save_site (\S+)=(\d+)", output))
                            entry["rotation"] = parse(output)
                            done = entry["rotation"][-1]
                            if (done["kind"] != "done" or done["phase"] != "soak" or done["errors"]
                                    or done["cycles"] < args.soak_minutes * 20):
                                raise AssertionError(f"Insufficient completed rotations {done}")
                            entry["restart"] = run(root, launch, server, "verify", args)
                            verify = entry["restart"][-1]
                            if verify["phase"] != "verify" or verify["errors"] or verify["loads"] != 256:
                                raise AssertionError(f"Incomplete restart {verify}")
                            print("SOAK VERIFIED", label, done, verify, flush=True)
                        if args.profile:
                            for values in entry["summary"].values():
                                values["comparable"] = False
                            entry["profile"] = profile(root / "players.jfr", require_worker=False)
                        entry["transition_ms"] = {
                            stage: [row["transition_ms"][stage] for row in clients.results]
                            for stage in ("home", "away", "returned")
                        }
                        print("PLAYERS TRANSITION", label, entry["transition_ms"], flush=True)
                        early = sum(row["early"] for row in clients.results)
                        print("PLAYERS APPROACH", label, "before_packet", [row["before_packet"] for row in clients.results],
                              "after_walk", [row["after_walk"] for row in clients.results],
                              "chunks", [row["sampled_chunks"] for row in clients.results], flush=True)
                        print("PLAYERS CHECK", label, "moves", [row["moves"] for row in clients.results],
                              "before_walk", [row["before_walk"] for row in clients.results],
                              "paired", sum(row["stands"] for row in clients.results),
                              "removed", sum(row["removed"] for row in clients.results),
                              "paired_again", sum(row["paired_again"] for row in clients.results),
                              "before_chunk", early, flush=True)
                        if not args.profile and not args.soak_minutes and any(
                                not data["comparable"] for data in entry["summary"].values()):
                            raise AssertionError("Unmatched packets, movement or measurement duration")
                        if early and server == "youer":
                            raise AssertionError("Entity spawn before its chunk")
                        for phase, values in entry["summary"].items():
                            print("PLAYERS RESULT", label, phase, values, flush=True)
                except Exception as error:
                    entry["error"] = repr(error)
                    print("PLAYERS ERROR", label, repr(error), flush=True)
                    failures.append(label)
                finally:
                    destination.write_text(json.dumps(dict(environment=environment, results=results), indent=2) + "\n")
    if failures:
        raise SystemExit(f"Incomplete or invalid runs: {failures}")
    if args.control:
        # Keep every sample and paired ratio. Do not mix machines or layouts.
        for layout in args.layout:
            for driver in args.drivers:
                def pair(flavor, n):
                    return results[f"{layout}/{driver}/{flavor}/pair{n}"]
                for phase in pair("youer", 1)["summary"]:
                    for metric in ("p50_ms", "p95_ms", "main_ms_tick", "cpu_ms_tick", "main_bytes_tick"):
                        ratios = []
                        for n in range(1, args.pairs + 1):
                            old, new = pair("control", n), pair("youer", n)
                            verify_pair(old["jar_sha256"], new["jar_sha256"], args.compare_workers)
                            ratios.append(new["summary"][phase][metric] / old["summary"][phase][metric])
                        print("PAIRED", layout, driver, phase, metric,
                              "new/control", [round(r, 4) for r in ratios],
                              "median", round(statistics.median(ratios), 4), flush=True)


if __name__ == "__main__":
    main()
