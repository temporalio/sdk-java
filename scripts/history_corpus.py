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


ROOT = Path(__file__).resolve().parents[1]
TESTS = "temporal-sdk/src/test"
SUPPORT = "temporal-testing/src/main/java/io/temporal/testing/internal"


def run(*args, **kwargs):
    return subprocess.run(args, check=True, **kwargs)


def git(repository, *args):
    return subprocess.check_output(["git", "-C", str(repository), *args])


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
        found.append((path.parent.resolve(), manifest))
    if not found:
        raise ValueError("No cases in " + str(directory))
    return found


def extract(repository, revision, destination):
    """Extract only immutable test/support sources, never Git history or an SDK implementation."""
    archive = git(repository, "archive", "--format=tar", revision, TESTS, SUPPORT)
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
    return [destination / TESTS / "java", support]


def replay(args):
    classpath = Path(args.classpath).read_text().strip()
    if not classpath:
        raise ValueError("Empty candidate SDK classpath")
    groups = collections.defaultdict(list)
    for path, manifest in cases(args.directory):
        environment = manifest.get("replay_environment", {})
        if set(environment) != {
            "USE_EXTERNAL_SERVICE", "USE_DOCKER_SERVICE", "USE_VIRTUAL_THREADS"
        }:
            raise ValueError("Missing reproducible replay environment: " + str(path))
        if any(value not in {"true", "false"} for value in environment.values()):
            raise ValueError("Invalid recorded replay environment: " + str(path))
        groups[(manifest["source_revision"], manifest["replay_factory"],
                tuple(sorted(environment.items())))].append(path)
    failures = []
    # Distinct factory groups never share class loaders or mutable workflow statics.
    for index, ((revision, factory, environment), paths) in enumerate(groups.items()):
        work = args.work / f"{index:04d}-{revision}"
        try:
            if work.exists():
                raise ValueError("Use a fresh replay work directory: " + str(work))
            sourcepath = extract(args.repository, revision, work / "sources")
            classes = work / "classes"
            classes.mkdir()
            outer = factory.split("$", 1)[0].replace(".", "/") + ".java"
            source = sourcepath[0] / outer
            if not source.is_file():
                raise ValueError("Factory must be committed in SDK test sources: " + str(source))
            command = [args.javac, "--release", "8", "-Xprefer:source",
                       "-cp", classpath, "-sourcepath", os.pathsep.join(map(str, sourcepath)),
                       "-d", str(classes), str(source)]
            with (work / "compile.log").open("w") as log:
                run(*command, stdout=log, stderr=subprocess.STDOUT)
            environment = dict(environment)
            env = {**os.environ, **environment, "TEMPORAL_SERVICE_ADDRESS": args.target}
            command = [args.java]
            if args.require_sdk_version:
                command += ["-Dtemporal.history.expectedSdkVersion=" + args.require_sdk_version]
            command += ["-cp", str(classes) + os.pathsep + classpath,
                        "io.temporal.testing.internal.history.ReplayMain", factory, *map(str, paths)]
            with (work / "replay.log").open("w") as log:
                run(*command, env=env, stdout=log, stderr=subprocess.STDOUT)
            print(f"PASS {revision} {factory}: {len(paths)} histories")
        except Exception as error:
            failures.append({"source_revision": revision, "factory": factory,
                             "cases": list(map(str, paths)), "error": str(error),
                             "artifacts": str(work)})
            print(f"FAIL {revision} {factory}: {error}; logs: {work}")
    args.work.mkdir(parents=True, exist_ok=True)
    (args.work / "report.json").write_text(json.dumps({
        "groups": len(groups), "histories": sum(map(len, groups.values())),
        "failed_groups": failures,
    }, indent=2) + "\n")
    return bool(failures)


@lru_cache(maxsize=None)
def source_fingerprint(repository, revision):
    """Whole test/support trees are conservative dependency supersets, not a factory interpreter."""
    entries = git(repository, "ls-tree", "-r", revision, TESTS, SUPPORT).splitlines()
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
                "replay_environment": manifest["replay_environment"],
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
                    "No equivalent case proved by whole-source dependency superset and "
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
    replay_parser.add_argument("--work", type=Path, required=True)
    replay_parser.add_argument("--java", default="java")
    replay_parser.add_argument("--javac", default="javac")
    replay_parser.add_argument("--require-sdk-version")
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
