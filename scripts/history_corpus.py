#!/usr/bin/env python3
"""Replay committed Java test sources with a candidate SDK, or plan conservative publication."""

import argparse
import collections
from functools import lru_cache
import hashlib
import io
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tarfile
import zipfile


ROOT = Path(__file__).resolve().parents[1]
TESTS = "temporal-sdk/src/test"
SUPPORT = "temporal-testing/src/main/java/io/temporal/testing/internal"
LAUNCHER = ROOT / SUPPORT / "history/ReplayMain.java"
SESSION_ABI = ROOT / SUPPORT / "history/ReplayFactory.java"
MAIN_CLASS = "io.temporal.testing.internal.history.ReplayMain"
SDK_CLASSES = (
    "io/temporal/client/WorkflowClient.class",
    "io/temporal/worker/Worker.class",
    "io/temporal/worker/WorkerFactory.class",
    "io/temporal/workflow/Workflow.class",
    "io/temporal/serviceclient/Version.class",
    "io/temporal/serviceclient/WorkflowServiceStubs.class",
)


def run(*args, **kwargs):
    return subprocess.run(args, check=True, **kwargs)


def git(repository, *args):
    return subprocess.check_output(["git", "-C", str(repository), *args])

def directory_digest(directory, excluded_classes=()):
    digest = hashlib.sha256()
    files = []
    for path in directory.rglob("*"):
        if not path.is_file():
            continue
        relative = path.relative_to(directory).as_posix()
        if any(relative == name + ".class"
               or (relative.startswith(name + "$") and relative.endswith(".class"))
               for name in excluded_classes):
            continue
        files.append(path)
    files.sort()
    for path in files:
        digest.update(str(path.relative_to(directory)).encode() + b"\0")
        digest.update(hashlib.sha256(path.read_bytes()).digest())
    return {"files": len(files), "sha256": digest.hexdigest()}


def historical_application_digest(directory):
    return directory_digest(directory, (
        "io/temporal/testing/internal/history/ReplayMain",
        "io/temporal/testing/internal/history/ReplayFactory",
    ))


def snapshot_harness(work):
    directory = work / "harness"
    directory.mkdir()
    paths = []
    hashes = {}
    for original in (LAUNCHER, SESSION_ABI):
        data = original.read_bytes()
        copy = directory / original.name
        copy.write_bytes(data)
        paths.append(copy)
        hashes[original.name] = hashlib.sha256(data).hexdigest()
    return paths, hashes


def merge_compiler_output(source, destination):
    for path in source.rglob("*"):
        if not path.is_file():
            continue
        target = destination / path.relative_to(source)
        if target.exists():
            if target.read_bytes() != path.read_bytes():
                raise ValueError("Kotlin output conflicts with compiled Java: " + str(target))
            continue
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(path, target)


@lru_cache(maxsize=None)
def classpath_manifest(classpath):
    entries = []
    origins = {}
    for entry in classpath.split(os.pathsep):
        path = Path(entry).resolve()
        if path.is_dir():
            entry_digest = directory_digest(path)
            contains = [name for name in SDK_CLASSES if (path / name).is_file()]
            uri = path.as_uri() + "/"
        elif path.is_file():
            entry_digest = {"sha256": hashlib.sha256(path.read_bytes()).hexdigest()}
            with zipfile.ZipFile(path) as archive:
                contains = [name for name in SDK_CLASSES if name in archive.namelist()]
            uri = path.as_uri()
        else:
            raise ValueError("Missing classpath entry: " + str(path))
        entries.append({"path": str(path), **entry_digest, "sdk_classes": contains})
        for name in contains:
            origins.setdefault(name, uri)
    if set(origins) != set(SDK_CLASSES):
        raise ValueError("Classpath lacks required SDK implementation classes")
    return {"entries": entries, "sdk_origins": origins}


