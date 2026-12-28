#!/usr/bin/env python3
"""Promote quarantine bytes only after exact, final, unambiguous passing runner outcomes."""
import argparse
import collections
import hashlib
import json
from pathlib import Path
import re
import shutil
import xml.etree.ElementTree as ET

import history_corpus


def no_case_evidence(quarantine, outcomes, capture_session):
    if quarantine.name != capture_session or not outcomes:
        raise ValueError("Empty capture requires its exact runner-owned session directory and outcomes")
    if any(quarantine.rglob("history.json")) or any(quarantine.rglob("history.pb")):
        raise ValueError("Empty capture contains unindexed history bytes")
    reports = {}
    evidence = []
    for path in sorted((quarantine / "reports").glob("*.json")):
        report = json.loads(path.read_text())
        if not isinstance(report, dict):
            raise ValueError("Empty capture report must be an object")
        identity = report.get("test_id")
        if not isinstance(identity, str) or identity not in outcomes or identity in reports:
            raise ValueError("Empty capture has unmatched or ambiguous report identity")
        counters = [report.get(key) for key in (
            "root_runs", "observed_executions", "omitted_without_completed_task", "histories")]
        if any(type(value) is not int or value < 0 for value in counters):
            raise ValueError("Empty capture report lacks non-negative execution counters")
        roots, observed, omitted, histories = counters
        if histories != 0 or observed != omitted or roots > observed:
            raise ValueError("Empty capture is not fully accounted for by completed-task omissions")
        revision = report.get("source_revision")
        if not isinstance(revision, str) or not re.fullmatch(r"[0-9a-f]{40}", revision):
            raise ValueError("Empty capture report lacks immutable source identity")
        reports[identity] = report
        evidence.append({
            **report,
            "report": str(path.relative_to(quarantine)),
            "sha256": hashlib.sha256(path.read_bytes()).hexdigest(),
        })
    if set(reports) != set(outcomes):
        raise ValueError("Empty capture requires a report for every exact passing instance")
    return evidence


def finalize(quarantine, junit, destination, exit_code, capture_session):
    if not isinstance(capture_session, str) or not re.fullmatch(
            r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}", capture_session):
        raise ValueError("Finalization requires the fresh runner-owned session UUID")
    quarantine = quarantine.resolve()
    destination = destination.resolve()
    if exit_code != 0:
        raise ValueError("Runner did not finish successfully; quarantine must not be promoted")
    if destination.exists() or destination.is_relative_to(quarantine) or quarantine.is_relative_to(destination):
        raise ValueError("Use a fresh destination separate from quarantine")
    outcomes = {}
    evidence = []
    files = sorted(junit.glob("TEST-*.xml"))
    if not files:
        raise ValueError("No final JUnit XML; outcome is unknown")
    for path in files:
        document = ET.parse(path).getroot()
        suites = list(document.iter("testsuite"))
        if not suites:
            raise ValueError("JUnit document has no test suite")
        for suite in suites:
            if any(int(suite.get(key, "0")) for key in ("failures", "errors", "skipped")):
                raise ValueError("Suite has failed/skipped/cleanup outcomes; nothing may be promoted")
        for test in document.iter("testcase"):
            if any(test.find(key) is not None for key in ("failure", "error", "skipped")):
                raise ValueError("Failed or skipped instance; nothing may be promoted")
            name, owner = test.get("name"), test.get("classname")
            if not name or not owner:
                raise ValueError("JUnit instance lacks an exact runner identity")
            identity = owner + "#" + name
            if identity in outcomes:
                raise ValueError("Duplicate/ambiguous runner identity: " + identity)
            outcomes[identity] = "pass"
        evidence.append({"junit": path.name, "sha256": hashlib.sha256(path.read_bytes()).hexdigest()})
    empty_evidence = []
    if any(quarantine.rglob("manifest.json")):
        selected = history_corpus.cases(quarantine)
    else:
        # A passing test can observe runs without a completed workflow task; it exports no case.
        empty_evidence = no_case_evidence(quarantine, outcomes, capture_session)
        selected = []
    approved = []
    for case, manifest in selected:
        if manifest.get("publication_policy") != "requires_exact_host_outcome":
            raise ValueError("Case was not produced by host-quarantine collection")
        if manifest.get("capture_session") != capture_session:
            raise ValueError("Case belongs to another capture attempt/session")
        if outcomes.get(manifest["test_id"]) != "pass":
            raise ValueError("No exact final passing instance for " + manifest["test_id"])
        if not case.is_relative_to(quarantine):
            raise ValueError("Quarantine case escapes its root")
        approved.append((case, manifest))
    # Validate the whole set before creating any publishable output.
    destination.mkdir(parents=True)
    records = []
    for case, manifest in approved:
        target = destination / case.relative_to(quarantine)
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copytree(case, target)
        hashes = {}
        for name in ("manifest.json", "history.json", "history.pb"):
            original = (case / name).read_bytes()
            if (target / name).read_bytes() != original:
                raise ValueError("Original quarantine bytes changed during promotion")
            hashes[name] = hashlib.sha256(original).hexdigest()
        records.append({"case": str(target.relative_to(destination)),
                        "test_id": manifest["test_id"], "sha256": hashes})
    receipt = {
        "schema_version": 1, "runner_exit_code": 0,
        "capture_session": capture_session,
        "policy": "Exact instance identity; all final suites passing; no failed/skipped/ambiguous promotion",
        "junit_evidence": evidence, "promoted_cases": records,
        "instance_counts": dict(collections.Counter(outcomes.values())),
        "no_case_capture_evidence": empty_evidence,
    }
    (destination / "host-finalization.json").write_text(json.dumps(receipt, indent=2) + "\n")
    return receipt


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--quarantine", required=True, type=Path)
    parser.add_argument("--junit", required=True, type=Path)
    parser.add_argument("--destination", required=True, type=Path)
    parser.add_argument("--exit-code", required=True, type=int)
    parser.add_argument("--capture-session", required=True)
    args = parser.parse_args()
    receipt = finalize(
        args.quarantine, args.junit, args.destination, args.exit_code, args.capture_session)
    print("Promoted original passing quarantine cases:", len(receipt["promoted_cases"]))


if __name__ == "__main__":
    main()
