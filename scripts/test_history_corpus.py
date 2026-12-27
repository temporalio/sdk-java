import argparse
import hashlib
import io
import json
from pathlib import Path
import tempfile
import tarfile
import unittest
from unittest.mock import patch

import history_corpus as corpus


class CorpusTest(unittest.TestCase):
    def test_language_outputs_merge_without_shadowing_compiled_java(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            java = root / "java"
            kotlin = root / "kotlin"
            java.mkdir()
            kotlin.mkdir()
            (java / "Builder.class").write_bytes(b"original-java")
            (kotlin / "Workflow.class").write_bytes(b"original-kotlin")
            corpus.merge_compiler_output(kotlin, java)
            self.assertEqual((java / "Workflow.class").read_bytes(), b"original-kotlin")
            (kotlin / "Builder.class").write_bytes(b"conflicting-java")
            with self.assertRaisesRegex(ValueError, "conflicts with compiled Java"):
                corpus.merge_compiler_output(kotlin, java)
            self.assertEqual((java / "Builder.class").read_bytes(), b"original-java")

    def test_historical_fingerprint_excludes_only_current_launcher_and_abi(self):
        with tempfile.TemporaryDirectory() as temporary:
            classes = Path(temporary)
            package = classes / "io/temporal/testing/internal/history"
            package.mkdir(parents=True)
            (package / "ReplayFactory.class").write_bytes(b"abi-before")
            (package / "ReplaySessions.class").write_bytes(b"committed-config")
            workflow = classes / "Workflow.class"
            workflow.write_bytes(b"original-workflow")
            before = corpus.historical_application_digest(classes)
            (package / "ReplayFactory.class").write_bytes(b"abi-after")
            (package / "ReplayFactory$Marker.class").write_bytes(b"new-abi-marker")
            self.assertEqual(before, corpus.historical_application_digest(classes))
            (package / "ReplaySessions.class").write_bytes(b"changed-configuration")
            self.assertNotEqual(before, corpus.historical_application_digest(classes))
            (package / "ReplaySessions.class").write_bytes(b"committed-config")
            workflow.write_bytes(b"changed-workflow")
            self.assertNotEqual(before, corpus.historical_application_digest(classes))

    def test_replay_harness_is_frozen_before_factory_compilation(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            launcher = root / "ReplayMain.java"
            abi = root / "ReplayFactory.java"
            launcher.write_bytes(b"original-launcher")
            abi.write_bytes(b"original-abi")
            work = root / "work"
            work.mkdir()
            with patch.object(corpus, "LAUNCHER", launcher), \
                    patch.object(corpus, "SESSION_ABI", abi):
                sources, hashes = corpus.snapshot_harness(work)
                launcher.write_bytes(b"edited-launcher")
                abi.write_bytes(b"edited-abi")
            self.assertEqual(sources[0].read_bytes(), b"original-launcher")
            self.assertEqual(sources[1].read_bytes(), b"original-abi")
            self.assertEqual(hashes["ReplayMain.java"], corpus.hashlib.sha256(b"original-launcher").hexdigest())

    def test_failed_history_does_not_drop_a_passing_successor(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            original, successor = root / "original", root / "successor"
            log = root / "replay.log"
            log.write_text(
                f"FAIL replay {original}: IllegalArgumentException: Unexpected terminated event\n"
                f"PASS {successor}\n")
            results = corpus.replay_results(
                [original, successor], log, "replay", "java exited 1")
            self.assertEqual([r["status"] for r in results], ["fail", "pass"])
            self.assertIn("Unexpected terminated event", results[0]["error"])
            self.assertIsNone(results[1]["error"])

    def test_dependency_superset_ignores_engine_but_keeps_external_helpers(self):
        def tree(engine, helper):
            return (
                f"100644 blob {engine}\ttemporal-sdk/src/main/java/Engine.java\n"
                f"100644 blob {helper}\tcontrib/models/src/main/java/WorkflowModel.java\n"
            ).encode()
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            with patch.object(corpus, "git", side_effect=[
                tree("a" * 40, "b" * 40),
                tree("c" * 40, "b" * 40),
                tree("c" * 40, "d" * 40),
            ]):
                first = corpus.source_fingerprint(root, "a" * 40)
                new_engine = corpus.source_fingerprint(root, "b" * 40)
                new_helper = corpus.source_fingerprint(root, "c" * 40)
            self.assertEqual(first, new_engine)
            self.assertNotEqual(first, new_helper)

    def test_producing_compile_classpath_never_enters_candidate_runtime(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            self.case(root / "cases/one")
            self.case(root / "cases/two")
            for name, endpoint in [("one", "endpoint-one"), ("two", "endpoint-two")]:
                path = root / "cases" / name / "manifest.json"
                manifest = json.loads(path.read_text())
                manifest["nexus_endpoint"] = endpoint
                path.write_text(json.dumps(manifest))
            runtime = root / "runtime.txt"
            compiler = root / "compiler.txt"
            runtime.write_text("candidate.jar")
            compiler.write_text("producing.jar")
            args = argparse.Namespace(
                directory=root / "cases", classpath=runtime, compile_classpath=compiler,
                work=root / "work", repository=root, java="java", javac="javac",
                target="127.0.0.1:7333", require_sdk_version="9.9.0")

            def extract(repository, revision, destination):
                tests = destination / "tests"
                (tests / "example").mkdir(parents=True)
                (tests / "example/Test.java").write_text("original committed source")
                return [tests]

            def output(command, **kwargs):
                return "Replay SDK: 1.0.0\n" if command[-1] == "--identity" else "tool version\n"

            origins = {
                "io/temporal/client/WorkflowClient.class": "file:/candidate.jar",
                "io/temporal/serviceclient/Version.class": "file:/service.jar",
            }
            with patch.object(corpus, "classpath_manifest", return_value={"sdk_origins": origins}), \
                    patch.object(corpus, "extract", side_effect=extract) as extractions, \
                    patch.object(corpus.subprocess, "check_output", side_effect=output), \
                    patch.object(corpus, "run") as commands:
                self.assertFalse(corpus.replay(args))
            self.assertEqual(extractions.call_count, 1)
            compile_command = commands.call_args_list[0].args
            replay_command = commands.call_args_list[1].args
            self.assertEqual(compile_command[compile_command.index("-cp") + 1], "producing.jar")
            self.assertTrue(replay_command[replay_command.index("-cp") + 1].endswith("candidate.jar"))
            self.assertNotIn("producing.jar", replay_command[replay_command.index("-cp") + 1])
            report = json.loads((args.work / "report.json").read_text())
            self.assertEqual(report["groups"], 2)
            self.assertEqual(report["validated_groups"][0]["compile_sdk_version"], "1.0.0")
            self.assertEqual(report["runtime_sdk_version_required"], "9.9.0")

    def test_extract_preserves_committed_replay_configuration(self):
        archive_bytes = io.BytesIO()
        with tarfile.open(fileobj=archive_bytes, mode="w") as archive:
            for name, data in {
                corpus.SUPPORT + "/history/ReplaySessions.java": b"historical replay configuration",
                corpus.SUPPORT + "/history/HistoryCollector.java": b"old collection plumbing",
                corpus.TESTS + "/java/example/Test.java": b"original workflow source",
                "temporal-kotlin/src/test/kotlin/example/KotlinTest.kt": b"original Kotlin source",
                "temporal-testing/src/test/java/example/JupiterTest.java": b"original Jupiter source",
                "temporal-sdk/src/virtualThreadTests/java/example/VirtualTest.java": b"original virtual-thread source",
                "temporal-sdk/src/jackson3Tests/java/example/ConverterTest.java": b"original Jackson3 source",
                "contrib/models/src/test/java/example/ContributedTest.java": b"original contributed source",
            }.items():
                entry = tarfile.TarInfo(name)
                entry.size = len(data)
                archive.addfile(entry, io.BytesIO(data))
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            listing = (
                corpus.TESTS + "/java/example/Test.java\n"
                "temporal-kotlin/src/test/kotlin/example/KotlinTest.kt\n"
                "temporal-testing/src/test/java/example/JupiterTest.java\n"
                "temporal-sdk/src/virtualThreadTests/java/example/VirtualTest.java\n"
                "temporal-sdk/src/jackson3Tests/java/example/ConverterTest.java\n"
                "contrib/models/src/test/java/example/ContributedTest.java\n"
            ).encode()
            with patch.object(corpus, "git", side_effect=[listing, archive_bytes.getvalue()]) as commands:
                sourcepath = corpus.extract(root, "a" * 40, root / "extracted")
            self.assertIn("temporal-sdk/src/virtualThreadTests", commands.call_args_list[1].args)
            self.assertIn("temporal-sdk/src/jackson3Tests", commands.call_args_list[1].args)
            history = sourcepath[1] / "io/temporal/testing/internal/history"
            self.assertEqual((history / "ReplaySessions.java").read_bytes(),
                             b"historical replay configuration")
            self.assertFalse((history / "HistoryCollector.java").exists())
            self.assertEqual((sourcepath[0] / "example/Test.java").read_bytes(),
                             b"original workflow source")
            self.assertEqual(
                corpus.factory_source(sourcepath, "example.KotlinTest$Factory", "kotlin").read_bytes(),
                b"original Kotlin source")
            self.assertEqual(
                corpus.factory_source(sourcepath, "example.JupiterTest$Factory", "java").read_bytes(),
                b"original Jupiter source")
            self.assertEqual(
                corpus.factory_source(sourcepath, "example.VirtualTest$Factory", "java").read_bytes(),
                b"original virtual-thread source")
            self.assertEqual(
                corpus.factory_source(sourcepath, "example.ContributedTest$Factory", "java").read_bytes(),
                b"original contributed source")

    def test_kotlin_reproduction_requires_exact_producing_compiler(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            args = argparse.Namespace(java="producing-java", kotlin_compiler_classpath=None)
            with self.assertRaisesRegex(ValueError, "producing compiler"):
                corpus.kotlin_compiler(args, "1.9.24")
            compiler = root / "compiler.jar"
            compiler.write_bytes(b"compiler tool fixture")
            classpath = root / "compiler.txt"
            classpath.write_text(str(compiler))
            args.kotlin_compiler_classpath = classpath
            with patch.object(corpus.subprocess, "check_output", return_value="info: kotlinc-jvm 1.8.0\n"):
                with self.assertRaisesRegex(ValueError, "compiler mismatch"):
                    corpus.kotlin_compiler(args, "1.9.24")
            with patch.object(corpus.subprocess, "check_output", return_value="info: kotlinc-jvm 1.9.24\n"):
                command, provenance = corpus.kotlin_compiler(args, "1.9.24")
            self.assertEqual(command[0], "producing-java")
            self.assertEqual(provenance["dependencies"][0]["sha256"],
                             hashlib.sha256(compiler.read_bytes()).hexdigest())

    def case(self, directory, version="1.0.0", revision="a" * 40, test="original"):
        directory.mkdir(parents=True)
        history = b'{"events":[{"eventTime":"now","taskId":12,"eventId":1}]}'
        protobuf = b"original protobuf payload bytes"
        manifest = {
            "schema_version": 1, "sdk": "java", "sdk_version": version,
            "source_revision": revision, "replay_factory": "example.Test$Factory",
            "test_id": test, "workflow_environment": "local",
            "namespace": "UnitTest",
            "replay_environment": {"USE_EXTERNAL_SERVICE": "true", "USE_DOCKER_SERVICE": "true",
                                   "USE_VIRTUAL_THREADS": "false"},
            "history_sha256": hashlib.sha256(history).hexdigest(),
            "history_protobuf_sha256": hashlib.sha256(protobuf).hexdigest(),
            "contains_unknown_fields": False,
        }
        (directory / "history.json").write_bytes(history)
        (directory / "history.pb").write_bytes(protobuf)
        (directory / "manifest.json").write_text(json.dumps(manifest))

    def test_checksums_and_immutable_revisions(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            self.case(root / "case")
            self.assertEqual(len(corpus.cases(root)), 1)
            (root / "case/history.pb").write_bytes(b"modified")
            with self.assertRaisesRegex(ValueError, "Protobuf history checksum"):
                corpus.cases(root)

    def test_publication_ignores_release_revision_and_test_identity(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            self.case(root / "baseline/one")
            self.case(root / "fresh/two", version="2.0.0", revision="b" * 40, test="renamed")
            args = argparse.Namespace(
                directory=root / "fresh", against=root / "baseline", repository=root,
                output=root / "plan.json")
            with patch.object(corpus, "source_fingerprint", return_value="same-source-dependencies"):
                corpus.dedup(args)
            plan = json.loads(args.output.read_text())
            self.assertEqual(plan["decisions"][0]["decision"], "duplicate")
            self.assertTrue((root / "fresh/two/history.json").is_file())

    def test_uncertain_comparisons_retain_and_report(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            self.case(root / "fresh/one")
            args = argparse.Namespace(
                directory=root / "fresh", against=None, repository=root, output=root / "plan.json")
            with patch.object(corpus, "source_fingerprint", side_effect=ValueError("missing source")):
                corpus.dedup(args)
            decision = json.loads(args.output.read_text())["decisions"][0]
            self.assertEqual(decision["decision"], "keep")
            self.assertEqual(decision["unresolved"], "missing source")

    def test_publication_keeps_distinct_namespace_configuration(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            self.case(root / "baseline/one")
            self.case(root / "fresh/two")
            path = root / "fresh/two/manifest.json"
            manifest = json.loads(path.read_text())
            manifest["namespace"] = "different"
            path.write_text(json.dumps(manifest))
            args = argparse.Namespace(
                directory=root / "fresh", against=root / "baseline", repository=root,
                output=root / "plan.json")
            with patch.object(corpus, "source_fingerprint", return_value="same-dependencies"):
                corpus.dedup(args)
            self.assertEqual(json.loads(args.output.read_text())["decisions"][0]["decision"], "keep")

    def test_nexus_endpoint_is_validated_and_not_deduplicated_away(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            self.case(root / "baseline/one")
            self.case(root / "fresh/two")
            path = root / "fresh/two/manifest.json"
            manifest = json.loads(path.read_text())
            manifest["nexus_endpoint"] = ""
            path.write_text(json.dumps(manifest))
            with self.assertRaisesRegex(ValueError, "Invalid recorded Nexus endpoint"):
                corpus.cases(root / "fresh")
            manifest["nexus_endpoint"] = "recorded-endpoint"
            path.write_text(json.dumps(manifest))
            args = argparse.Namespace(
                directory=root / "fresh", against=root / "baseline", repository=root,
                output=root / "plan.json")
            with patch.object(corpus, "source_fingerprint", return_value="same-dependencies"):
                corpus.dedup(args)
            self.assertEqual(json.loads(args.output.read_text())["decisions"][0]["decision"], "keep")

    def test_history_normalization_preserves_application_and_control_data(self):
        history = {"events": [{
            "eventTime": "time", "taskId": 42, "eventId": 1, "identity": "worker",
            "payloads": [{"identity": "application", "eventTime": "application"}],
            "unknown": {"events": [{"eventTime": "application", "taskId": "application"}]},
            "markerRecordedEventAttributes": {"details": {"patch": {"data": "a"}}},
            "workflowTaskCompletedEventAttributes": {"sdkMetadata": {"langUsedFlags": [3, 2]}},
        }]}
        normalized = corpus.structure(history)["events"][0]
        self.assertNotIn("eventTime", normalized)
        self.assertNotIn("taskId", normalized)
        self.assertEqual(normalized["payloads"], history["events"][0]["payloads"])
        self.assertEqual(normalized["markerRecordedEventAttributes"],
                         history["events"][0]["markerRecordedEventAttributes"])
        self.assertEqual(normalized["identity"], "worker")
        self.assertEqual(normalized["unknown"], history["events"][0]["unknown"])


if __name__ == "__main__":
    unittest.main()
