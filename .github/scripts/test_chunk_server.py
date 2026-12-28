"""Boot disposable servers, optionally migrating an original Youer save to the new backend."""
import argparse
from contextlib import suppress
import hashlib
import re
import os
from pathlib import Path
import shutil
import signal
import socket
import subprocess
import tempfile
import time
import zipfile

from check_regions import check_transfer, check_world_transfer, check_stale_edge, check_cold_saves, check_cold_migration
from chunk_client import walk, warp, watch_transfer, round_trip, tracking_transfer, rejected_login, respawn, persist_death
from server_artifacts import install_releases


def write(root, name, contents):
    target = root / name
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(contents, encoding="utf-8")


def boot(root, phase, port, releases, migrate=False):
    client_error = None
    log = root / (phase + ".log")
    with log.open("wb") as stream:
        process = subprocess.Popen([
            "java", "-Xms1G", "-Xmx4G", "-XX:ActiveProcessorCount=4",
            "-Djava.awt.headless=true", "-Dterminal.jline=false", "-Dterminal.ansi=false",
            "-Duser.language=en", "-Duser.country=US",
            "-Djdk.net.hosts.file=" + str(root / "hosts"),
            "-Dyouer.probe.migrate=" + str(migrate).lower(),
            "-Dyouer.probe.releases=" + str(releases).lower(),
            # The removed fallback switch must not silently disable the production engine.
            *(["-Dyouer.moonrise=false"] if phase == "read" else []),
            "-Dyouer.probe.phase=" + phase, "-jar", "server.jar", "nogui",
        ], cwd=root, stdin=subprocess.PIPE, stdout=stream, stderr=subprocess.STDOUT,
           start_new_session=True)
        try:
            if phase == "write":
                deadline = time.monotonic() + 160
                while process.poll() is None and time.monotonic() < deadline:
                    if b"CHUNK_PROBE LOGIN_READY" in log.read_bytes():
                        try:
                            walk(port)
                            ready = time.monotonic() + 40
                            while process.poll() is None and time.monotonic() < ready:
                                match = re.search(rb"CHUNK_PROBE WARP_READY ([a-z0-9._:/-]+)", log.read_bytes())
                                if match and b"CHUNK_PROBE MOD EMPTY_FORCE" in log.read_bytes():
                                    rejected_login(port)
                                    clean = time.monotonic() + 10
                                    while b"CHUNK_PROBE LOGIN_CLEAN" not in log.read_bytes():
                                        if process.poll() is not None or time.monotonic() > clean:
                                            raise AssertionError("Rejected player cleanup did not complete")
                                        time.sleep(0.05)
                                    warp(port, match[1].decode("ascii"))
                                    ready = time.monotonic() + 15
                                    while b"CHUNK_PROBE WARP_PASS" not in log.read_bytes():
                                        if process.poll() is not None or time.monotonic() > ready:
                                            raise AssertionError("Missing world-change cleanup")
                                        time.sleep(0.05)
                                    for name in ("WatchCI", "PacketCI", "RefreshCI", "DelayedCI"):
                                        watch_transfer(port, match[1].decode("ascii"), name)
                                        ready = time.monotonic() + 15
                                        clean = f"CHUNK_PROBE {name[:-2].upper()}_CLEAN".encode()
                                        while clean not in log.read_bytes():
                                            if process.poll() is not None or time.monotonic() > ready:
                                                raise AssertionError(f"Missing {name} cleanup")
                                            time.sleep(0.05)
                                    round_trip(port, match[1].decode("ascii"))
                                    ready = time.monotonic() + 15
                                    while b"CHUNK_PROBE ROUND_CLEAN" not in log.read_bytes():
                                        if process.poll() is not None or time.monotonic() > ready:
                                            raise AssertionError("Missing round-trip cleanup")
                                        time.sleep(0.05)
                                    tracking_transfer(port, match[1].decode("ascii"))
                                    ready = time.monotonic() + 15
                                    while b"CHUNK_PROBE TRACKER_NEXT" not in log.read_bytes():
                                        if process.poll() is not None or time.monotonic() > ready:
                                            raise AssertionError("Missing between-slice cleanup")
                                        time.sleep(0.05)
                                    tracking_transfer(port, match[1].decode("ascii"), same_slice=True)
                                    for session_id in (1, 2, 3):
                                        barrier = b"CHUNK_PROBE TRACKER_CLEAN" if session_id == 1 else (
                                            f"CHUNK_PROBE RESPAWN_CLEAN {session_id - 1}".encode())
                                        ready = time.monotonic() + 15
                                        while barrier not in log.read_bytes():
                                            if process.poll() is not None or time.monotonic() > ready:
                                                raise AssertionError(f"Missing barrier {barrier!r}")
                                            time.sleep(0.05)
                                        respawn(port, session_id)
                                    for attempt, barrier in enumerate((b"CHUNK_PROBE RESPAWN_CLEAN 3", b"CHUNK_PROBE PERSIST_CLEAN 1",
                                                                       b"CHUNK_PROBE PERSIST_CLEAN 2")):
                                        ready = time.monotonic() + 15
                                        while barrier not in log.read_bytes():
                                            if process.poll() is not None or time.monotonic() > ready:
                                                raise AssertionError(f"Missing barrier {barrier!r}")
                                            time.sleep(0.05)
                                        persist_death(port, attempt)
                                    break
                                time.sleep(0.1)
                            else:
                                raise AssertionError("Missing world transfer barrier")
                        except Exception as error:
                            client_error = repr(error)
                            print("CHUNK_CLIENT FAIL", client_error, flush=True)
                            if process.poll() is None:
                                # A synchronous plugin assertion may already have stopped the JVM.
                                with suppress(BrokenPipeError):
                                    process.stdin.write(b"stop\n")
                                    process.stdin.flush()
                        break
                    time.sleep(0.25)
            process.wait(timeout=100 if phase == "write" else 270)
        except subprocess.TimeoutExpired:
            os.killpg(process.pid, signal.SIGQUIT)
            try:
                process.wait(timeout=3)
            except subprocess.TimeoutExpired:
                os.killpg(process.pid, signal.SIGKILL)
                process.wait()
        finally:
            with suppress(BrokenPipeError):
                process.stdin.close()
    output = log.read_text(encoding="utf-8", errors="replace")
    markers = [line for line in output.splitlines() if "CHUNK_PROBE" in line]
    print(*markers, sep="\n", flush=True)
    for line in output.splitlines():
        if ("as the Bukkit adapter" in line or "WorldEdit" in line or "FerriteCore" in line or "Multiverse-Core" in line or "lithium.jar" in line.lower() or "Chunky" in line or "Loaded configuration file for ModernFix" in line or
                "lithium" in line.lower() and any(word in line for word in ("Loaded", "WARN", "ERROR", "disabled"))):
            print(line[:300])
    events = [line.split("CHUNK_PROBE MOD ")[1].strip() for line in markers if "CHUNK_PROBE MOD " in line]
    required = {"INIT", "LOAD", "LIGHT", "TICKET", "SAVE", "UNLOAD", "PREGEN", "EXPIRE", "EARLY", "IO", "PALETTE", "SEEDS", "CLOSED", "RECOVERY", "LIST", "FORCE", "OWNERS", "EQUIPMENT", "SNAPSHOT", "LIGHT_COPIES", "PENDING_LIGHT", "DETACHED", "REENTRANT_SAVE", "TICKET_RECOVER", "CACHE_LIMIT", "SECTION_IO", "WORKER_IO", "CLOSE_IO", "MAILBOX", "INDEX", "STATUS_VIEWS", "DIAGNOSTICS", "SKY_SOURCES", "SNAPSHOT_LIGHT", "PROXY", "FLUID", "DYNAMIC_SHAPE", "DETECTOR", "TICK_DRAWS", "SQUARES", "HEIGHTS", "ENTITY_LISTENERS", "BURST_RELEASED", "RECOVER_ATTACHMENTS", "DECODE_EDITS", "MULTIPART"}
    failures = []
    if phase != "legacy" and (events.count("MACHINE") != 1 or events.count("HOPPER") != 1
                              or events.count("HANDLERS") != 1
                              or events.count("MACHINE_SHUTDOWN" if phase == "write" else "MACHINE_RESTART") != 1
                              or events.count("TEMPLATE_LOOT") != 1
                              or phase == "write" and events.count("MACHINE_ROLLBACK") != 1
                              or events.count("MACHINE_REJECTED" if phase == "write" else "MACHINE_RECOVERED") != 1
                              or output.count(f"CHUNK_PROBE MACHINE {phase}") != 1):
        print(output[-3800:])
        failures.append("Machine lifecycle or Bukkit bridge incomplete")
    if phase == "legacy":
        required.clear()
    elif migrate:
        required.add("MIGRATE")
    if releases:
        required |= {"MODERNFIX", "LITHIUM", "FERRITECORE", "DENY_TRAVEL", "DENY_JOIN", "DISCARD_JOIN"}
        adapter = "com.sk89q.worldedit.bukkit.adapter.impl.v1_21.PaperweightAdapter"
        if (f"Using {adapter} as the Bukkit adapter" not in output
                or "Unsupported WorldEdit property adapter layout" in output
                or "Failed to set block via adapter" in output or "This WorldEdit version does not fully support" in output):
            failures.append("WorldEdit failed to use the 1.21 native adapter")
    if phase == "write":
        required |= {"WATCH", "SEND_DEPENDENCIES", "TICK_SNAPSHOT", "TICK_AFTER_SPAWN", "UNLIT", "CLOSED_LOADS", "REPAIR", "CANCEL", "NATIVE_LIGHT", "COMBINED_LIGHT", "REPAIR_GAP", "DRAIN_REPAIRS", "EDITED", "LOGIN_DENY", "LOGIN_ALLOW", "PLAYER_DENY", "PLAYER_ALLOW", "PLAYER_CHANGED"}
        required |= {"EDGE_SEEDED", "COLD_EMITTER_SEEDED", "EDGE_VALUES", "COLD_PARTIAL", "BORDER_OVERRIDE", "COLD_METADATA", "LIGHT_ATTACH", "EMPTY_FORCE", "ACTIVATION_DISTANCE"}
        if any(events.count(f"UNLOAD_REMOVAL_{i}") != 1 for i in range(2)):
            failures.append("Expected block entity removals at unload and shutdown")
        if events.count("COLD_EDIT") != 2 or events.count("COLD_SAVE") != 2:
            failures.append("Unexpected cold read/write callbacks")
    if phase == "read":
        if releases:
            required |= {"SIBLING_WAITS", "DECODE_WORLD", "CLOSED_STATUS"}
        required |= {"LOAD_STAGES", "COLD_RESTART", "BORDER_RESET", "COLD_METADATA_RESTORED", "DEFER_ENTITY_SAVE"}
        if events.count("DEFER_FULL_SAVE") != 3:
            failures.append("Expected three saves deferred until activation")
        required |= {"READ", "DARK", "RELIT", "EDGE_RESTART", "COLD_EMITTER", "MERGED_EMITTER", "VALID_EMITTER"}
    print(f"NeoForge {phase}: {events} missing={sorted(required.difference(events))}")
    # Accept only errors at exact coordinates deliberately blocked by the test.
    errors = [line for line in output.splitlines() if "Failed to write chunk" in line or "Failed to read chunk" in line]
    if phase == "write":
        for operation, position in (("read", "(992,992)"), ("write", "(960,960)")):
            matches = [line for line in errors if f"Failed to {operation} chunk data for task:" in line
                       and f" at {position} type: CHUNK_DATA," in line]
            if len(matches) == 1:
                errors.remove(matches[0])
            else:
                errors.append(f"Expected one injected {operation} failure at {position}, saw {len(matches)}")
    if phase == "write":
        if "CHUNK_PROBE PERSIST_CLEAN 3" not in output or events.count("KEEP_OVERFLOW") != 1:
            errors.append("Missing persisted respawn")
        if ("CHUNK_PROBE HARDCORE client=1 plugin=1" not in output
                or "CHUNK_PROBE RESPAWN_CLEAN 3" not in output or events.count("CLONE") != 3
                or events.count("DROPS") != 4 or events.count("DROP_XP") != 1
                or events.count("RESPAWN") != 2 or events.count("RESPAWN_DENY") != 1):
            errors.append("Unexpected player respawn callbacks")
        if events.count("COMMAND_DENY") != 1 or events.count("COMMAND_EDIT") != 1:
            errors.append("Unexpected teleport command callbacks")
        if (events.count("TRACKER_TRANSFER") != 2 or events.count("ABANDON_PAIR") != 2
                or events.count("DISCARD_ON_START") != 2 or events.count("DISCARD_BEFORE_SEND") != 2
                or events.count("RANGE_DURING_PAIR") != 2
                or "CHUNK_PROBE TRACKER_CLEAN" not in output):
            errors.append("Unexpected observer callbacks")
        if events.count("ROUND_TRANSFER") != 1 or "CHUNK_PROBE ROUND_CLEAN" not in output:
            errors.append("Unexpected sequence of Watch, Sent or UnWatch after returning to the same chunk")
        for name in ("PACKET", "REFRESH", "DELAYED"):
            if events.count(name + "_WITHDRAWN") != 1 or events.count(name + "_MOVED") != 1:
                failures.append(f"Unpaired {name} visibility events")
        if events.count("WATCH_TRANSFER") != 1 or "CHUNK_PROBE WATCH_CLEAN" not in output:
            errors.append("Unexpected Watch transfer callbacks")
        if "CHUNK_PROBE WARP_PASS" not in output or any(
                events.count(label) != 1 for label in ("LOGIN_DENY", "LOGIN_ALLOW", "PLAYER_DENY", "PLAYER_ALLOW", "PLAYER_CHANGED")):
            errors.append("Unexpected player transfer callbacks")
        relights = [line for line in output.splitlines() if "Relight callback failed at " in line]
        if len(relights) != 1 or "[23, 10]" not in relights[0] or "injected fixture relight callback failure" not in output:
            for index, line in enumerate(output.splitlines()):
                if "Relight callback failed at " in line:
                    print(*output.splitlines()[index:index + 12], sep="\n")
            errors.append("Unexpected relight callbacks " + str(relights))
    if phase != "legacy":
        callbacks = [line for line in output.splitlines() if "Light completion failed at " in line]
        if len(callbacks) != 1 or "[39, 30]" not in callbacks[0] or "injected fixture light callback failure" not in output:
            errors.append("Unexpected light callback failures " + str(callbacks))
        faults = [line for line in output.splitlines() if "Chunk ticket listener failed at " in line]
        if len(faults) != 1 or "(-81,85)" not in faults[0] or "injected fixture ticket failure" not in output:
            errors.append("Unexpected ticket listener failures " + str(faults))
        for label in ("FLUID_CANCEL", "FLUID_EDIT", "FLOW_CANCEL"):
            if output.count("CHUNK_PROBE " + label) != 1:
                errors.append(f"Expected exactly one {label} callback")
        if releases and (events.count("REJOIN") != 1 or events.count("LEAVE") != 1
                         or output.count("Transfer listener failed after removing source ") != 1
                         or "injected fixture leave failure" not in output):
            errors.append("Unexpected nested join or failed transfer cleanup")
        if releases and events.count("DENY_JOIN") != 2:
            errors.append("Expected plugin and command join vetoes")
        if events.count("LOAD") != 1 or events.count("UNLOAD") != 1 or events.count("READ") != int(phase == "read"):
            errors.append("Unbalanced target lifecycle")
        elif events.index("LOAD") > events.index("UNLOAD") or (phase == "read" and events.index("READ") > events.index("LOAD")):
            errors.append("Target data, load and unload events out of order")
    listener_failures = [line for line in output.splitlines() if "Chunk unload listener failed at " in line]
    incomplete = [line for line in output.splitlines() if "Incomplete chunk save" in line]
    save_errors = [line for line in output.splitlines() if "Failed to save chunk" in line]
    refusals = [line for line in output.splitlines() if "Refusing to unload world" in line]
    region_errors = [line for line in output.splitlines() if "Incomplete region flush" in line]
    if phase == "write" and releases:
        blocked = [line for line in errors if "Failed to write chunk data for task:" in line
                   and " at (1280,1280) type: CHUNK_DATA," in line and "probe-extra" in line]
        if (events.count("REFUSE_SAVE") != 1 or "injected fixture save failure" not in output
                or len(save_errors) != 1 or "Failed to save chunk data (0,0)" not in save_errors[0]
                or events.count("REFUSE_REGION") != 1 or len(blocked) != 2 or len(region_errors) != 1
                or "probe-extra" not in region_errors[0] or "(CHUNK_DATA): 1 unsaved" not in region_errors[0]
                or len(refusals) != 2 or any("Refusing to unload world probe-extra after an incomplete chunk save"
                                              not in line for line in refusals)
                or len(incomplete) != 3 or any("probe-extra" not in line for line in incomplete[:2])):
            errors.append(f"Unexpected rejection of an explicit world save: {save_errors} {refusals} {incomplete} {region_errors}")
        else:
            del incomplete[:2]
            for line in blocked:
                errors.remove(line)
            print("CHUNK_PROBE rejected failed callback and region flush, kept the scheduler open and retried")
    else:
        errors.extend(save_errors)
        errors.extend(region_errors)
        errors.extend(refusals)
        if phase == "read" and releases and ("CHUNK_PROBE RETRIED_SAVE" not in output or events.count("RETRIED_REGION") != 1):
            errors.append("Missing persisted inventory or region after retry")
    if phase == "write":
        if (len(listener_failures) != 1 or "[23, 10]" not in listener_failures[0] or len(incomplete) != 1
                or "injected fixture unload failure" not in output or "UNLIT" not in events):
            errors.append("Missing or unexpected shutdown failure in injected fixture")
        else:
            print("CHUNK_PROBE caught the expected unload failure in [23, 10]")
    else:
        errors.extend(listener_failures)
        errors.extend(incomplete)
    errors.extend(failures)
    if errors:
        print(*errors, sep="\n", flush=True)
    if (process.returncode != 0 or errors or f"CHUNK_PROBE PASS {phase}" not in output
            or client_error is not None or (phase == "write" and "CHUNK_PROBE PLAYER" not in output)
            or (releases and f"CHUNK_PROBE CHUNKY {phase} 25" not in output)
            or (releases and output.count(f"CHUNK_PROBE WORLDEDIT {phase}") != 1)
            or (releases and output.count(f"CHUNK_PROBE MOD_PROPERTIES {phase}") != 1)
            or (releases and "CHUNK_PROBE TRANSITIONS" not in output)
            or (releases and phase == "write" and ("CHUNK_PROBE GUARDED_COMMANDS" not in output
                                                   or "CHUNK_PROBE MOD INCREMENTAL_SAVE" not in output))
            or (releases and "CHUNK_PROBE COMPOSE" not in output)
            or (releases and "CHUNK_PROBE ENTITY_TASKS" not in output)
            or (releases and "CHUNK_PROBE STALE_TRANSFER" not in output)
            or (phase == "read" and "CHUNK_PROBE COLD_ENTITIES" not in output)
            or (phase != "legacy" and ("CHUNK_PROBE QUEUE" not in output or "CHUNK_PROBE BURST" not in output))
            or (phase == "write" and "CHUNK_PROBE TRACKING" not in output)
            or (phase == "write" and output.count("CHUNK_PROBE VIRTUAL_GUI") != 1)
            or required.difference(events) or any(event.startswith("FAIL") for event in events)
            or (phase != "legacy" and "Moonrise chunk scheduler, region I/O and Starlight enabled" not in output)
            or (migrate and f"CHUNK_PROBE MIGRATION {phase}" not in output)
            or any(error in output for error in (
                "CHUNK_PROBE FAIL", "Could not pass event", "Exception stopping the server",
                "Failed to save level", "Exception in server tick loop",
                "Could not save data", "Mixin apply failed", "Exception when flushing regions", "Failed to save entity data", "Failed to save poi data",
            ))):
        print(output[:1500], output[-12000:])
        for marker in ('VerifyError:', 'Failed to set block via adapter', 'BukkitImplAdapter', '"Server thread"', 'CHUNK_PROBE FAIL', 'Failed to start the minecraft server', 'Exception in server tick loop'):
            section = output.find(marker)
            if section >= 0:
                print(output[section:section+3900])
        for line in output.splitlines():
            if "Caused by:" in line or "ERROR]" in line or "Mixin" in line and "Exception" in line:
                print(line[:800])
        raise SystemExit(f"Server probe failed during {phase} (exit {process.returncode})")
    if phase != "legacy":
        value, = [line.split("CHUNK_PROBE TRANSFER ", 1)[1].strip() for line in markers if "CHUNK_PROBE TRANSFER " in line]
        check_transfer(root / "async-ci", value, phase == "write")
        if releases:
            ids = {}
            for role in ("move", "stay"):
                prefix = "CHUNK_PROBE PERSISTED_" + role + " "
                ident, = [line.split(prefix, 1)[1].strip() for line in markers if prefix in line]
                ids[role] = ident
            if events.count("REJECT_PERSISTED") != int(phase == "write"):
                raise AssertionError("Wrong number of vetoed persistent transfers")
            check_world_transfer(root, ids)
            return value, ids
        return value