def cases(directory):
    found = []
    for path in sorted(directory.rglob("manifest.json")):
        if any(part.startswith(".staging-") for part in path.parts):
            continue
        manifest = json.loads(path.read_text())
        if manifest.get("schema_version") != 1 or manifest.get("sdk") != "java":
            raise ValueError("Unsupported Java case: " + str(path))
        revision = manifest["source_revision"]
        if not re.fullmatch(r"[0-9a-f]{40}", revision):
            raise ValueError("Expected immutable source commit: " + str(path))
        if not re.fullmatch(r"[A-Za-z_$][A-Za-z0-9_$.]*", manifest["replay_factory"]):
            raise ValueError("Invalid factory class: " + str(path))
        history = (path.parent / "history.json").read_bytes()
        if hashlib.sha256(history).hexdigest() != manifest["history_sha256"]:
            raise ValueError("History checksum mismatch: " + str(path))
        protobuf = (path.parent / "history.pb").read_bytes()
        if hashlib.sha256(protobuf).hexdigest() != manifest["history_protobuf_sha256"]:
            raise ValueError("Protobuf history checksum mismatch: " + str(path))
        if manifest["workflow_environment"] != "local":
            raise ValueError("Only local-server cases are supported: " + str(path))
        if "nexus_endpoint" in manifest and (
                not isinstance(manifest["nexus_endpoint"], str) or not manifest["nexus_endpoint"].strip()):
            raise ValueError("Invalid recorded Nexus endpoint: " + str(path))
        found.append((path.parent.resolve(), manifest))
    if not found:
        raise ValueError("No cases in " + str(directory))
    return found


def extract(repository, revision, destination):
    """Extract only immutable test/support sources, never Git history or an SDK implementation."""
    tracked = git(repository, "ls-tree", "-r", "--name-only", revision).decode().splitlines()
    roots = sorted({match.group(1) for path in tracked
                    if (match := re.match(r"(.+/src/[^/]*test[^/]*)/", path, re.I))})
    archive = git(repository, "archive", "--format=tar", revision, *roots, SUPPORT)
    destination.mkdir(parents=True, exist_ok=True)
    with tarfile.open(fileobj=io.BytesIO(archive)) as source:
        for entry in source.getmembers():
            path = Path(entry.name)
            if path.is_absolute() or ".." in path.parts or entry.issym() or entry.islnk():
                raise ValueError("Unsafe source archive member: " + entry.name)
        source.extractall(destination, filter="data")
    support = destination / "support"
    package = support / "io/temporal/testing/internal"
    package.parent.mkdir(parents=True, exist_ok=True)
    shutil.copytree(destination / SUPPORT, package)
    # Preserve committed factory configuration helpers; only collection/launcher ABI is current.
    for name in ("ExportHistory.java", "HistoryCollector.java", "ReplayMain.java", "ReplayFactory.java"):
        (package / "history" / name).unlink(missing_ok=True)
    sourcepath = [destination / TESTS / "java", support]
    sourcepath += [destination / root / language for root in roots for language in ("java", "kotlin")
                   if (destination / root / language).is_dir()
                   and destination / root / language not in sourcepath]
    return sourcepath


def factory_source(sourcepath, factory, language):
    suffix = ".kt" if language == "kotlin" else ".java"
    relative = factory.split("$", 1)[0].replace(".", "/") + suffix
    matches = [root / relative for root in sourcepath if (root / relative).is_file()]
    if len(matches) != 1:
        raise ValueError("Expected one committed factory source: " + relative)
    return matches[0]


