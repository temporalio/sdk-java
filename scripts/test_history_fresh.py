import hashlib
import json
from pathlib import Path
import sys
import tempfile
import unittest

from history_fresh import PROFILE, run_shard, validate_capture


class FreshCaptureTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.module = Path(work.name)
        self.junit = self.module / "junit" / "TEST-example.xml"
        self.junit.parent.mkdir()
        self.junit.write_text('<testsuite><testcase classname="A" name="test[0]"/></testsuite>')
        self.identity = "A#test[0]"
        self.methods = {"A#test": ""}
        self.path = self.module / "histories" / "raw"
        self.path.mkdir(parents=True)
        self.report = self.path.parent / "reports" / "run.json"
        self.report.parent.mkdir()
        self.revision = "a" * 40
        self.manifest = {
            "schema_version": 1, "sdk": "java",
            "sdk_version": "version", "workflow_environment": "local",
            "replay_environment": PROFILE, "source_revision": self.revision,
            "test_id": self.identity,
        }

    def capture(self, starts, observed, omitted, histories):
        self.report.write_text(json.dumps({
            "source_revision": self.revision, "test_id": self.identity,
            "root_runs": starts, "observed_executions": observed,
            "omitted_without_completed_task": omitted, "histories": histories,
        }))
        if histories:
            for name, field in (("history.pb", "history_protobuf_sha256"),
                                ("history.json", "history_sha256")):
                sample = b"synthetic validator test"
                (self.path / name).write_bytes(sample)
                self.manifest[field] = hashlib.sha256(sample).hexdigest()
            (self.path / "manifest.json").write_text(json.dumps(self.manifest))

    def validate(self):
        return validate_capture(self.module, self.methods, self.revision, "version")

    def test_requires_all_history_bytes_and_passing_instances(self):
        self.capture(1, 2, 1, 1)
        self.assertEqual(1, len(self.validate()))
        self.junit.write_text('<testsuite><testcase classname="A" name="test[1]"/></testsuite>')
        with self.assertRaisesRegex(ValueError, "exact capture instance"):
            self.validate()
        (self.path / "manifest.json").unlink()
        with self.assertRaisesRegex(ValueError, "outside a validated case"):
            self.validate()
        self.capture(1, 2, 1, 1)
        self.report.unlink()
        with self.assertRaisesRegex(ValueError, "capture receipts"):
            self.validate()
        self.junit.write_text('<testsuite><testcase classname="A" name="test[0]">'
                              '<skipped/></testcase></testsuite>')
        with self.assertRaisesRegex(ValueError, "unsuccessful test outcome"):
            self.validate()

    def test_distinguishes_a_completed_task_omission_from_no_observation(self):
        self.capture(1, 1, 1, 0)
        self.assertEqual([], self.validate())
        self.capture(0, 0, 0, 0)
        with self.assertRaisesRegex(ValueError, "observed no executions"):
            self.validate()
        self.methods["A#test"] = "Checks an invalid request before workflow starts."
        self.assertEqual([], self.validate())

    def test_a_missing_or_failed_replay_result_cannot_pass(self):
        groups = [{"cases": [str(self.path)]}]
        with self.assertRaisesRegex(ValueError, "0/1 PASS"):
            run_shard(self.module, 0, [sys.executable, "-c", "pass"], groups)
        result = json.dumps({"case": str(self.path), "status": "fail"})
        with self.assertRaisesRegex(ValueError, "0/1 PASS"):
            run_shard(self.module, 1, [sys.executable, "-c", f"print('RESULT ' + {result!r})"], groups)
