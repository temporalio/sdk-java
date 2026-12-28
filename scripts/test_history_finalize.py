import json
from pathlib import Path
import tempfile
import unittest
import xml.etree.ElementTree as ET

import history_finalize
import test_history_corpus


class HostFinalizationTest(unittest.TestCase):
    SESSION = "11111111-1111-4111-8111-111111111111"
    def fixture(self, root, name="test"):
        quarantine = root / "quarantine"
        case = quarantine / "1.42.0/recipe/history"
        test_history_corpus.CorpusTest().case(case)
        manifest = json.loads((case / "manifest.json").read_text())
        manifest["test_id"] = "example.Test#" + name
        manifest["publication_policy"] = "requires_exact_host_outcome"
        manifest["capture_session"] = self.SESSION
        (case / "manifest.json").write_text(json.dumps(manifest))
        junit = root / "junit"
        junit.mkdir()
        suite = ET.Element("testsuite", tests="1", failures="0", errors="0", skipped="0")
        ET.SubElement(suite, "testcase", classname="example.Test", name=name)
        ET.ElementTree(suite).write(junit / "TEST-example.Test.xml")
        return quarantine, case, junit, suite

    def test_exact_passing_instance_preserves_all_original_bytes(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            quarantine, case, junit, _ = self.fixture(root, "test(true, false) [0]")
            original = {name: (case / name).read_bytes()
                        for name in ("manifest.json", "history.json", "history.pb")}
            receipt = history_finalize.finalize(quarantine, junit, root / "published", 0, self.SESSION)
            self.assertEqual(len(receipt["promoted_cases"]), 1)
            target = root / "published/1.42.0/recipe/history"
            for name, value in original.items():
                self.assertEqual((target / name).read_bytes(), value)
                self.assertEqual((case / name).read_bytes(), value)

    def empty_fixture(self, root, observed=1):
        quarantine = root / "quarantine" / self.SESSION
        reports = quarantine / "reports"
        reports.mkdir(parents=True)
        report = {
            "source_revision": "a" * 40, "test_id": "example.Test#test",
            "root_runs": observed, "observed_executions": observed,
            "omitted_without_completed_task": observed, "histories": 0,
        }
        path = reports / "capture.json"
        path.write_text(json.dumps(report))
        junit = root / "junit"
        junit.mkdir()
        suite = ET.Element("testsuite", tests="1", failures="0", errors="0", skipped="0")
        ET.SubElement(suite, "testcase", classname="example.Test", name="test")
        ET.ElementTree(suite).write(junit / "TEST-example.Test.xml")
        return quarantine, junit, path, report

    def test_accounted_empty_capture_finalizes_without_inventing_a_case(self):
        for observed in [0, 1, 3]:
            with self.subTest(observed=observed), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary)
                quarantine, junit, path, _ = self.empty_fixture(root, observed)
                original = path.read_bytes()
                receipt = history_finalize.finalize(
                    quarantine, junit, root / "published", 0, self.SESSION)
                self.assertEqual(receipt["promoted_cases"], [])
                self.assertEqual(receipt["instance_counts"], {"pass": 1})
                self.assertEqual(receipt["no_case_capture_evidence"][0]["observed_executions"], observed)
                self.assertEqual(path.read_bytes(), original)
                self.assertEqual(list((root / "published").rglob("manifest.json")), [])

    def test_unknown_or_inconsistent_empty_capture_never_finalizes(self):
        for mismatch in ["missing_report", "identity", "duplicate", "histories", "omissions",
                         "negative", "missing_counter", "boolean_counter", "source", "old_session",
                         "orphan_json", "orphan_protobuf"]:
            with self.subTest(mismatch=mismatch), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary)
                quarantine, junit, path, report = self.empty_fixture(root)
                if mismatch == "identity":
                    report["test_id"] = "example.Test#other"
                elif mismatch == "histories":
                    report["histories"] = 1
                elif mismatch == "omissions":
                    report["omitted_without_completed_task"] = 0
                elif mismatch == "negative":
                    report["root_runs"] = -1
                elif mismatch == "missing_counter":
                    report.pop("observed_executions")
                elif mismatch == "boolean_counter":
                    report["root_runs"] = True
                elif mismatch == "source":
                    report["source_revision"] = "mutable-branch"
                path.write_text(json.dumps(report))
                if mismatch == "missing_report":
                    path.unlink()
                elif mismatch == "duplicate":
                    (path.parent / "duplicate.json").write_bytes(path.read_bytes())
                elif mismatch == "old_session":
                    replacement = quarantine.with_name("22222222-2222-4222-8222-222222222222")
                    quarantine.rename(replacement)
                    quarantine = replacement
                elif mismatch in {"orphan_json", "orphan_protobuf"}:
                    (quarantine / ("history.json" if mismatch == "orphan_json" else "history.pb")).write_bytes(b"orphan")
                with self.assertRaises(ValueError):
                    history_finalize.finalize(quarantine, junit, root / "published", 0, self.SESSION)
                self.assertFalse((root / "published").exists())

    def test_failed_skipped_cleanup_and_duplicate_outcomes_never_promote(self):
        for outcome in ["runner", "failure", "skipped", "cleanup", "duplicate", "missing_xml"]:
            with self.subTest(outcome=outcome), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary)
                quarantine, _, junit, suite = self.fixture(root)
                if outcome in {"failure", "skipped"}:
                    ET.SubElement(suite.find("testcase"), outcome)
                elif outcome == "cleanup":
                    suite.set("errors", "1")
                elif outcome == "duplicate":
                    ET.SubElement(suite, "testcase", classname="example.Test", name="test")
                ET.ElementTree(suite).write(junit / "TEST-example.Test.xml")
                if outcome == "missing_xml":
                    (junit / "TEST-example.Test.xml").unlink()
                with self.assertRaises(ValueError):
                    history_finalize.finalize(
                        quarantine, junit, root / "published", 1 if outcome == "runner" else 0,
                        self.SESSION)
                self.assertFalse((root / "published").exists())

    def test_unmatched_ambiguous_unquarantined_and_corrupt_cases_never_promote(self):
        for mismatch in ["identity", "parameter_spacing", "policy", "corrupt", "old_attempt"]:
            with self.subTest(mismatch=mismatch), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary)
                quarantine, case, junit, suite = self.fixture(root, "test(true, false) [0]")
                if mismatch == "identity":
                    suite.find("testcase").set("name", "other")
                elif mismatch == "parameter_spacing":
                    suite.find("testcase").set("name", "test(true,false) [0]")
                elif mismatch == "policy":
                    manifest = json.loads((case / "manifest.json").read_text())
                    manifest.pop("publication_policy")
                    (case / "manifest.json").write_text(json.dumps(manifest))
                elif mismatch == "corrupt":
                    (case / "history.pb").write_bytes(b"corrupt")
                else:
                    manifest = json.loads((case / "manifest.json").read_text())
                    manifest["capture_session"] = "22222222-2222-4222-8222-222222222222"
                    (case / "manifest.json").write_text(json.dumps(manifest))
                ET.ElementTree(suite).write(junit / "TEST-example.Test.xml")
                with self.assertRaises(ValueError):
                    history_finalize.finalize(quarantine, junit, root / "published", 0, self.SESSION)
                self.assertFalse((root / "published").exists())
