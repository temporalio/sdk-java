#!/usr/bin/env python3
"""Own a fresh runner attempt and promote only its exact final passing quarantine instances."""
import argparse
import json
from pathlib import Path
import subprocess
import uuid

import history_finalize

ROOT = Path(__file__).resolve().parents[1]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source-provenance", type=Path, required=True)
    parser.add_argument("--test-id", required=True)
    parser.add_argument("--work", type=Path, required=True)
    parser.add_argument("--target", default="127.0.0.1:7333")
    args = parser.parse_args()
    provenance = json.loads(args.source_provenance.read_text())
    owner, method = args.test_id.split("#", 1)
    if method not in provenance["java_test_methods"].get(owner, []):
        raise ValueError("Test is not explicitly mapped by the immutable producer source recipe")
    work = args.work.resolve()
    work.mkdir(parents=True)
    session = str(uuid.uuid4())
    provenance["java_test_methods"] = {owner: [method]}
    provenance["kotlin_test_methods"] = {}
    (work / "source-provenance.json").write_text(json.dumps(provenance, indent=2) + "\n")
    command = [
        str(ROOT / "gradlew"), "--offline", "--no-daemon", "--max-workers=2",
        "-p", str(ROOT / "scripts/history_capture"),
        "-PhistoryWork=" + str(work), "-PhistoryTarget=" + args.target,
        "-PhistoryQuarantine=true", "-PhistoryCaptureSession=" + session,
        "captureJava", "--tests", owner + "." + method + "*",
    ]
    with (work / "runner.log").open("w") as log:
        result = subprocess.run(command, cwd=ROOT, stdout=log, stderr=subprocess.STDOUT)
    (work / "runner-attempt.json").write_text(json.dumps({
        "capture_session": session, "command": command, "exit_code": result.returncode,
        "source_revision": provenance["source_revision"], "test_id": args.test_id,
    }, indent=2) + "\n")
    try:
        receipt = history_finalize.finalize(
            work / "quarantine" / session, work / "java-junit",
            work / "promoted", result.returncode, session)
    except Exception as error:
        (work / "finalization-blocked.json").write_text(json.dumps({
            "capture_session": session, "reason": str(error), "promoted": False,
        }, indent=2) + "\n")
        raise
    print("Exact runner outcome promoted cases:", len(receipt["promoted_cases"]))


if __name__ == "__main__":
    main()
