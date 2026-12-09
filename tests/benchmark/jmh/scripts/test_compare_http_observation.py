#
# Copyright (c) 2026 Oracle and/or its affiliates.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#

import copy
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

from compare_http_observation import ENVIRONMENT, compare


def result(score=100, allocation=100, spread=1, mode="avgt", count="1"):
    row = {field: "same" for field in ENVIRONMENT}
    row.update(benchmark="io.helidon.HttpObservation.filterDispatch", params={"filterCount": count}, mode=mode,
               primaryMetric={"score": score, "scoreConfidence": [score - spread, score + spread],
                              "scoreUnit": "ns/op" if mode == "avgt" else "ops/s"},
               secondaryMetrics={"gc.alloc.rate.norm": {"score": allocation,
                                                        "scoreConfidence": [allocation - 1, allocation + 1],
                                                        "scoreUnit": "B/op"}})
    return row


class ComparisonTest(unittest.TestCase):
    def test_cli_exit_status(self):
        with tempfile.TemporaryDirectory() as directory:
            baseline = Path(directory) / "baseline.json"
            candidate = Path(directory) / "candidate.json"
            baseline.write_text(json.dumps([result()]))
            for score, spread, expected in ((100, 1, 0), (120, 1, 1), (120, 30, 2)):
                candidate.write_text(json.dumps([result(score=score, spread=spread)]))
                completed = subprocess.run([sys.executable, str(Path(__file__).with_name("compare_http_observation.py")),
                                            str(baseline), str(candidate)],
                                           capture_output=True, text=True, check=False)
                with self.subTest(score=score, spread=spread):
                    self.assertEqual(completed.returncode, expected, completed.stdout + completed.stderr)

    def test_latency_regression_fails(self):
        _, regressions, uncertain = compare([result()], [result(score=120)])
        self.assertEqual(len(regressions), 1)
        self.assertEqual(uncertain, [])

    def test_exact_budgets_pass(self):
        _, regressions, uncertain = compare([result()], [result(score=110, allocation=108)])
        self.assertEqual((regressions, uncertain), ([], []))

    def test_throughput_regression_fails(self):
        _, regressions, _ = compare([result(mode="thrpt")], [result(score=80, mode="thrpt")])
        self.assertEqual(len(regressions), 1)

    def test_improvements_pass(self):
        for mode, score in (("avgt", 80), ("thrpt", 120)):
            with self.subTest(mode=mode):
                _, regressions, uncertain = compare([result(mode=mode)], [result(score=score, mode=mode)])
                self.assertEqual((regressions, uncertain), ([], []))

    def test_allocation_regression_fails(self):
        _, regressions, _ = compare([result()], [result(allocation=116)])
        self.assertEqual(len(regressions), 1)

    def test_overlapping_regression_is_inconclusive(self):
        _, regressions, uncertain = compare([result(spread=30)], [result(score=120, spread=30)])
        self.assertEqual(regressions, [])
        self.assertEqual(len(uncertain), 1)

    def test_parameters_are_part_of_identity(self):
        _, regressions, _ = compare([result(count="1"), result(count="16")],
                                    [result(count="16", score=120), result(count="1")])
        self.assertEqual(len(regressions), 1)
        self.assertIn("16", regressions[0])

    def test_missing_duplicate_or_empty_results_fail(self):
        for old, new in (([], []), ([result()], []), ([result()], [result(), result()]),
                         ([result()], [result(count="16")])):
            with self.subTest(old=old, new=new), self.assertRaises(ValueError):
                compare(old, new)

    def test_environment_mismatches_fail(self):
        for field in ENVIRONMENT:
            row = result()
            row[field] = "different"
            with self.subTest(field=field), self.assertRaises(ValueError):
                compare([result()], [row])

    def test_invalid_confidence_intervals_fail(self):
        for confidence in ([float("nan"), float("nan")], [101, 99], [float("-inf"), float("inf")]):
            row = result()
            row["primaryMetric"]["scoreConfidence"] = confidence
            with self.subTest(confidence=confidence), self.assertRaises(ValueError):
                compare([result()], [row])

    def test_incompatible_units_or_modes_fail(self):
        for field in ("mode", "scoreUnit"):
            row = copy.deepcopy(result())
            if field == "mode":
                row["mode"] = "thrpt"
            else:
                row["primaryMetric"]["scoreUnit"] = "us/op"
            with self.subTest(field=field), self.assertRaises(ValueError):
                compare([result()], [row])


if __name__ == "__main__":
    unittest.main()
