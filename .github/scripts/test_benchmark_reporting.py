"""Exercise failure classification and forward/reverse pairing without starting a server."""
from contextlib import redirect_stdout
from io import BytesIO, StringIO
import json
from unittest import TestCase, main
from unittest.mock import patch
from zipfile import ZipFile

from benchmark_chunks import callback_evidence, check_worker_samples, paired_settings, verify_pair
from check_server_reporting import check_mixins, SERVER_CONFIGS
from stream_chunks import balanced_trials


class ReportTest(TestCase):
    def test_mixin_registration(self):
        def check(paths, omit=None, misplaced=None):
            with ZipFile(BytesIO(), "w") as archive:
                archive.writestr("META-INF/neoforge.mods.toml", "".join(f'[[mixins]]\nconfig="{path}"\n' for path in paths))
                for i, path in enumerate(sorted(SERVER_CONFIGS)):
                    section = "server" if path.startswith("youer-moonrise") else "mixins"
                    if path == misplaced:
                        section = "mixins"
                    archive.writestr(path, json.dumps({"required": True, "injectors": {"defaultRequire": 1},
                                                      "package": "fixture", section: [f"Test{i}"]}))
                    if i != omit:
                        archive.writestr(f"fixture/Test{i}.class", b"fixture")
                return check_mixins(archive, "fixture")

        self.assertEqual(check(SERVER_CONFIGS), 4)
        with self.assertRaises(ValueError):
            check([*SERVER_CONFIGS, "youer.mixins.json"])
        with self.assertRaises(ValueError):
            check(SERVER_CONFIGS, omit=1)
        with self.assertRaises(ValueError):
            check(SERVER_CONFIGS, misplaced="youer-moonrise.mixins.json")

    def test_worker_comparison(self):
        opts = ("-Dbench.support=true",)
        self.assertEqual(paired_settings(None, False, opts), (opts, 2))
        self.assertEqual(paired_settings(3, True, opts), (opts + ("-DMoonrise.WorkerThreadCount=2", "-Dbench.workerCpu=true"), 2))
        self.assertEqual(paired_settings(3, False, opts), (opts + ("-DMoonrise.WorkerThreadCount=3", "-Dbench.workerCpu=true"), 3))
        verify_pair("a", "a", 3)
        verify_pair("a", "b", None)
        with self.assertRaises(AssertionError):
            verify_pair("a", "b", 3)
        with self.assertRaises(AssertionError):
            verify_pair("a", "a", None)

    def test_measured_pool(self):
        rows = [{"kind": "workers", "count": 3}, {"kind": "batch"}, {"kind": "workers", "count": 3}]
        check_worker_samples(rows, 3, 2, "test")
        with self.assertRaises(AssertionError):
            check_worker_samples(rows, 2, 2, "test")
        with self.assertRaises(AssertionError):
            check_worker_samples(rows[:-1], 3, 2, "test")

    @patch("stream_chunks.job_summary")
    def test_shared_cpu_includes_drain_and_drops_incomplete_rotations(self, summary):
        results = dict(failure_evidence=[], balanced=[], trials=[])
        for name in ("youer", "paper", "purpur"):
            for i in range(6):
                if i == 2 and name == "paper":
                    continue
                rows = dict(elapsed_ms=90, tail_ms=10, targets=20, cpu_ms=54, tail_cpu_ms=6,
                            main_ms=18, tail_main_ms=2)
                results["trials"].append(dict(pair=i, unload=True, flavor=name, session=rows))
        with redirect_stdout(StringIO()):
            balanced_trials(results, ["youer", "paper", "purpur"], True, 6)
        shared, = results["shared"]
        self.assertEqual(shared["indices"], [0, 1, 4, 5])
        self.assertEqual(shared["medians"]["youer"], dict(targets_s=200, cpu_ms=3, main_ms=1))
        summary.assert_called_once()

    def test_confirmed_unload(self):
        template = "CHUNK_BENCH rejected phase=read reason=not loaded worldLoaded={} order(request,load,unload,callback)={}"
        cases = (("false", "31,32,34,35", True), ("true", "31,32,34,35", False),
                 ("false", "31,0,34,35", False), ("false", "31,34,32,35", False),
                 ("false", "31,32,35,34", False))
        for loaded, order, expected in cases:
            row, = callback_evidence(template.format(loaded, order))
            self.assertEqual(row["unloaded_before_callback"], expected)
        self.assertFalse(callback_evidence("CHUNK_BENCH FAIL phase=stream timeout")[0]["unloaded_before_callback"])

    @patch("stream_chunks.job_summary")
    def test_both_orders_required(self, summary):
        results = dict(failure_evidence=[], balanced=[], trials=[])
        for name, ids in (("youer", range(6)), ("paper", (0, 1, 2, 4, 5)), ("purpur", (0, 1, 3, 5))):
            for i in ids:
                elapsed = 90 if name == "youer" else 900 if i == 2 else 115
                results["trials"].append(dict(pair=i, unload=False, flavor=name,
                                              session=dict(elapsed_ms=elapsed, tail_ms=10)))
        with redirect_stdout(StringIO()):
            balanced_trials(results, ["youer", "paper", "purpur"], False, 6)
        _, paper, purpur = results["balanced"]
        self.assertEqual(paper["completed"], 5)
        self.assertEqual(paper["balanced"], [0, 1, 4, 5])
        self.assertEqual(paper["gain_pct"], 25)
        self.assertIsNone(purpur["gain_pct"])
        self.assertEqual(results["shared"], [{"unload": False, "indices": [0, 1], "medians": {}}])
        self.assertEqual(len(results["trials"]), 15)
        summary.assert_called_once()


if __name__ == "__main__":
    main()
