"""Candidate-only CI replay: ephemeral compilation units and bounded, isolated JVM shards."""
import collections
from concurrent.futures import ThreadPoolExecutor, as_completed
import hashlib
import json
import os
from pathlib import Path
import random
import shutil
import signal
import subprocess
import threading
import time

import history_corpus as corpus

SHARD_MAIN = "io.temporal.testing.internal.history.ReplayShardMain"
PROCESS_GLOBAL_FACTORIES = {
    # The committed factory calls GlobalTracer.registerIfAbsent on a parent-loaded library.
    "io.temporal.opentracing.GlobalTracerTest$HistoryReplayFactory": "Registers process-global OpenTracing tracer",
}
ENVIRONMENT = {"USE_EXTERNAL_SERVICE", "USE_DOCKER_SERVICE", "USE_VIRTUAL_THREADS"}


def positive(value):
    number = int(value)
    if number <= 0:
        raise ValueError("Expected a positive integer")
    return number


def add_arguments(parser):
    parser.add_argument("directory", type=Path)
    parser.add_argument("--repository", type=Path, default=corpus.ROOT)
    parser.add_argument("--compile-classpath", type=Path, required=True)
    parser.add_argument("--classpath", type=Path, required=True)
    parser.add_argument("--kotlin-compiler-classpath", type=Path, required=True)
    parser.add_argument("--candidate-revision", required=True)
    parser.add_argument("--require-sdk-version", required=True)
    parser.add_argument("--java", default="java")
    parser.add_argument("--javac", default="javac")
    parser.add_argument("--target", default="127.0.0.1:7333")
    parser.add_argument("--work", type=Path, required=True)
    parser.add_argument("--shards", type=positive, default=4)
    parser.add_argument("--group-timeout", type=positive, default=60)
    parser.add_argument("--shard-timeout", type=positive, default=600)
    parser.add_argument("--seed", type=int, default=0)


