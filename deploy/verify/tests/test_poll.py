import ast
import sys
import unittest
from pathlib import Path

from stackcheck.poll import ConditionBroken, WaitTimeout, holds_for, wait_until

PACKAGE = Path(__file__).resolve().parents[1] / "stackcheck"
TESTS = Path(__file__).resolve().parent


class WaitUntilTest(unittest.TestCase):
    def test_returns_the_first_value_that_meets_the_condition(self):
        values = iter([None, "starting", "healthy"])

        value = wait_until("health", lambda: next(values), 5, until=lambda v: v == "healthy", interval_seconds=0.01)

        self.assertEqual(value, "healthy")

    def test_times_out_with_the_last_value_seen(self):
        with self.assertRaises(WaitTimeout) as raised:
            wait_until("the record to be dispatched", lambda: "PENDING", 0.05, until=lambda v: v == "DISPATCHED",
                       interval_seconds=0.01)

        self.assertEqual(raised.exception.last_value, "PENDING")
        self.assertIn("the record to be dispatched", str(raised.exception))
        self.assertIn("'PENDING'", str(raised.exception))

    def test_observes_at_least_once_even_with_no_time_left(self):
        calls = []

        value = wait_until("anything", lambda: calls.append(1) or True, 0)

        self.assertTrue(value)
        self.assertEqual(len(calls), 1)


class HoldsForTest(unittest.TestCase):
    def test_counts_observations_while_the_state_holds(self):
        observations = holds_for("PENDING", lambda: "PENDING", 0.05, condition=lambda v: v == "PENDING",
                                 interval_seconds=0.01)

        self.assertGreaterEqual(observations, 2)

    def test_fails_at_the_first_observation_that_breaks_the_state(self):
        values = iter(["PENDING", "PENDING", "DISPATCHED"])

        with self.assertRaises(ConditionBroken) as raised:
            holds_for("PENDING", lambda: next(values), 5, condition=lambda v: v == "PENDING", interval_seconds=0.01)

        self.assertEqual(raised.exception.value, "DISPATCHED")


class NoSleepOutsidePollTest(unittest.TestCase):
    def test_only_poll_py_calls_time_sleep(self):
        offenders = []
        for path in sorted(PACKAGE.glob("*.py")):
            if path.name == "poll.py":
                continue
            for node in ast.walk(ast.parse(path.read_text(encoding="utf-8"))):
                if isinstance(node, ast.Attribute) and node.attr == "sleep":
                    offenders.append(path.name)
                if isinstance(node, ast.ImportFrom) and any(alias.name == "sleep" for alias in node.names):
                    offenders.append(path.name)

        self.assertEqual(offenders, [], "wait with poll.wait_until or poll.holds_for instead")


class MinimumPythonTest(unittest.TestCase):
    def test_every_module_and_test_parses_as_python_3_10(self):
        # The package, the CLI and these tests. ast checks the grammar only: CI runs the tests on Python 3.10 itself.
        files = sorted(PACKAGE.glob("*.py")) + sorted(PACKAGE.parent.glob("*.py")) + sorted(TESTS.glob("*.py"))

        for path in files:
            with self.subTest(path.name):
                ast.parse(path.read_text(encoding="utf-8"), feature_version=(3, 10))

    def test_runs_on_the_supported_versions_only(self):
        self.assertGreaterEqual(sys.version_info[:2], (3, 10))


if __name__ == "__main__":
    unittest.main()