def kotlin_compiler(args, expected_version):
    path = getattr(args, "kotlin_compiler_classpath", None)
    if path is None:
        raise ValueError("Kotlin histories require --kotlin-compiler-classpath for the producing compiler")
    classpath = path.read_text().strip()
    dependencies = []
    for entry in classpath.split(os.pathsep):
        jar = Path(entry).resolve()
        if not jar.is_file() or jar.suffix != ".jar":
            raise ValueError("Kotlin compiler classpath must contain pinned JAR files: " + entry)
        dependencies.append({"path": str(jar), "sha256": hashlib.sha256(jar.read_bytes()).hexdigest()})
    command = [args.java, "-cp", classpath, "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler"]
    identity = subprocess.check_output(
        [*command, "-version"], stderr=subprocess.STDOUT, text=True)
    match = re.search(r"kotlinc-jvm (\S+)", identity)
    if not match or match.group(1) != expected_version:
        raise ValueError("Producing Kotlin compiler mismatch: " + identity)
    return command, {"version": expected_version, "identity": identity, "dependencies": dependencies}

def replay_results(paths, log, phase, group_error):
    """Keep successful cases even when another history makes the worker exit nonzero."""
    lines = log.read_text().splitlines() if log.exists() else []
    factory_error = next((line for line in lines if line.startswith("FAIL factory ")), None)
    results = []
    for path in paths:
        case = str(path)
        status = "not_reported"
        error = group_error
        for line in lines:
            if line == "PASS " + case:
                status, error = "pass", None
            elif line == "SKIP no completed workflow task: " + case:
                status, error = "skip_no_completed_task", None
            elif line.startswith("FAIL replay " + case + ": "):
                status, error = "fail", line.removeprefix("FAIL replay " + case + ": ")
        if status == "not_reported" and (phase != "replay" or factory_error):
            status, error = "load_failure", factory_error or group_error
        results.append({"case": case, "status": status, "error": error, "log": str(log)})
    return results