def compile_histories(args, selected, work, producing):
    # Package-private calls from committed ReplaySessions require its support classes
    # in the same loader. This is test plumbing, never a producing SDK implementation.
    support_name = "io/temporal/testing/internal/history/HistoryCollector.class"
    support_inputs = [Path(value) for value in producing.split(os.pathsep)
                      if Path(value).is_dir() and (Path(value) / support_name).is_file()]
    if len(support_inputs) != 1:
        raise ValueError("Expected the canonical historical support compilation directory")
    support = work / "historical-support"
    shutil.copytree(support_inputs[0], support)
    for path in support.rglob("*.class"):
        if not path.relative_to(support).as_posix().startswith("io/temporal/testing/internal/history/"):
            raise ValueError("Unexpected class in historical support output: " + str(path))
    launcher = work / "launcher"
    launcher.mkdir()
    harness, hashes = corpus.snapshot_harness(work)
    original = corpus.LAUNCHER.with_name("ReplayShardMain.java")
    frozen = work / "harness" / original.name
    frozen.write_bytes(original.read_bytes())
    hashes[original.name] = hashlib.sha256(frozen.read_bytes()).hexdigest()
    harness.append(frozen)
    command = [args.javac, "--release", "8", "-cp", producing, "-d", str(launcher), *map(str, harness)]
    (work / "launcher-command.json").write_text(json.dumps(command, indent=2) + "\n")
    started = time.monotonic()
    with (work / "launcher.log").open("w") as log:
        subprocess.run(command, stdout=log, stderr=subprocess.STDOUT, check=True)
    launcher_seconds = time.monotonic() - started
    units, applications = [], {}
    versions = {manifest["sdk_version"] for _, manifest in selected}
    if len(versions) != 1:
        raise ValueError("This compiler input graph must identify one producing SDK release")
    identity = subprocess.check_output(
        [args.java, "-cp", str(launcher) + os.pathsep + producing, corpus.MAIN_CLASS, "--identity"],
        text=True, stderr=subprocess.STDOUT)
    (work / "compile-sdk-identity.log").write_text(identity)
    if "Replay SDK: " + next(iter(versions)) not in identity.splitlines():
        raise ValueError("Historical compilation graph does not load the producing SDK")
    for revision in sorted({manifest["source_revision"] for _, manifest in selected}):
        unit = work / ("source-" + revision)
        unit.mkdir()
        sourcepath = corpus.extract(args.repository, revision, unit / "sources")
        manifests = [manifest for _, manifest in selected if manifest["source_revision"] == revision]
        java_sources = set()
        kotlin_sources = collections.defaultdict(set)
        for manifest in manifests:
            language = manifest.get("replay_language", "java")
            if language not in {"java", "kotlin"}:
                raise ValueError("Unsupported recorded source language")
            source = corpus.factory_source(sourcepath, manifest["replay_factory"], language)
            if language == "java":
                java_sources.add(source)
            else:
                key = (manifest["kotlin_compiler_version"], tuple(manifest["kotlin_compiler_arguments"]))
                kotlin_sources[key].add(source)
                root = next(root for root in sourcepath if root.name == "kotlin" and source.is_relative_to(root))
                java_sources.update((root.parent / "java").rglob("*.java"))
                java_sources.add(sourcepath[1] / "io/temporal/testing/internal/history/ReplaySessions.java")
        output = unit / "java-classes"
        output.mkdir()
        command = [args.javac, "--release", "8", "-Xprefer:source",
                   "-cp", str(launcher) + os.pathsep + producing,
                   "-sourcepath", os.pathsep.join(map(str, sourcepath)), "-d", str(output),
                   *map(str, sorted(java_sources))]
        (unit / "java-command.json").write_text(json.dumps(command, indent=2) + "\n")
        started = time.monotonic()
        with (unit / "java.log").open("w") as log:
            subprocess.run(command, stdout=log, stderr=subprocess.STDOUT, check=True)
        units.append({"source_revision": revision, "language": "java", "output": str(output),
                      "seconds": time.monotonic() - started, "explicit_sources": len(java_sources)})
        applications[(revision, "java", None)] = [output, support]
        for number, ((version, arguments), sources) in enumerate(sorted(kotlin_sources.items())):
            prefix, compiler = corpus.kotlin_compiler(args, version)
            kotlin_output = unit / ("kotlin-classes-" + str(number))
            kotlin_output.mkdir()
            command = [*prefix, "-no-stdlib", "-no-reflect", "-jvm-target", "1.8", *arguments,
                       "-classpath", os.pathsep.join([str(output), str(launcher), producing]),
                       "-d", str(kotlin_output), *map(str, sorted(sources))]
            (unit / ("kotlin-command-" + str(number) + ".json")).write_text(json.dumps(command, indent=2) + "\n")
            started = time.monotonic()
            with (unit / ("kotlin-" + str(number) + ".log")).open("w") as log:
                subprocess.run(command, stdout=log, stderr=subprocess.STDOUT, check=True)
            units.append({"source_revision": revision, "language": "kotlin", "output": str(kotlin_output),
                          "seconds": time.monotonic() - started, "explicit_sources": len(sources),
                          "compiler": compiler, "arguments": list(arguments)})
            applications[(revision, "kotlin", (version, arguments))] = [output, kotlin_output, support]
    for unit in units:
        output = Path(unit["output"])
        for name in corpus.SDK_CLASSES:
            if (output / name).exists():
                raise ValueError("Historical compilation shadows SDK implementation: " + name)
        unit["bytecode"] = corpus.directory_digest(output)
        unit["historical_application_bytecode"] = corpus.historical_application_digest(output)
    result = {"units": units, "launcher_seconds": launcher_seconds,
              "historical_compile_seconds": sum(unit["seconds"] for unit in units), "harness_sha256": hashes,
              "compile_classpath": corpus.classpath_manifest(producing),
              "historical_support": {"input": str(support_inputs[0]), "output": str(support),
                                     "bytecode": corpus.directory_digest(support)}}
    (work / "compilation.json").write_text(json.dumps(result, indent=2) + "\n")
    return launcher, applications, result


def plan_shards(selected, applications, shard_count, seed, timeout):
    groups = collections.defaultdict(list)
    for path, manifest in selected:
        environment = manifest.get("replay_environment", {})
        if set(environment) != ENVIRONMENT or any(value not in {"true", "false"} for value in environment.values()):
            raise ValueError("Missing/invalid reproducible replay environment: " + str(path))
        language = manifest.get("replay_language", "java")
        compiler = ((manifest["kotlin_compiler_version"], tuple(manifest["kotlin_compiler_arguments"]))
                    if language == "kotlin" else None)
        application = tuple(map(str, applications[(manifest["source_revision"], language, compiler)]))
        key = (manifest["source_revision"], manifest["replay_factory"], tuple(sorted(environment.items())),
               manifest.get("nexus_endpoint"), application)
        groups[key].append(str(path))
    profiles = collections.defaultdict(list)
    isolated = []
    for (_, factory, environment, endpoint, application), paths in sorted(groups.items(), key=lambda row: str(row[0])):
        group = {"factory": factory, "cases": paths, "applicationPaths": list(application),
                 "environment": dict(environment), "nexus_endpoint": endpoint}
        if factory in PROCESS_GLOBAL_FACTORIES:
            isolated.append({"groups": [group], "environment": dict(environment),
                             "process_isolation_reason": PROCESS_GLOBAL_FACTORIES[factory]})
        else:
            profiles[environment].append(group)
    plans = []
    randomizer = random.Random(seed)
    for profile, groups in sorted(profiles.items()):
        randomizer.shuffle(groups)
        buckets = [[] for _ in range(min(shard_count, len(groups)))]
        for index, group in enumerate(groups):
            buckets[index % len(buckets)].append(group)
        plans.extend({"groups": bucket, "environment": dict(profile)} for bucket in buckets)
    plans.extend(isolated)
    for plan in plans:
        plan["groupTimeoutSeconds"] = timeout
    return plans


