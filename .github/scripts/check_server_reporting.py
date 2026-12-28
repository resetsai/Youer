"""Check runtime components, test isolation and reporting integrations in the packaged server."""

from io import BytesIO
from pathlib import Path
import sys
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


def check_jar(archive, label, missing, violations):
    for entry in archive.infolist():
        name = entry.filename
        missing.discard(name)
        if name.endswith(".class") and name.startswith(FIXTURES):
            violations.add(f"{label}!{name} contains a test fixture")
        if name.endswith(".jar"):
            with ZipFile(BytesIO(archive.read(entry))) as nested:
                check_jar(nested, f"{label}!{name}", missing, violations)
        elif name.endswith((".class", ".properties", ".txt", ".yml", ".toml")):
            data = (name.encode() + b"\n" + archive.read(entry)).lower()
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
    if len(sys.argv) != 2:
        sys.exit("Expected exactly one server JAR")
    main(Path(sys.argv[1]))
