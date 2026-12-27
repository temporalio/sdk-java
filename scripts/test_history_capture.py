import io
import json
from pathlib import Path
import tarfile
import tempfile
import unittest
from unittest.mock import patch

import history_capture


class CaptureRecipeTest(unittest.TestCase):
    def materialize(self, root, options):
        corpus = root / "corpus"
        corpus.mkdir()
        release = {
            "sdk_version": "1.42.0", "source_revision": "a" * 40,
            "java_test_methods": {"example.Test": ["test"]}, "kotlin_test_methods": {},
            **options,
        }
        (corpus / "release.json").write_text(json.dumps(release))
        archive = io.BytesIO()
        with tarfile.open(fileobj=archive, mode="w") as output:
            file = tarfile.TarInfo(
                "temporal-testing/src/main/java/io/temporal/testing/internal/Fixture.java")
            data = b"class Fixture {}"
            file.size = len(data)
            output.addfile(file, io.BytesIO(data))
        with patch.object(history_capture.history_ci, "fetch_sources"), \
                patch.object(history_capture.history_ci, "validate", return_value=[
                    (corpus / "case", {"source_revision": "a" * 40, "sdk_version": "1.42.0"})]), \
                patch.object(history_capture.subprocess, "check_output", return_value=archive.getvalue()):
            return history_capture.materialize(corpus, root, root / "work")

    def test_committed_named_test_roots_and_original_platform_are_reconstructible(self):
        with tempfile.TemporaryDirectory() as directory:
            options = {
                "java_source_roots": ["temporal-test-server/src/test/java"],
                "capture_fixture_sources": [
                    "temporal-testing/src/main/java/io/temporal/testing/TestWorkflowExtension.java"],
                "junit_platform": True,
                "additional_sdk_modules": ["temporal-workflowstreams"],
            }
            provenance = self.materialize(Path(directory), options)
            for key, value in options.items():
                self.assertEqual(provenance[key], value)

    def test_recipes_cannot_escape_sources_or_request_arbitrary_dependencies(self):
        for options in [
            {"java_source_roots": ["../outside"]},
            {"capture_fixture_sources": ["/outside/Fixture.java"]},
            {"junit_platform": "true"},
            {"additional_sdk_modules": ["untrusted:library:latest"]},
        ]:
            with self.subTest(options=options), tempfile.TemporaryDirectory() as directory:
                with self.assertRaises(ValueError):
                    self.materialize(Path(directory), options)