def shard_results(paths, log, error):
    observed = {}
    active = set()
    group_error = None
    for line in log.read_text().splitlines():
        if line.startswith("GROUP_START "):
            active = set(json.loads(line.removeprefix("GROUP_START ")))
        elif line.startswith("GROUP_END "):
            active = set()
        elif line.startswith("GROUP_FAILURE "):
            _, offset = json.JSONDecoder().raw_decode(line.removeprefix("GROUP_FAILURE "))
            group_error = line.removeprefix("GROUP_FAILURE ")[offset:].lstrip(": ")
        if not line.startswith("RESULT "):
            continue
        row = json.loads(line.removeprefix("RESULT "))
        case = row["case"]
        if case not in paths or case in observed:
            raise ValueError("Unexpected or duplicate shard result: " + case)
        observed[case] = {**row, "error": row.get("error"), "log": str(log)}
    return [observed.get(case, {
        "case": case, "status": "group_failure" if case in active else "not_reported",
        "error": (group_error or error or "Shard did not report case") if case in active
                 else (error or "Shard did not report case"),
        "log": str(log),
    }) for case in paths]


class Processes:
    """Only terminate process groups created by this CI invocation."""
    def __init__(self):
        self.lock = threading.Lock()
        self.active = set()
        self.stopped = False

    def launch(self, command, **kwargs):
        with self.lock:
            if self.stopped:
                raise RuntimeError("Replay canceled")
            process = subprocess.Popen(command, start_new_session=True, **kwargs)
            self.active.add(process)
            return process

    def finish(self, process):
        with self.lock:
            self.active.discard(process)

    @staticmethod
    def terminate(process):
        if process.poll() is None:
            try:
                os.killpg(process.pid, signal.SIGTERM)
                process.wait(timeout=3)
            except subprocess.TimeoutExpired:
                os.killpg(process.pid, signal.SIGKILL)
                process.wait()
            except ProcessLookupError:
                pass

    def stop(self):
        with self.lock:
            self.stopped = True
            active = list(self.active)
        for process in active:
            self.terminate(process)


