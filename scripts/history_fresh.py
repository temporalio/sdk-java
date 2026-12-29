"""Validate fresh capture receipts and strictly replay checkout-built histories."""

import argparse
from collections import Counter, defaultdict
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import time
import xml.etree.ElementTree as ET
from zipfile import ZipFile


ROOT = Path(__file__).resolve().parents[1]
PROFILE = {
    "USE_EXTERNAL_SERVICE": "true",
    "USE_DOCKER_SERVICE": "false",
    "USE_VIRTUAL_THREADS": "false",
}
ISOLATE = {"io.temporal.opentracing.GlobalTracerTest$HistoryReplayFactory"}


def read(path):
    return json.loads(path.read_text())


def method_of(identity):
    return re.split(r"[\[(]", identity, maxsplit=1)[0]


def validate_capture(module, methods, revision, sdk_version):
    outcomes = Counter()
    junit_instances = set()
    for path in sorted((module / "junit").glob("TEST-*.xml")):
        for test in ET.parse(path).iter("testcase"):
            identity = f"{test.attrib['classname']}#{test.attrib['name']}"
            method = method_of(identity)
            if (method not in methods or identity in junit_instances
                or any(test.find(k) is not None for k in ("failure", "error", "skipped"))):
                raise ValueError(f"Unexpected or unsuccessful test outcome: {identity}")
            junit_instances.add(identity)
            outcomes[method] += 1
    if set(outcomes) != set(methods):
        raise ValueError(f"No passing test outcome for {sorted(set(methods) - set(outcomes))}")

    base = (module / "histories").resolve()
    cases = []
    case_counts = Counter()
    payloads = set()
    for manifest_path in sorted(base.rglob("manifest.json")):
        manifest = read(manifest_path)
        case = manifest_path.parent.resolve()
        if (manifest.get("schema_version") != 1 or manifest.get("sdk") != "java"
            or (manifest["source_revision"], manifest["sdk_version"], manifest["workflow_environment"],
                manifest["replay_environment"]) != (revision, sdk_version, "local", PROFILE)):
            raise ValueError(f"Unexpected fresh SDK or capture environment: {case}")
        for name, field in [("history.json", "history_sha256"), ("history.pb", "history_protobuf_sha256")]:
            path = case / name
            if path.is_symlink() or hashlib.sha256(path.read_bytes()).hexdigest() != manifest[field]:
                raise ValueError(f"Missing or damaged fresh history bytes: {path}")
            payloads.add(path)
        case_counts[manifest["test_id"]] += 1
        cases.append((case, manifest))
    if payloads != {p for name in ("history.json", "history.pb") for p in base.rglob(name)}:
        raise ValueError("Fresh history bytes exist outside a validated case")

    report_counts = Counter()
    accounted = set()
    omitted = nonproducers = 0
    for path in sorted((base / "reports").glob("*.json")):
        report = read(path)
        identity = report["test_id"]
        method = method_of(identity)
        if report["source_revision"] != revision or identity in accounted or method not in methods:
            raise ValueError(f"Unexpected or duplicate capture receipt for {identity}")
        starts, observed, no_task, exported = (report[key] for key in (
            "root_runs", "observed_executions", "omitted_without_completed_task", "histories"))
        if (any(type(n) is not int or n < 0 for n in (starts, observed, no_task, exported))
            or starts > observed or observed != no_task + exported or case_counts[identity] != exported):
            raise ValueError(f"Incomplete execution/history accounting for {identity}")
        if not observed and not methods[method].strip():
            raise ValueError(f"Enrolled test observed no executions without a declared reason: {identity}")
        if observed and methods[method].strip():
            raise ValueError(f"Declared non-producer observed executions: {identity}")
        omitted += no_task
        nonproducers += not observed
        accounted.add(identity)
        report_counts[method] += 1
    if outcomes != report_counts or not set(case_counts) <= accounted:
        raise ValueError(f"JUnit outcomes, capture receipts and fresh histories differ for {module.name}: "
                         f"missing={outcomes - report_counts}, extra={report_counts - outcomes}")
    # Jupiter displays a different identity than ExtensionContext.getUniqueId().
    if module.name != "temporal-testing" and junit_instances != accounted:
        raise ValueError("JUnit4 outcomes and exact capture instance identities differ")
    print(f"{module.name}: {len(methods)} enrolled methods, {sum(outcomes.values())} passing instances, "
          f"{len(cases)} histories, {omitted} runs without a completed task, "
          f"{nonproducers} declared non-producing instances", flush=True)
    return cases


