import unittest
from types import SimpleNamespace
from unittest import mock

from stackcheck import checks_discovery
from stackcheck.poll import WaitTimeout


class FakeAdmin:
    """Answers from a script: the container that serves each call, or None for a 500. The last entry repeats."""

    def __init__(self, script):
        self.script = list(script)
        self.served = {"m1": 0.0, "m2": 0.0}

    def send(self, method, path):
        target = self.script.pop(0) if len(self.script) > 2 else self._alternate()
        if target is None:
            return SimpleNamespace(status=500)
        self.served[target] += 1
        return SimpleNamespace(status=200)

    def _alternate(self):
        self.script.reverse()
        return self.script[0]


class SpreadTest(unittest.TestCase):
    def spread(self, script, timeout=5):
        admin = FakeAdmin(script)
        checks = {}
        report = SimpleNamespace(check=lambda key, name, passed, detail: checks.update({key: passed}))
        reads = {"n": 0}

        def served(ctx, container):
            reads["n"] += 1
            return {"admin": admin.served[container], "internal": float(reads["n"])}

        with mock.patch.object(checks_discovery, "_management_containers", return_value=["m1", "m2"]), \
                mock.patch.object(checks_discovery, "_served", side_effect=served), \
                mock.patch.object(checks_discovery, "ROUTING_SECONDS", timeout), \
                mock.patch("stackcheck.poll.time.sleep"):
            checks_discovery.spread(SimpleNamespace(report=report), admin)
        return checks

    def test_waits_until_the_bff_knows_both_instances(self):
        # The BFF first knows no instance, then only one, then both.
        self.assertTrue(self.spread([None] * 4 + ["m1"] * 4 + ["m1", "m2"])["Y2"])

    def test_an_error_after_the_wait_still_fails(self):
        self.assertFalse(self.spread(["m1", "m2"] * 2 + [None] + ["m1", "m2"])["Y2"])

    def test_a_bff_that_never_reaches_both_instances_times_out(self):
        with self.assertRaises(WaitTimeout):
            self.spread(["m1", "m1"], timeout=0)


if __name__ == "__main__":
    unittest.main()
