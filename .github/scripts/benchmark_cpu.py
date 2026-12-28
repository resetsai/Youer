"""CPU budget of the Java process. Throttling deltas cover the shared cgroup, not just Java."""
from pathlib import Path, PurePosixPath
import os
import shutil


def controller_dirs(proc=Path("/proc/self")):
    """Find visible CPU controller ancestors on cgroup v2 and legacy v1."""
    try:
        controllers = (proc / "cgroup").read_text().splitlines()
        mounts = (proc / "mountinfo").read_text().splitlines()
    except OSError:
        return
    paths = {}
    for entry in controllers:
        _, names, current = entry.split(":", 2)
        if not names or "cpu" in names.split(","):
            paths["cgroup" if names else "cgroup2"] = PurePosixPath(current)
    for entry in mounts:
        fields, _, kind = entry.partition(" - ")
        fs, _, options, *_ = kind.split()
        if fs not in paths or (fs == "cgroup" and "cpu" not in options.split(",")):
            continue
        root, target = fields.split()[3:5]
        mount = Path(target.replace(r"\040", " "))
        current = paths[fs]
        if ".." in current.parts:
            current = PurePosixPath("/")
        if current.is_relative_to(root):
            relative = current.relative_to(root)
        else:
            relative = current.relative_to("/")
        node = mount / relative
        while True:
            if node.is_dir():
                yield node
            if node == mount:
                break
            node = node.parent


def cpu_quota(directory):
    if (directory / "cpu.max").is_file():
        value, period = (directory / "cpu.max").read_text().split()
        if value == "max":
            return None
    elif (directory / "cpu.cfs_quota_us").is_file():
        value = (directory / "cpu.cfs_quota_us").read_text()
        period = (directory / "cpu.cfs_period_us").read_text()
    else:
        return None
    return int(value) / int(period) if int(value) > 0 else None


def cpu_capacity():
    cpus = sorted(os.sched_getaffinity(0)) if hasattr(os, "sched_getaffinity") else []
    affinity = len(cpus) or os.cpu_count() or 1
    # ActiveProcessorCount sizes JVM pools but does not bind OS threads.
    pinned = cpus[:4] if len(cpus) > 4 and shutil.which("taskset") else []
    limits = [q for node in controller_dirs() if (q := cpu_quota(node)) is not None]
    quota = min(limits, default=None)
    budget = len(pinned) or affinity
    return dict(affinity=affinity, quota=quota, pinned=pinned, jvm=4, effective=min(budget, quota or budget))


def throttling():
    result = {}
    for index, directory in enumerate(controller_dirs()):
        stats = directory / "cpu.stat"
        if not stats.is_file():
            continue
        data = dict(line.split() for line in stats.read_text().splitlines() if len(line.split()) == 2)
        if "nr_throttled" in data:
            result[index] = (int(data["nr_throttled"]), int(data["throttled_usec"]) if "throttled_usec" in data
                             else int(data.get("throttled_time", "0")) // 1000)
    return result


def throttle_delta(before):
    after = throttling()
    return [{"index": i, "events": after[i][0] - value[0], "usec": after[i][1] - value[1]}
            for i, value in before.items() if i in after]


if __name__ == "__main__":
    from tempfile import TemporaryDirectory
    with TemporaryDirectory() as tmp:
        proc = Path(tmp)
        mount = proc / "unified"
        child = mount / "parent/job"
        child.mkdir(parents=True)
        (proc / "cgroup").write_text("0::/slice/parent/job\n")
        (proc / "mountinfo").write_text(f"21 1 0:42 /slice {mount} rw - cgroup2 cgroup rw\n")
        (mount / "cpu.max").write_text("max 100000")
        (child.parent / "cpu.max").write_text("150000 100000")
        (child / "cpu.max").write_text("400000 100000")
        assert list(map(cpu_quota, controller_dirs(proc))) == [4.0, 1.5, None]
        (proc / "cgroup").write_text("4:cpu,cpuacct:/parent/job\n")
        (proc / "mountinfo").write_text(f"21 1 0:42 / {mount} rw - cgroup cgroup rw,cpu,cpuacct\n")
        (child / "cpu.max").unlink()
        (child / "cpu.cfs_quota_us").write_text("70000")
        (child / "cpu.cfs_period_us").write_text("100000")
        assert cpu_quota(next(controller_dirs(proc))) == .7
    print("Validated CPU quota discovery", cpu_capacity())