def replay(args):
    classpath = Path(args.classpath).read_text().strip()
    compile_classpath = (
        args.compile_classpath.read_text().strip() if args.compile_classpath else classpath)
    if not classpath:
        raise ValueError("Empty candidate SDK classpath")
    runtime_provenance = classpath_manifest(classpath)
    compile_provenance = classpath_manifest(compile_classpath)
    if args.work.exists():
        raise ValueError("Use a fresh replay work directory: " + str(args.work))
    args.work.mkdir(parents=True)
    harness_sources, harness_hashes = snapshot_harness(args.work)
    selected = cases(args.directory)
    manifests = {path: manifest for path, manifest in selected}
    groups = collections.defaultdict(list)
    for path, manifest in selected:
        environment = manifest.get("replay_environment", {})
        if set(environment) != {
            "USE_EXTERNAL_SERVICE", "USE_DOCKER_SERVICE", "USE_VIRTUAL_THREADS"
        }:
            raise ValueError("Missing reproducible replay environment: " + str(path))
        if any(value not in {"true", "false"} for value in environment.values()):
            raise ValueError("Invalid recorded replay environment: " + str(path))
        groups[(manifest["source_revision"], manifest["replay_factory"],
                tuple(sorted(environment.items())), manifest.get("nexus_endpoint"))].append(path)
    failures = []
    validated = []
    compiled = []
    case_results = []
    extracted_sources = {}
    # Distinct factory groups never share class loaders or mutable workflow statics.
    for index, ((revision, factory, environment, nexus_endpoint), paths) in enumerate(groups.items()):
        work = args.work / f"{index:04d}-{revision}"
        phase = "source"
        group_error = None
        try:
            work.mkdir()
            if revision not in extracted_sources:
                try:
                    extracted_sources[revision] = extract(
                        args.repository, revision, args.work / "sources" / revision)
                except Exception as error:
                    extracted_sources[revision] = error
            sourcepath = extracted_sources[revision]
            if isinstance(sourcepath, Exception):
                raise ValueError(
                    "Cannot extract recorded source " + revision + ": " + str(sourcepath)
                ) from sourcepath
            classes = work / "classes"
            classes.mkdir()
            languages = {manifests[path].get("replay_language", "java") for path in paths}
            if len(languages) != 1 or not languages <= {"java", "kotlin"}:
                raise ValueError("Unsupported/mixed factory source languages: " + str(languages))
            language = languages.pop()
            source = factory_source(sourcepath, factory, language)
            java_sources = list(harness_sources)
            compiler = None
            kotlin_command = None
            if language == "java":
                java_sources.insert(0, source)
            else:
                if not args.compile_classpath:
                    raise ValueError("Kotlin reproduction requires a separate producing compile classpath")
                versions = {manifests[path].get("kotlin_compiler_version") for path in paths}
                if len(versions) != 1 or None in versions:
                    raise ValueError("Missing/inconsistent producing Kotlin compiler version")
                prefix, compiler = kotlin_compiler(args, versions.pop())
                argument_variants = {
                    tuple(manifests[path].get("kotlin_compiler_arguments", [])) for path in paths
                }
                if len(argument_variants) != 1:
                    raise ValueError("Inconsistent producing Kotlin compiler arguments")
                compiler_arguments = list(argument_variants.pop())
                if not compiler_arguments or not all(isinstance(arg, str) for arg in compiler_arguments):
                    raise ValueError("Missing producing Kotlin compiler arguments")
                compiler["arguments"] = compiler_arguments
                java_sources.append(
                    sourcepath[1] / "io/temporal/testing/internal/history/ReplaySessions.java")
                kotlin_root = next(root for root in sourcepath
                                   if root.name == "kotlin" and source.is_relative_to(root))
                java_helpers = sorted((kotlin_root.parent / "java").rglob("*.java"))
                java_sources.extend(java_helpers)
                compiler["committed_java_helpers"] = list(map(str, java_helpers))
                kotlin_output = work / "kotlin-classes"
                kotlin_output.mkdir()
                kotlin_command = [
                    *prefix, "-no-stdlib", "-no-reflect", "-jvm-target", "1.8",
                    *compiler_arguments,
                    "-classpath", str(classes) + os.pathsep + compile_classpath,
                    "-d", str(kotlin_output), str(source),
                ]
                (work / "kotlin-compiler.json").write_text(json.dumps(compiler, indent=2) + "\n")
            command = [args.javac, "--release", "8", "-Xprefer:source",
                       "-cp", compile_classpath,
                       "-sourcepath", os.pathsep.join(map(str, sourcepath)),
                       "-d", str(classes), *map(str, java_sources)]
            phase = "compile"
            (work / "compile-command.json").write_text(json.dumps(command, indent=2) + "\n")
            with (work / "compile.log").open("w") as log:
                run(*command, stdout=log, stderr=subprocess.STDOUT)
                if kotlin_command:
                    (work / "kotlin-compile-command.json").write_text(
                        json.dumps(kotlin_command, indent=2) + "\n")
                    run(*kotlin_command, stdout=log, stderr=subprocess.STDOUT)
                    # Kotlin must not resolve Java nested classes from its own output directory.
                    merge_compiler_output(kotlin_output, classes)
            for name in SDK_CLASSES:
                if (classes / name).exists():
                    raise ValueError("Historical application classes shadow SDK code: " + name)
            identity_command = [args.java, "-cp", str(classes) + os.pathsep + compile_classpath,
                                MAIN_CLASS, "--identity"]
            identity = subprocess.check_output(
                identity_command, text=True, stderr=subprocess.STDOUT)
            (work / "compile-sdk-identity.log").write_text(identity)
            compile_version = next(
                line.removeprefix("Replay SDK: ") for line in identity.splitlines()
                if line.startswith("Replay SDK: "))
            producing_versions = {manifests[path]["sdk_version"] for path in paths}
            if args.compile_classpath and producing_versions != {compile_version}:
                raise ValueError(
                    f"Expected producing compile SDKs {producing_versions}, loaded {compile_version}")
            bytecode = directory_digest(classes)
            historical_bytecode = historical_application_digest(classes)
            compiled.append({
                "source_revision": revision, "factory": factory, "cases": list(map(str, paths)),
                "compile_sdk_version": compile_version, "application_bytecode": bytecode,
                "source_language": language, "kotlin_compiler": compiler,
                "historical_application_bytecode": historical_bytecode,
            })
            environment = dict(environment)
            env = {**os.environ, **environment, "TEMPORAL_SERVICE_ADDRESS": args.target}
            origins = runtime_provenance["sdk_origins"]
            command = [
                args.java,
                "-Dtemporal.history.expectedSdkCodeSource="
                + origins["io/temporal/client/WorkflowClient.class"],
                "-Dtemporal.history.expectedServiceCodeSource="
                + origins["io/temporal/serviceclient/Version.class"],
            ]
            if args.require_sdk_version:
                command += ["-Dtemporal.history.expectedSdkVersion=" + args.require_sdk_version]
            command += ["-cp", str(classes) + os.pathsep + classpath,
                        MAIN_CLASS, factory, *map(str, paths)]
            phase = "replay"
            (work / "replay-command.json").write_text(json.dumps(command, indent=2) + "\n")
            with (work / "replay.log").open("w") as log:
                run(*command, env=env, stdout=log, stderr=subprocess.STDOUT)
            validated.append({
                "source_revision": revision, "factory": factory, "cases": list(map(str, paths)),
                "compile_sdk_version": compile_version,
                "nexus_endpoint": nexus_endpoint,
                "namespaces": sorted({manifests[path]["namespace"] for path in paths}),
                "namespace_check": "Session client namespace checked against every manifest",
                "application_bytecode": bytecode,
                "historical_application_bytecode": historical_bytecode,
                "sdk_shadow_check": "No SDK implementation classes in application output",
            })
            print(f"PASS {revision} {factory}: {len(paths)} histories")
        except Exception as error:
            message = (
                f"{Path(error.cmd[0]).name} exited {error.returncode}"
                if isinstance(error, subprocess.CalledProcessError) else str(error))
            group_error = message
            failures.append({"source_revision": revision, "factory": factory,
                             "cases": list(map(str, paths)), "phase": phase, "error": message,
                             "artifacts": str(work)})
            print(f"FAIL {phase} {revision} {factory}: {message}; logs: {work}")
        finally:
            case_results.extend(replay_results(paths, work / "replay.log", phase, group_error))
    (args.work / "report.json").write_text(json.dumps({
        "groups": len(groups), "histories": sum(map(len, groups.values())),
        "failed_groups": failures, "validated_groups": validated,
        "compiled_groups": compiled, "case_results": case_results,
        "compile_classpath": compile_provenance, "runtime_classpath": runtime_provenance,
        "runtime_sdk_version_required": args.require_sdk_version,
        "java": subprocess.check_output([args.java, "-version"], stderr=subprocess.STDOUT, text=True),
        "javac": subprocess.check_output([args.javac, "-version"], stderr=subprocess.STDOUT, text=True),
        "launcher_sha256": harness_hashes["ReplayMain.java"],
        "session_abi_sha256": harness_hashes["ReplayFactory.java"],
        "harness_sources_snapshotted_before_compilation": True,
    }, indent=2) + "\n")
    return bool(failures)


