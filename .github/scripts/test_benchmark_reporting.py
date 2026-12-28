"""Exercise failure classification and forward/reverse pairing without starting a server."""
from contextlib import redirect_stdout
from io import StringIO
from unittest import TestCase, main
from unittest.mock import patch

from benchmark_chunks import callback_evidence
from stream_chunks import balanced_trials


class ReportTest(TestCase):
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
        self.assertEqual(len(results["trials"]), 15)
        summary.assert_called_once()


if __name__ == "__main__":
    main()