def replay(args):
    import history_ci
    started = time.monotonic()
    selected = history_ci.validate(args.directory)
    history_ci.source_pins(args.directory, selected)
    if len(args.candidate_revision) != 40 or any(c not in "0123456789abcdef" for c in args.candidate_revision):
        raise ValueError("Candidate revision must be a full immutable source commit")
    args.work = args.work.resolve()
    args.work.mkdir()
    producing = args.compile_classpath.read_text().strip()
    runtime = args.classpath.read_text().strip()
    provenance = corpus.classpath_manifest(runtime)
    launcher, applications, compilation = compile_histories(args, selected, args.work, producing)
    plans = plan_shards(selected, applications, args.shards, args.seed, args.group_timeout)
    processes = Processes()
    original_handlers = {}

    def interrupted(signum, frame):
        processes.stop()
        raise SystemExit(128 + signum)

    for sig in [signal.SIGTERM, signal.SIGINT]:
        original_handlers[sig] = signal.getsignal(sig)
        signal.signal(sig, interrupted)
    origins = provenance["sdk_origins"]

    def run_shard(index, plan):
        work = args.work / ("shard-%03d" % index)
        work.mkdir()
        temporary = work / "tmp"
        temporary.mkdir()
        plan_file = work / "plan.json"
        plan_file.write_text(json.dumps(plan, indent=2) + "\n")
        command = [
            args.java,
            "-Dtemporal.history.expectedSdkCodeSource=" + origins["io/temporal/client/WorkflowClient.class"],
            "-Dtemporal.history.expectedServiceCodeSource=" + origins["io/temporal/serviceclient/Version.class"],
            "-Dtemporal.history.expectedSdkVersion=" + args.require_sdk_version,
            "-cp", str(launcher) + os.pathsep + runtime, SHARD_MAIN, str(plan_file),
        ]
        (work / "command.json").write_text(json.dumps(command, indent=2) + "\n")
        # Historical support may still recognize the retired quarantine opt-in.
        environment = {**os.environ, **plan["environment"], "TEMPORAL_SERVICE_ADDRESS": args.target,
                       "TEMPORAL_TEST_HISTORY_DIR": "", "TEMPORAL_TEST_HISTORY_QUARANTINE_DIR": "",
                       "JAVA_TOOL_OPTIONS": "-Xmx512m -Djava.io.tmpdir=" + str(temporary)}
        error = None
        start = time.monotonic()
        with (work / "replay.log").open("w") as log:
            process = None
            try:
                process = processes.launch(command, env=environment, stdout=log, stderr=subprocess.STDOUT)
                result = process.wait(timeout=args.shard_timeout)
                if result != 0:
                    error = "Shard exited " + str(result)
            except subprocess.TimeoutExpired:
                processes.terminate(process)
                error = "Shard exceeded " + str(args.shard_timeout) + " seconds"
            except Exception as failure:
                error = "Cannot launch/complete shard: " + str(failure)
            finally:
                if process is not None:
                    processes.finish(process)
        paths = [path for group in plan["groups"] for path in group["cases"]]
        try:
            outcomes = shard_results(paths, work / "replay.log", error)
        except Exception as failure:
            error = str(failure)
            outcomes = [{"case": path, "status": "protocol_failure", "error": error, "log": str(work / "replay.log")}
                        for path in paths]
        failures = [row for row in outcomes if row["status"] != "pass"]
        record = {"shard": index, "groups": len(plan["groups"]), "cases": paths,
                  "seconds": time.monotonic() - start, "error": error, "log": str(work / "replay.log"),
                  "process_isolation_reason": plan.get("process_isolation_reason")}
        return outcomes, record, bool(error or failures)

    results, shards, failures = [], [], []
    replay_start = time.monotonic()
    expected = {str(path) for path, _ in selected}

    def save_report(interruption=None):
        observed = {row["case"]: row for row in results}
        if len(observed) != len(results) or not set(observed) <= expected:
            raise ValueError("Duplicate or unexpected global case accounting")
        rows = [observed.get(case, {"case": case, "status": "not_reported",
                                   "error": interruption or "Shard pending", "log": None})
                for case in sorted(expected)]
        report = {
            "case_results": rows, "failed_groups": failures,
            "histories": len(selected), "candidate_revision": args.candidate_revision,
            "runtime_sdk_version_required": args.require_sdk_version, "runtime_classpath": provenance,
            "compilation": compilation, "shards": sorted(shards, key=lambda row: row["shard"]),
            "max_parallel_jvms": args.shards, "jvm_shards": len(plans),
            "environment_profiles": len({tuple(sorted(m["replay_environment"].items())) for _, m in selected}),
            "seed": args.seed, "replay_wall_seconds": time.monotonic() - replay_start,
            "entrypoint_seconds": time.monotonic() - started, "producer_replay_performed": False,
        }
        (args.work / "report.json").write_text(json.dumps(report, indent=2) + "\n")
        return report

    save_report()
    try:
        with ThreadPoolExecutor(max_workers=args.shards) as pool:
            tasks = {pool.submit(run_shard, index, plan): index for index, plan in enumerate(plans)}
            for future in as_completed(tasks):
                outcomes, record, failed = future.result()
                results.extend(outcomes)
                shards.append(record)
                if failed:
                    failures.append(record)
                save_report()
                print("Shard %d: %d/%d pass in %.2fs" % (
                    record["shard"], sum(row["status"] == "pass" for row in outcomes),
                    len(outcomes), record["seconds"]), flush=True)
    except BaseException as failure:
        save_report("CI replay interrupted: " + str(failure))
        raise
    finally:
        processes.stop()
        for sig, handler in original_handlers.items():
            signal.signal(sig, handler)
    for unit in compilation["units"]:
        if corpus.directory_digest(Path(unit["output"])) != unit["bytecode"]:
            raise ValueError("Shared compilation output changed during replay")
    if corpus.directory_digest(Path(compilation["historical_support"]["output"])) != compilation["historical_support"]["bytecode"]:
        raise ValueError("Historical support output changed during replay")
    report = save_report()
    report_path = args.work / "report.json"
    passed = history_ci.strict_report(args.directory, report_path)
    print("Strict candidate-only CI replay passed:", passed, flush=True)
    return report