def check_conflict(root):
    # A synthetic, inert low-code mod. The entry point name used to make the
    # launcher move this jar before FML could display the conflict to the owner.
    write(root, "ScalableLuxEntrypoint.java",
          "package ca.spottedleaf.starlight.common; public class ScalableLuxEntrypoint {}\n")
    subprocess.run(["javac", "-proc:none", "-d", "conflict", "ScalableLuxEntrypoint.java"],
                   cwd=root, check=True, timeout=30)
    marker = "ca/spottedleaf/starlight/common/ScalableLuxEntrypoint.class"
    ids = ("moonrise", "starlight", "scalablelux", "canary", "c2me",
           "c2me_rewrites_chunk_system", "c2me_rewrites_chunkio", "c2me_threading_lighting")
    before = {}
    for name in ids:
        conflict = root / f"mods/fixture-{name}.jar"
        with zipfile.ZipFile(conflict, "x") as jar:
            if name == "scalablelux":
                jar.write(root / "conflict" / marker, marker)
            jar.writestr("META-INF/neoforge.mods.toml", f"""modLoader="lowcodefml"
loaderVersion="[1,)"
license="MIT"
[[mods]]
modId="{name}"
version="1.0"
displayName="CI conflict fixture {name}"
""")
        before[conflict] = conflict.read_bytes()
    with (root / "conflict.log").open("wb") as stream:
        process = subprocess.Popen([
            "java", "-Xms1G", "-Xmx4G", "-XX:ActiveProcessorCount=4", "-Djava.awt.headless=true",
            "-Duser.language=en", "-Duser.country=US", "-Dterminal.jline=false", "-Dterminal.ansi=false",
            "-Djdk.net.hosts.file=" + str(root / "hosts"), "-jar", "server.jar", "nogui",
        ], cwd=root, stdin=subprocess.DEVNULL, stdout=stream, stderr=subprocess.STDOUT, start_new_session=True)
        try:
            process.wait(timeout=75)
        except subprocess.TimeoutExpired:
            os.killpg(process.pid, signal.SIGKILL)
            process.wait()
            raise AssertionError("Incompatible engine reached startup")
    output = (root / "conflict.log").read_text(errors="replace").lower()
    diagnostics = [line for line in output.splitlines() if
                   any(word in line for word in ("incompatible", "conflicting", "incompatibilit"))]
    for line in diagnostics[:24]:
        print(line[:400])
    missing = [name for name in ids if not any(re.search(rf"\b{name}\b", line) for line in diagnostics)]
    changed = [path.name for path, data in before.items() if not path.is_file() or path.read_bytes() != data]
    if missing or changed or "chunk_probe mod init" in output or "done (" in output:
        print(output[-3800:])
        raise AssertionError(f"Missing FML rejections {missing}, modified jars {changed}")
    print("CHUNK_PROBE PASS conflict (8 rejected before startup, jars unmodified)")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--accept-eula", required=True, action="store_true",
                        help="You must have agreed to https://aka.ms/MinecraftEULA")
    parser.add_argument("--releases", action="store_true", help="Include pinned WorldEdit, Chunky, Multiverse-Core, FerriteCore, ModernFix and Lithium distributions")
    parser.add_argument("--legacy", type=Path, help="Original server jar or extracted artifact for a save migration test")
    parser.add_argument("server", type=Path)
    parser.add_argument("plugin", type=Path)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="youer-chunks-") as directory:
        root = Path(directory)
        shutil.copyfile(args.server, root / "server.jar")
        (root / "mods").mkdir()
        shutil.copyfile(args.plugin.with_name("ChunkProbeMod.jar"), root / "mods/ChunkProbeMod.jar")
        (root / "plugins").mkdir()
        shutil.copyfile(args.plugin, root / "plugins/ChunkProbe.jar")
        if args.releases:
            install_releases(root)
            write(root, "plugins/bStats/config.yml", "enabled: false\n")
        installed = {path: hashlib.sha256(path.read_bytes()).digest()
                     for folder in ("plugins", "mods") for path in (root / folder).glob("*.jar")}
        write(root, "eula.txt", "eula=true\n")
        write(root, "hosts", f"127.0.0.1 localhost {socket.gethostname()}\n::1 localhost\n")
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            port = sock.getsockname()[1]
        write(root, "server.properties", """server-ip=127.0.0.1
server-port=%d
max-world-size=20000000
network-compression-threshold=-1
online-mode=false
enforce-secure-profile=false
enable-query=false
enable-rcon=false
enable-status=false
view-distance=3
simulation-distance=3
allow-nether=false
generate-structures=false
level-type=minecraft:flat
generator-settings={"biome":"minecraft:plains","layers":[{"block":"minecraft:bedrock","height":1},{"block":"minecraft:dirt","height":2},{"block":"minecraft:grass_block","height":1}]}
level-seed=42
level-name=async-ci
hardcore=true
spawn-monsters=false
spawn-animals=false
""" % port)
        write(root, "config/neoforge-server.toml", "advertiseDedicatedServerToLan = false\n")
        write(root, "youer-config/youer.yml",
              "youer:\n  lang: en_US\n  show_logo: false\n  check_update: false\n")
        write(root, "youer-config/commands.yml", "worlds:\n  enable: true\n")
        write(root, "bukkit.yml", "settings:\n  allow-end: false\n")
        if args.releases:
            write(root, "probe-guard/paper-world.yml",
                  "_version: 31\nchunks:\n  auto-save-interval: 3\n  max-auto-save-chunks-per-tick: 1\n")
        write(root, "spigot.yml", "world-settings:\n  default:\n    seed-mineshaft: 1919\n    seed-buriedtreasure: 4111\n")
        if args.legacy:
            original = args.legacy
            if original.is_dir():
                original, = original.rglob("*-server.jar")
            old = root / "legacy"
            old.mkdir()
            for item in ("eula.txt", "hosts", "server.properties", "bukkit.yml", "spigot.yml", "config/neoforge-server.toml",
                         "youer-config/youer.yml", "plugins/ChunkProbe.jar"):
                (old / item).parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(root / item, old / item)
            shutil.copyfile(original, old / "server.jar")
            boot(old, "legacy", port, False, True)
            for region in ("region/r.2.3.mca", "region/r.3.3.mca", "entities/r.2.3.mca"):
                if (old / "async-ci" / region).stat().st_size <= 8192:
                    raise SystemExit(f"Empty migration file {region}")
            shutil.copytree(old / "async-ci", root / "async-ci")
        # A non-file target forces two failed writes. A sector header with zero stream
        # length must surface as an I/O failure rather than an absent chunk.
        regions = root / "async-ci/region"
        regions.mkdir(parents=True, exist_ok=True)
        (regions / "r.30.30.mca").mkdir()
        broken = (513).to_bytes(4, "big") + bytes(3 * 4096 - 4)
        with (regions / "r.31.31.mca").open("xb") as stream:
            stream.write(broken)
        stored_uuid = boot(root, "write", port, args.releases, bool(args.legacy))
        check_stale_edge(regions)
        check_cold_saves(regions)
        if (regions / "r.31.31.mca").read_bytes() != broken:
            raise SystemExit("Corrupt chunk was overwritten")
        for region in ("r.1.2.mca", "r.2.2.mca"):
            file = root / "async-ci/region" / region
            if not file.exists() or file.stat().st_size <= 8192:
                raise SystemExit(f"Missing generated region {region}")
        if boot(root, "read", port, args.releases, bool(args.legacy)) != stored_uuid:
            raise AssertionError("Transferred UUID changed on restart")
        check_cold_migration(regions)
        check_conflict(root)
        for path, digest in installed.items():
            if not path.is_file() or hashlib.sha256(path.read_bytes()).digest() != digest:
                raise AssertionError(f"Installed file changed during testing: {path.name}")


if __name__ == "__main__":
    main()
