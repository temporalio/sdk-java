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
