#!/usr/bin/env python3
"""Fail-closed helpers for replaying the reviewed Java/Kotlin history corpus."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import time

import history_corpus
import history_replay

ROOT = Path(__file__).resolve().parents[1]
PIN = ROOT / ".github/history-corpus-revision.txt"
SDK_REPOSITORY = "temporalio/sdk-java"
SDK_REMOTE = "https://github.com/temporalio/sdk-java.git"


def approved_revision(path=PIN):
    revision = path.read_text().strip()
    if not re.fullmatch(r"[0-9a-f]{40}", revision):
        raise ValueError(
            "Java corpus pin is pending: publish the recorded SDK source refs, land the corpus, "
            "then set .github/history-corpus-revision.txt to its reviewed full commit SHA"
        )
    return revision


def validate(directory):
    directory = directory.resolve()
    cases = history_corpus.cases(directory)
    index = json.loads((directory / "case-index.json").read_text())
    if index.get("schema_version") != 1:
        raise ValueError("Unsupported Java corpus index schema")
    indexed = {}
    for entry in index["cases"]:
        relative = Path(entry["path"])
        if relative.is_absolute() or ".." in relative.parts:
            raise ValueError("Unsafe case index path")
        case = (directory / relative).resolve()
        if not case.is_relative_to(directory) or case in indexed:
            raise ValueError("Escaping or duplicate indexed case")
        for name in ("manifest.json", "history.json", "history.pb"):
            if hashlib.sha256((case / name).read_bytes()).hexdigest() != entry["sha256"][name]:
                raise ValueError("Final corpus byte checksum mismatch: " + str(case / name))
        indexed[case] = entry
    if set(indexed) != {path for path, _ in cases}:
        raise ValueError("Corpus index and discovered cases differ")
    return cases


def source_pins(directory, cases):
    document = json.loads((directory / "sources.json").read_text())
    if document.get("schema_version") != 1:
        raise ValueError("Unsupported Java source-pin schema")
    pins = {}
    for entry in document["sources"]:
        revision = entry["revision"]
        ref = entry["ref"]
        if entry["repository"] != SDK_REPOSITORY:
            raise ValueError("Recorded source repository is not the trusted Java SDK")
        if not re.fullmatch(r"[0-9a-f]{40}", revision):
            raise ValueError("Source revision must be a full immutable commit")
        if not re.fullmatch(r"refs/(heads|tags)/[A-Za-z0-9._/-]+", ref) or ".." in ref or "//" in ref:
            raise ValueError("Invalid documented SDK source ref")
        if revision in pins:
            raise ValueError("Duplicate recorded SDK source pin")
        pins[revision] = entry
    if {manifest["source_revision"] for _, manifest in cases} != set(pins):
        raise ValueError("Every recorded source commit must have exactly one documented SDK ref")
    return pins


def fetch_sources(directory, repository):
    cases = validate(directory)
    pins = source_pins(directory, cases)
    for revision, entry in sorted(pins.items()):
        subprocess.run(
            ["git", "-C", str(repository), "fetch", "--no-tags", "--depth=1", SDK_REMOTE, entry["ref"]],
            check=True,
        )
        fetched = subprocess.check_output(
            ["git", "-C", str(repository), "rev-parse", "FETCH_HEAD^{commit}"], text=True
        ).strip()
        if fetched != revision:
            raise ValueError("Documented SDK ref does not resolve to recorded source: " + revision)
        subprocess.run(
            ["git", "-C", str(repository), "cat-file", "-e", revision + "^{commit}"], check=True
        )
    return pins


def strict_report(directory, report_path):
    cases = validate(directory)
    report = json.loads(report_path.read_text())
    expected = {str(path) for path, _ in cases}
    results = report.get("case_results", [])
    if len(results) != len(expected) or {row["case"] for row in results} != expected:
        raise ValueError("Replay did not report exactly every final corpus case")
    failures = [row for row in results if row["status"] != "pass"]
    if failures or report.get("failed_groups"):
        raise ValueError("Strict corpus replay requires every case to pass; no skips or whitelist")
    return len(results)


def wait_server(executable, target, timeout=30):
    deadline = time.monotonic() + timeout
    command = [
        str(executable), "--disable-config-env", "--disable-config-file",
        "--address", target, "--namespace", "UnitTest", "--command-timeout", "3s",
        "operator", "namespace", "describe",
    ]
    while True:
        result = subprocess.run(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        if result.returncode == 0:
            return
        if time.monotonic() >= deadline:
            raise RuntimeError("Local replay cleanup server is not ready:\n" + result.stdout)
        time.sleep(0.2)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    ref = commands.add_parser("ref")
    ref.add_argument("--pin", type=Path, default=PIN)
    ref.add_argument("--github-output", type=Path)
    check = commands.add_parser("validate")
    check.add_argument("directory", type=Path)
    fetch = commands.add_parser("fetch-sources")
    fetch.add_argument("directory", type=Path)
    fetch.add_argument("--repository", type=Path, default=ROOT)
    strict = commands.add_parser("strict-report")
    strict.add_argument("directory", type=Path)
    strict.add_argument("report", type=Path)
    server = commands.add_parser("wait-server")
    server.add_argument("executable", type=Path)
    server.add_argument("--target", default="127.0.0.1:7333")
    history_replay.add_arguments(commands.add_parser("replay"))
    args = parser.parse_args()
    if args.command == "ref":
        revision = approved_revision(args.pin)
        if args.github_output:
            with args.github_output.open("a") as output:
                output.write("sha=" + revision + "\n")
        print(revision)
    elif args.command == "validate":
        cases = validate(args.directory)
        source_pins(args.directory, cases)
        print(f"Validated {len(cases)} original final-byte cases")
    elif args.command == "fetch-sources":
        print("Fetched exact source commits from documented trusted SDK refs:",
              len(fetch_sources(args.directory, args.repository)))
    elif args.command == "strict-report":
        print("Strict replay passed:", strict_report(args.directory, args.report))
    elif args.command == "replay":
        history_replay.replay(args)
    else:
        wait_server(args.executable, args.target)


if __name__ == "__main__":
    main()