def code_source(runtime, module, resource):
    matches = []
    for entry in map(Path, runtime.split(os.pathsep)):
        if entry.is_dir():
            found = (entry / resource).is_file()
        elif entry.is_file() and entry.suffix == ".jar":
            with ZipFile(entry) as archive:
                found = resource in archive.namelist()
        else:
            found = False
        if found:
            matches.append(entry.resolve())
    if not matches or any(not path.is_relative_to(ROOT / module / "build") for path in matches):
        raise ValueError(f"Replay must resolve {resource} only from this checkout build: {matches}")
    # Gradle can include both main classes and the JAR for a project dependency.
    # The JVM resolves the first matching entry in classpath order.
    return matches[0].as_uri()


def shard_plans(inputs, cases):
    groups = defaultdict(list)
    for case, manifest in cases:
        groups[(manifest["replay_factory"], manifest.get("nexus_endpoint"))].append(str(case))
    pooled = [[], []]
    isolated = []
    for index, ((factory, _), cases) in enumerate(sorted(groups.items(), key=lambda row: str(row[0]))):
        group = dict(factory=factory, cases=cases, environment=PROFILE,
                     applicationPaths=inputs["applicationPaths"])
        if factory in ISOLATE:
            isolated.append([group])
        else:
            pooled[index % len(pooled)].append(group)
    return [plan for plan in [*pooled, *isolated] if plan]


def run_shard(module, number, command, groups):
    plan = module / f"replay-{number}.json"
    plan.write_text(json.dumps({"groups": groups, "groupTimeoutSeconds": 60}))
    expected = {path for group in groups for path in group["cases"]}
    observed = {}
    log = module / f"replay-{number}.log"
    env = {**os.environ, **PROFILE, "TEMPORAL_SERVICE_ADDRESS": "localhost:7233",
           "TEMPORAL_TEST_HISTORY_DIR": "", "TEMPORAL_TEST_HISTORY_QUARANTINE_DIR": ""}
    started = time.monotonic()
    with log.open("w") as output:
        result = subprocess.run([*command, str(plan)], env=env, stdout=output,
                                stderr=subprocess.STDOUT, timeout=600)
    for line in log.read_text().splitlines():
        if line.startswith("RESULT "):
            record = json.loads(line.removeprefix("RESULT "))
            path = record["case"]
            if path not in expected or path in observed:
                raise ValueError(f"Unexpected or duplicate strict replay result: {path}")
            observed[path] = record["status"]
    passes = sum(status == "pass" for status in observed.values())
    if result.returncode or passes != len(expected):
        raise ValueError(f"{module.name} shard {number}: {passes}/{len(expected)} PASS "
                         f"({dict(Counter(observed.values()))}), exit {result.returncode}; see {log}")
    print(f"{module.name} shard {number}: {passes}/{len(expected)} PASS in "
          f"{time.monotonic() - started:.1f}s", flush=True)
    return passes


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("work", type=Path)
    parser.add_argument("modules", nargs="+")
    args = parser.parse_args()
    revision = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
    start = time.monotonic()
    jobs = []
    for name in args.modules:
        module = args.work / name
        inputs = read(module / "inputs.json")
        cases = validate_capture(module, inputs["methods"], revision, inputs["sdkVersion"])
        if not cases:
            continue
        runtime = inputs["runtime"]
        sdk = code_source(runtime, "temporal-sdk", "io/temporal/client/WorkflowClient.class")
        service = code_source(runtime, "temporal-serviceclient", "io/temporal/serviceclient/Version.class")
        command = [
            inputs["java"], "-Xmx512m",
            "-Dtemporal.history.expectedSdkCodeSource=" + sdk,
            "-Dtemporal.history.expectedServiceCodeSource=" + service,
            "-Dtemporal.history.expectedSdkVersion=" + inputs["sdkVersion"],
            "-cp", runtime, "io.temporal.testing.internal.history.ReplayShardMain",
        ]
        jobs.extend((module, number, command, groups)
                    for number, groups in enumerate(shard_plans(inputs, cases)))
    if not jobs:
        raise ValueError("Fresh capture produced no replayable histories")
    with ThreadPoolExecutor(max_workers=2) as pool:
        passed = sum(pool.map(lambda job: run_shard(*job), jobs))
    print(f"Strict fresh replay: {passed} histories PASS in {time.monotonic() - start:.1f}s", flush=True)


if __name__ == "__main__":
    main()
