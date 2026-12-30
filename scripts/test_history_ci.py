import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import history_ci


class HistoryCiTest(unittest.TestCase):
    def fixture(self, root):
        case = root / "1.42.0/case"
        case.mkdir(parents=True)
        history = b'{"events":[]}'
        protobuf = b"fixture-protobuf"
        (case / "history.json").write_bytes(history)
        (case / "history.pb").write_bytes(protobuf)
        (case / "manifest.json").write_text(json.dumps({
            "schema_version": 1, "sdk": "java", "sdk_version": "1.42.0",
            "workflow_environment": "local", "source_revision": "a" * 40,
            "test_id": "example.Test#test", "replay_factory": "example.Test$Factory",
            "history_sha256": hashlib.sha256(history).hexdigest(),
            "history_protobuf_sha256": hashlib.sha256(protobuf).hexdigest(),
        }))
        (root / "case-index.json").write_text(json.dumps({
            "schema_version": 1,
            "cases": [{
                "path": "1.42.0/case",
                "sha256": {name: hashlib.sha256((case / name).read_bytes()).hexdigest()
                           for name in ("manifest.json", "history.json", "history.pb")},
            }],
        }))
        (root / "sources.json").write_text(json.dumps({
            "schema_version": 1,
            "sources": [{"repository": "temporalio/sdk-java", "revision": "a" * 40,
                         "ref": "refs/heads/history-corpus/releases/fixture"}],
        }))
        return case.resolve()

    def test_discovers_all_java_release_cohorts_in_the_same_snapshot(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / "java/README.md").parent.mkdir()
            (root / "java/README.md").touch()
            (root / "java/notes").mkdir()
            (root / "go/1.44.0").mkdir(parents=True)
            for release in ("1.43.0", "1.42.0"):
                cohort = root / "java" / release
                self.fixture(cohort)
                (cohort / "release.json").write_text(json.dumps({"sdk_version": release}))
            self.assertEqual(history_ci.release_cohorts(root), ["1.42.0", "1.43.0"])

    def test_discovery_rejects_empty_and_incomplete_release_sets(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            java = root / "java"
            java.mkdir()
            with self.assertRaisesRegex(ValueError, "No published"):
                history_ci.release_cohorts(root)
            (java / "1.42.0").mkdir()
            with self.assertRaisesRegex(ValueError, "Incomplete"):
                history_ci.release_cohorts(root)

    def test_final_manifest_bytes_are_checked_too(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            case = self.fixture(root)
            self.assertEqual(len(history_ci.validate(root)), 1)
            manifest = json.loads((case / "manifest.json").read_text())
            manifest["test_id"] = "changed after approval"
            (case / "manifest.json").write_text(json.dumps(manifest))
            with self.assertRaisesRegex(ValueError, "Final corpus byte checksum"):
                history_ci.validate(root)

    def test_sources_are_only_fetched_from_documented_trusted_refs(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            self.fixture(root)
            with patch.object(history_ci.subprocess, "run") as commands, \
                    patch.object(history_ci.subprocess, "check_output", return_value="a" * 40 + "\n"):
                history_ci.fetch_sources(root, root)
            self.assertIn(history_ci.SDK_REMOTE, commands.call_args_list[0].args[0])
            with patch.object(history_ci.subprocess, "run"), \
                    patch.object(history_ci.subprocess, "check_output", return_value="b" * 40 + "\n"):
                with self.assertRaisesRegex(ValueError, "does not resolve"):
                    history_ci.fetch_sources(root, root)
            sources = json.loads((root / "sources.json").read_text())
            sources["sources"][0]["repository"] = "untrusted/other"
            (root / "sources.json").write_text(json.dumps(sources))
            with self.assertRaisesRegex(ValueError, "not the trusted Java SDK"):
                history_ci.source_pins(root, history_ci.validate(root))

    def test_every_case_must_pass_without_skips_or_missing_results(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            case = self.fixture(root)
            report = root / "report.json"
            for status in ["fail", "skip_no_completed_task", "not_reported"]:
                report.write_text(json.dumps({
                    "case_results": [{"case": str(case), "status": status}], "failed_groups": [],
                }))
                with self.assertRaisesRegex(ValueError, "every case to pass"):
                    history_ci.strict_report(root, report)
            report.write_text(json.dumps({"case_results": [], "failed_groups": []}))
            with self.assertRaisesRegex(ValueError, "exactly every"):
                history_ci.strict_report(root, report)
            report.write_text(json.dumps({
                "case_results": [{"case": str(case), "status": "pass"}], "failed_groups": [],
            }))
            self.assertEqual(history_ci.strict_report(root, report), 1)
