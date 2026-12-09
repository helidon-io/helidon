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

"""Run identical JMH bytecode/dependencies with two server JARs, then enforce performance budgets."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import shutil
import subprocess
import sys


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--baseline-jar", required=True, type=Path)
    parser.add_argument("--candidate-jar", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--include", default=".*HttpObservationJmhBenchmark.*", help="JMH benchmark selection regex")
    parser.add_argument("--forks", type=int, default=3)
    parser.add_argument("--threads", type=int, default=1)
    parser.add_argument("--warmups", type=int, default=5)
    parser.add_argument("--measurements", type=int, default=8)
    parser.add_argument("--seconds", type=int, default=1)
    parser.add_argument("--max-slowdown", type=float, default=10)
    parser.add_argument("--max-allocation", type=float, default=8)
    args = parser.parse_args()
    for field in ("forks", "threads", "warmups", "measurements", "seconds"):
        if getattr(args, field) < 1:
            parser.error(f"--{field} must be positive")
    module = Path(__file__).resolve().parents[1]
    classpath_file = module / "target/http-observation-classpath.txt"
    entries = classpath_file.read_text().strip().split(os.pathsep)
    server_entries = [entry for entry in entries if Path(entry).parent.parent.name == "helidon-webserver"]
    if len(server_entries) != 1:
        parser.error("Expected exactly one helidon-webserver JAR in the prepared benchmark classpath")
    java = str(Path(os.environ["JAVA_HOME"]) / "bin/java") if "JAVA_HOME" in os.environ else shutil.which("java")
    args.output.mkdir(parents=True, exist_ok=False)
    manifest = {"host": platform.node(), "platform": platform.platform(), "machine": platform.machine(),
                "java": subprocess.check_output([java, "-version"], stderr=subprocess.STDOUT, text=True),
                "benchmarks": {}, "dependencies": {}, "campaigns": {}}
    for entry in entries:
        if entry not in server_entries:
            manifest["dependencies"][entry] = hashlib.sha256(Path(entry).read_bytes()).hexdigest()
    for directory in (module / "target/classes", module / "target/test-classes"):
        for path in sorted(directory.rglob("*HttpObservation*.class")):
            manifest["benchmarks"][str(path.relative_to(module))] = hashlib.sha256(path.read_bytes()).hexdigest()
    manifest_file = args.output / "manifest.json"
    for name, jar in (("baseline", args.baseline_jar), ("candidate", args.candidate_jar)):
        jar = jar.resolve(strict=True)
        classpath = [str(module / "target/test-classes"), str(module / "target/classes")]
        classpath += [str(jar) if entry in server_entries else entry for entry in entries]
        command = [java, "-cp", os.pathsep.join(classpath), "org.openjdk.jmh.Main",
                   args.include, "-f", str(args.forks), "-t", str(args.threads),
                   "-wi", str(args.warmups), "-i", str(args.measurements), "-w", f"{args.seconds}s",
                   "-r", f"{args.seconds}s", "-jvmArgs", "-Xms512m -Xmx512m", "-prof", "gc", "-foe", "true",
                   "-rf", "json", "-rff", str((args.output / f"{name}.json").resolve())]
        manifest["campaigns"][name] = {"jar": str(jar), "sha256": hashlib.sha256(jar.read_bytes()).hexdigest(),
                                       "command": command}
        manifest_file.write_text(json.dumps(manifest, indent=2) + "\n")
        print(f"Running {name}; log: {args.output / (name + '.log')}", flush=True)
        with (args.output / f"{name}.log").open("w") as log:
            subprocess.run(command, stdout=log, stderr=subprocess.STDOUT, check=True)
        for entry, digest in manifest["dependencies"].items():
            if hashlib.sha256(Path(entry).read_bytes()).hexdigest() != digest:
                raise ValueError("A shared dependency changed during measurement: " + entry)
        for entry, digest in manifest["benchmarks"].items():
            if hashlib.sha256((module / entry).read_bytes()).hexdigest() != digest:
                raise ValueError("Benchmark bytecode changed during measurement: " + entry)
        if hashlib.sha256(jar.read_bytes()).hexdigest() != manifest["campaigns"][name]["sha256"]:
            raise ValueError("The measured webserver JAR changed during measurement")
    comparison = subprocess.run([sys.executable, str(module / "scripts/compare_http_observation.py"),
                                 str(args.output / "baseline.json"), str(args.output / "candidate.json"),
                                 "--max-slowdown", str(args.max_slowdown),
                                 "--max-allocation", str(args.max_allocation)],
                                stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    (args.output / "comparison.txt").write_text(comparison.stdout)
    print(comparison.stdout)
    return comparison.returncode


if __name__ == "__main__":
    sys.exit(main())
