#!/usr/bin/env python3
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

"""Compare equivalent JMH campaigns; never create or update a baseline implicitly."""

import argparse
import json
import math
import sys


ENVIRONMENT = ("jmhVersion", "jdkVersion", "vmName", "vmVersion", "jvmArgs", "threads",
               "forks", "warmupIterations", "warmupTime", "measurementIterations", "measurementTime")


def index(results):
    indexed = {}
    for row in results:
        key = (row["benchmark"], tuple(sorted(row.get("params", {}).items())))
        if key in indexed:
            raise ValueError(f"Duplicate benchmark/parameters: {key}")
        indexed[key] = row
    if not indexed:
        raise ValueError("A campaign contains no benchmark results")
    return indexed


def metric(row, name):
    result = row["primaryMetric"] if name == "time" else row["secondaryMetrics"]["gc.alloc.rate.norm"]
    score = float(result["score"])
    low, high = map(float, result["scoreConfidence"])
    if not all(math.isfinite(value) for value in (score, low, high)) or not low <= score <= high:
        raise ValueError(f"Missing or invalid confidence interval for {row['benchmark']} {name}")
    if score < 0 or (name == "time" and score == 0):
        raise ValueError(f"Invalid score for {row['benchmark']} {name}")
    return result["scoreUnit"], score, low, high


def compare(baseline, candidate, max_slowdown=10.0, max_allocation=8.0):
    if not math.isfinite(max_slowdown) or max_slowdown < 0:
        raise ValueError("max-slowdown must be finite and nonnegative")
    if not math.isfinite(max_allocation) or max_allocation < 0:
        raise ValueError("max-allocation must be finite and nonnegative")
    baseline, candidate = index(baseline), index(candidate)
    if baseline.keys() != candidate.keys():
        raise ValueError("Campaign benchmark/parameter coverage differs; compare identical selections")
    messages, regressions, inconclusive = [], [], []
    for key, old in sorted(baseline.items()):
        new = candidate[key]
        label = key[0].split(".")[-1] + " " + str(dict(key[1]))
        for field in ENVIRONMENT:
            if field not in old or field not in new or old[field] != new[field]:
                raise ValueError(f"{label}: incompatible or missing {field}")
        if old["mode"] != new["mode"] or old["mode"] not in ("avgt", "thrpt"):
            raise ValueError(f"{label}: incompatible or unsupported benchmark mode")
        for name in ("time", "allocation"):
            unit, before, old_low, old_high = metric(old, name)
            new_unit, after, new_low, new_high = metric(new, name)
            if unit != new_unit or (name == "allocation" and unit != "B/op"):
                raise ValueError(f"{label}: incompatible {name} units")
            if name == "allocation":
                delta = after - before
                exceeds = delta > max_allocation
                separated = new_low > old_high + max_allocation
                detail = f"{delta:+.2f} B/op"
            else:
                higher_is_better = old["mode"] == "thrpt"
                delta = (before / after - 1 if higher_is_better else after / before - 1) * 100
                exceeds = delta > max_slowdown + 1e-9
                factor = 1 + max_slowdown / 100
                separated = old_low > new_high * factor if higher_is_better else new_low > old_high * factor
                detail = f"{delta:+.2f}% cost"
            messages.append(f"{label}: {name} {before:.3f} -> {after:.3f} {unit}; {detail}; "
                            f"CI [{old_low:.3f}, {old_high:.3f}] -> [{new_low:.3f}, {new_high:.3f}]")
            if exceeds:
                (regressions if separated else inconclusive).append(f"{label}: {name}")
    return messages, regressions, inconclusive


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("baseline")
    parser.add_argument("candidate")
    parser.add_argument("--max-slowdown", type=float, default=10.0, help="Allowed cost increase in percent")
    parser.add_argument("--max-allocation", type=float, default=8.0, help="Allowed additional bytes per operation")
    args = parser.parse_args()
    try:
        with open(args.baseline, encoding="utf-8") as source:
            baseline = json.load(source)
        with open(args.candidate, encoding="utf-8") as source:
            candidate = json.load(source)
        messages, regressions, inconclusive = compare(baseline, candidate, args.max_slowdown, args.max_allocation)
        print("\n".join(messages))
        if regressions:
            print("REGRESSION: " + "; ".join(regressions), file=sys.stderr)
            return 1
        if inconclusive:
            print("INCONCLUSIVE: budget exceeded but confidence intervals do not establish a regression; "
                  "repeat with longer measurements: " + "; ".join(inconclusive), file=sys.stderr)
            return 2
        print("PASS: measured costs are within the configured budgets")
        return 0
    except (ValueError, KeyError, TypeError, OSError) as error:
        print(f"INVALID COMPARISON: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
