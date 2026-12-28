"""Check runtime components, test isolation and reporting integrations in the packaged server."""

from io import BytesIO
import json
from pathlib import Path
import sys
import tomllib
from zipfile import ZipFile


# Match specific reporting integrations, not local statistics or game content.
FORBIDDEN = (
    b"com/mohistmc/youer/metrics",
    b"org/bstats/",
    b"bstats.org/submitdata",
    b"io/sentry/",
    b"pufferfish/sentry/",
    b"sentry_dsn",
    b"sentry-dsn",
    b"pulsegraspuploader",
    b"pulsegrasp.upload.",
    b"/api/tools/pulse-grasp",
    b"timingscommand$pastethread",
    b"timings.spigotmc.org/paste",
)
FIXTURES = ("ci/probe/", "ci/modprobe/", "ci/benchmark/", "ci/mount/", "ci/structure/", "ci/client/")
REQUIRED = {
    "com/mohistmc/youer/chunk/MoonriseBridge.class",
    "ca/spottedleaf/moonrise/patches/chunk_system/scheduling/ChunkTaskScheduler.class",
    "ca/spottedleaf/moonrise/patches/chunk_tick_iteration/ChunkTickServerLevel.class",
    "ca/spottedleaf/moonrise/patches/starlight/light/StarLightInterface.class",
    "youer-moonrise.mixins.json",
    "youer-moonrise-neoforge.mixins.json",
    "com/mohistmc/launcher/youer/Main.class",
    "com/mohistmc/youer/feature/pulsegrasp/PulseGrasp.class",
    "org/bukkit/command/defaults/TimingsCommand.class",
}


PROBE_CONFIG = "youer-probe.mixins.json"
OBSERVERS = {"ci/modprobe/mixin/SpawnObserver.class", "ci/modprobe/mixin/BlockTickObserver.class"}


SERVER_CONFIGS = {"neoforge.mixins.json", "youer.mixins.json", "youer-moonrise.mixins.json",
                  "youer-moonrise-neoforge.mixins.json"}


def check_mixins(archive, label):
    metadata = tomllib.loads(archive.read("META-INF/neoforge.mods.toml").decode())
    configs = [entry["config"] for entry in metadata["mixins"]]
    if set(configs) != SERVER_CONFIGS or len(configs) != len(SERVER_CONFIGS):
        raise ValueError(f"{label} has unexpected Mixin registrations: {configs}")
    names = set(archive.namelist())
    seen = set()
    for path in configs:
        config = json.loads(archive.read(path))
        section = "server" if path.startswith("youer-moonrise") else "mixins"
        if (config.get("required") is not True or config.get("injectors", {}).get("defaultRequire") != 1
                or not config.get(section) or config.get("client")
                or config.get("mixins" if section == "server" else "server")):
            raise ValueError(f"{label}!{path} has missing or misplaced required Mixins")
        for entry in config[section]:
            name = (config["package"] + "." + entry).replace(".", "/") + ".class"
            if name in seen or name not in names:
                raise ValueError(f"{label}!{path} has a missing or duplicate Mixin: {name}")
            seen.add(name)
    return len(seen)


def check_fixtures(build):
    fixtures = ("probe/ChunkProbeMod.jar", "probe/ChunkProbe.jar", "benchmark/BukkitBenchmark.jar",
                "benchmark/NeoBenchmark.jar", "benchmark/ShipwreckProbe.jar", "benchmark/MountProbe.jar")
    for path in fixtures:
        with ZipFile(build / path) as archive:
            names = set(archive.namelist())
            metadata = "META-INF/neoforge.mods.toml"
            toml = archive.read(metadata) if metadata in names else b""
            observed = names.intersection(OBSERVERS | {PROBE_CONFIG})
            probe = path == "probe/ChunkProbeMod.jar"
            if observed != (OBSERVERS | {PROBE_CONFIG} if probe else set()) or (PROBE_CONFIG.encode() in toml) != probe:
                sys.exit(f"Misplaced tick observer or Mixin declaration in {path}")
    print("Verified the tick observers are isolated to the integration mod.")


def check_jar(archive, label, missing, violations):
    for entry in archive.infolist():
        name = entry.filename
        missing.discard(name)
        if name == "com/mohistmc/youer/chunk/MoonriseBridge.class":
            count = check_mixins(archive, label)
            print(f"Verified {count} server Mixins in {len(SERVER_CONFIGS)} configurations.")
        if name == PROBE_CONFIG or (name.endswith(".class") and name.startswith(FIXTURES)):
            violations.add(f"{label}!{name} contains a test fixture")
        if name.endswith(".jar"):
            with ZipFile(BytesIO(archive.read(entry))) as nested:
                check_jar(nested, f"{label}!{name}", missing, violations)
        elif name.endswith((".class", ".properties", ".txt", ".yml", ".toml")):
            data = (name.encode() + b"\n" + archive.read(entry)).lower()
            if name.endswith(".toml") and PROBE_CONFIG.encode() in data:
                violations.add(f"{label}!{name} registers a test Mixin config")
            for marker in FORBIDDEN:
                if marker in data:
                    violations.add(f"{label}!{name} contains {marker.decode()}")


def main(path):
    missing = REQUIRED.copy()
    violations = set()
    with ZipFile(path) as server:
        check_jar(server, path.name, missing, violations)
    if missing:
        sys.exit(f"Missing expected server classes: {sorted(missing)}")
    if violations:
        sys.exit("Unexpected code in the server package\n" + "\n".join(sorted(violations)))
    print(f"Checked {path.name} and its libraries for runtime components, test isolation and reporting integrations.")


if __name__ == "__main__":
    if len(sys.argv) not in (2, 3):
        sys.exit("Expected the server JAR and an optional fixture build directory")
    main(Path(sys.argv[1]))
    if len(sys.argv) == 3:
        check_fixtures(Path(sys.argv[2]))
