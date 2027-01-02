import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

import history_replay


class ShardReplayTest(unittest.TestCase):
    def selected(self, count=12):
        return [(Path("/case") / str(i), {
            "source_revision": "a" * 40, "replay_language": "java",
            "replay_factory": "example.Factory" + str(i),
            "replay_environment": {"USE_EXTERNAL_SERVICE": "true",
                                   "USE_DOCKER_SERVICE": "false", "USE_VIRTUAL_THREADS": "false"},
        }) for i in range(count)]

    def test_profiles_and_process_global_factories_do_not_share_processes(self):
        selected = self.selected()
        selected[0][1]["replay_factory"] = next(iter(history_replay.PROCESS_GLOBAL_FACTORIES))
        selected[1][1]["replay_environment"]["USE_VIRTUAL_THREADS"] = "true"
        units = {("a" * 40, "java", None): [Path("/shared/unit")]}
        plans = history_replay.plan_shards(selected, units, 3, 0, 60)
        seen = []
        for plan in plans:
            for group in plan["groups"]:
                self.assertEqual(plan["environment"], group["environment"])
                self.assertEqual(["/shared/unit"], group["applicationPaths"])
                seen.extend(group["cases"])
                if group["factory"] in history_replay.PROCESS_GLOBAL_FACTORIES:
                    self.assertEqual(1, len(plan["groups"]))
                    self.assertIn("process_isolation_reason", plan)
        self.assertEqual(sorted(str(path) for path, _ in selected), sorted(seen))

    def test_seed_and_shard_count_change_layout_without_losing_cases(self):
        selected = self.selected()
        units = {("a" * 40, "java", None): [Path("/shared/unit")]}
        first = history_replay.plan_shards(selected, units, 4, 0, 60)
        second = history_replay.plan_shards(selected, units, 3, 91, 60)
        self.assertNotEqual(first, second)
        flatten = lambda plans: sorted(case for plan in plans for group in plan["groups"] for case in group["cases"])
        self.assertEqual(flatten(first), flatten(second))

    def test_missing_and_duplicate_outcomes_fail_closed(self):
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / "shard.log"
            log.write_text('RESULT {"case": "/one", "status": "pass"}\n')
            result = history_replay.shard_results(["/one", "/two"], log, "group timeout")
            self.assertEqual(["pass", "not_reported"], [row["status"] for row in result])
            self.assertEqual("group timeout", result[1]["error"])
            log.write_text(log.read_text() * 2)
            with self.assertRaisesRegex(ValueError, "duplicate"):
                history_replay.shard_results(["/one", "/two"], log, None)
            log.write_text('RESULT {"case": "/unplanned", "status": "pass"}\n')
            with self.assertRaisesRegex(ValueError, "Unexpected"):
                history_replay.shard_results(["/one"], log, None)
            log.write_text('GROUP_START ["/one"]\nGROUP_FAILURE ["/one"]: group deadline\n')
            outcomes = history_replay.shard_results(["/one", "/two"], log, "Shard exited 2")
            self.assertEqual("group_failure", outcomes[0]["status"])
            self.assertEqual("group deadline", outcomes[0]["error"])
            self.assertEqual("not_reported", outcomes[1]["status"])

    def test_timeout_termination_is_limited_to_owned_process(self):
        processes = history_replay.Processes()
        child = processes.launch([sys.executable, "-c", "import threading;threading.Event().wait()"],
                                 stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            with self.assertRaises(subprocess.TimeoutExpired):
                child.wait(timeout=0.05)
            processes.stop()
            self.assertIsNotNone(child.poll())
            with self.assertRaisesRegex(RuntimeError, "canceled"):
                processes.launch([sys.executable, "-c", "pass"])
        finally:
            processes.stop()


if __name__ == "__main__":
    unittest.main()