@lru_cache(maxsize=None)
def source_fingerprint(repository, revision):
    """Retain non-engine dependencies conservatively, without interpreting arbitrary factories."""
    entries = []
    for entry in git(repository, "ls-tree", "-r", revision).splitlines():
        path = entry.split(b"\t", 1)[1]
        if not path.startswith((b"temporal-sdk/src/main/", b"temporal-serviceclient/src/main/")):
            entries.append(entry)
    if not entries:
        raise ValueError("Missing committed test sources")
    # Tree entry hashes depend on source bytes/path, not Git commit or SDK version.
    return hashlib.sha256(b"\n".join(entries)).hexdigest()


def structure(value):
    # Payloads, markers, failures, IDs/relationships, flags and all unknown fields are retained.
    # This deliberately misses duplicates rather than erase workflow-observable state.
    if not isinstance(value, dict):
        raise ValueError("Expected history JSON object")
    result = dict(value)
    if "events" in value:
        result["events"] = [
            {key: child for key, child in event.items() if key not in {"eventTime", "taskId"}}
            for event in value["events"]
        ]
    elif "history" in value:
        result["history"] = structure(value["history"])
    else:
        raise ValueError("History JSON has no event list")
    return result


def dedup(args):
    baseline = cases(args.against) if args.against else []
    fresh = cases(args.directory)
    representatives = {}
    decisions = []
    for path, manifest in baseline + fresh:
        unresolved = None
        try:
            if manifest.get("contains_unknown_fields", True):
                raise ValueError("Protobuf contains unknown fields; retain original bytes")
            fingerprint = source_fingerprint(args.repository, manifest["source_revision"])
            history = structure(json.loads((path / "history.json").read_text()))
            key = hashlib.sha256(json.dumps({
                "source_dependencies": fingerprint,
                "factory": manifest["replay_factory"],
                "environment": manifest["workflow_environment"],
                "namespace": manifest["namespace"],
                "nexus_endpoint": manifest.get("nexus_endpoint"),
                "replay_environment": manifest["replay_environment"],
                "source_language": manifest.get("replay_language", "java"),
                "kotlin_compiler_version": manifest.get("kotlin_compiler_version"),
                "kotlin_compiler_arguments": manifest.get("kotlin_compiler_arguments"),
                "history": history,
            }, sort_keys=True).encode()).hexdigest()
            representative = representatives.setdefault(key, str(path))
        except Exception as error:
            representative = str(path)
            unresolved = str(error)
        if (path, manifest) not in baseline:
            decisions.append({
                "case": str(path), "history_sha256": manifest["history_sha256"],
                "decision": "keep" if representative == str(path) else "duplicate",
                "representative": representative,
                "unresolved": unresolved or (
                    "No equivalent case proved by non-engine source dependency superset and "
                    "conservative history structure" if representative == str(path) else None),
            })
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps({
        "version": 1, "decisions": decisions,
        "policy": "Read-only publication plan; fresh variants must be replayed before applying.",
    }, indent=2) + "\n")
    print(f"Wrote {len(decisions)} publication decisions to {args.output}; no cases changed")
    return False


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    replay_parser = sub.add_parser("replay")
    replay_parser.add_argument("directory", type=Path)
    replay_parser.add_argument("--repository", type=Path, default=ROOT)
    replay_parser.add_argument("--classpath", type=Path,
                               default=ROOT / "build/history-corpus/replay-classpath.txt")
    replay_parser.add_argument("--compile-classpath", type=Path,
                               help="Producing release classpath file; runtime remains --classpath")
    replay_parser.add_argument("--work", type=Path, required=True)
    replay_parser.add_argument("--java", default="java")
    replay_parser.add_argument("--javac", default="javac")
    replay_parser.add_argument("--require-sdk-version")
    replay_parser.add_argument("--kotlin-compiler-classpath", type=Path,
                               help="Pinned producing Kotlin compiler/tool dependencies, not candidate SDK classes")
    replay_parser.add_argument("--target", default=os.environ.get("TEMPORAL_SERVICE_ADDRESS"),
                               required=not bool(os.environ.get("TEMPORAL_SERVICE_ADDRESS")),
                               help="Local dev-server endpoint for official Worker cleanup RPCs")
    dedup_parser = sub.add_parser("dedup")
    dedup_parser.add_argument("directory", type=Path)
    dedup_parser.add_argument("--against", type=Path)
    dedup_parser.add_argument("--repository", type=Path, default=ROOT)
    dedup_parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    raise SystemExit(replay(args) if args.command == "replay" else dedup(args))


if __name__ == "__main__":
    main()
