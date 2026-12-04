import io
import unittest
from pathlib import Path
from unittest import mock

from stackcheck.checks_infra import check_logs, log_coverage_problems
from stackcheck.context import Context
from stackcheck.docker import Completed, Docker, DockerError
from stackcheck.report import FAIL, PASS, Report
from stackcheck.run import Stack
from stackcheck.secret_values import Redactor
from stackcheck.settings import Settings
from stackcheck.verification import EXIT_FAILED, Verification

RUN = "20261205t101500-3fa9c2"
REPO = Path(__file__).resolve().parents[3]
SECRET = "s3cret-value-for-the-test"


class FakeDocker:
    """Lists two project containers and answers 'docker logs' with the given results."""

    def __init__(self, logs):
        self.logs = logs  # container ID -> Completed

    def text(self, *args, **_):
        assert args[:2] == ("ps", "-a"), args
        return "\n".join(f"{container_id} {service}" for container_id, (service, _) in self.logs.items())

    def run(self, args, check=True, **_):
        assert args[0] == "logs" and not check, args
        return self.logs[args[1]][1]

    def describe_failure(self, args, result):
        return f"docker {args[0]} ... exited {result.returncode}: {result.stderr}"


class FakeStack:
    project = f"hookferry-verify-{RUN}"

    def __init__(self, services):
        self._services = services

    def services(self):
        return list(self._services)


def context(docker, services):
    redactor = Redactor({"POSTGRES_PASSWORD": SECRET})
    return Context(Report(redactor.redact, io.StringIO()), docker, FakeStack(services), Settings.parse(), RUN, {},
                   redactor, REPO, REPO, {})


def results(ctx, check_id="X2"):
    return [(r.status, r.name, r.detail) for r in ctx.report.results if r.check_id == check_id]


class CoverageTest(unittest.TestCase):
    def test_every_service_needs_a_log_that_was_read(self):
        collected = {"c1": ("postgres", ""), "c2": ("edge", "")}

        self.assertEqual(log_coverage_problems(["postgres", "edge"], collected, []), [])
        self.assertEqual(log_coverage_problems(["postgres", "edge", "shell"], collected, ["edge c3: exited 1"]),
                         ["edge c3: exited 1", "no log read for shell"])


class CheckLogsTest(unittest.TestCase):
    def test_passes_when_every_services_log_was_read_and_holds_nothing(self):
        ctx = context(FakeDocker({"c1": ("postgres", Completed(0, "ready", "")),
                                  "c2": ("edge", Completed(0, "{}", ""))}), ["postgres", "edge"])

        check_logs(ctx)

        self.assertEqual([status for status, _, _ in results(ctx)], [PASS, PASS])

    def test_a_log_docker_cannot_read_fails_x2_and_is_not_counted_as_clean(self):
        ctx = context(FakeDocker({"c1": ("postgres", Completed(0, "ready", "")),
                                  "c2": ("edge", Completed(1, "", "Error response from daemon: dead"))}),
                      ["postgres", "edge"])

        check_logs(ctx)

        coverage = results(ctx)[0]
        self.assertEqual(coverage[0], FAIL)
        self.assertIn("edge c2: docker logs ... exited 1", coverage[2])
        self.assertNotIn("c2", ctx.collected_logs)

    def test_a_service_without_any_container_fails_x2(self):
        ctx = context(FakeDocker({"c1": ("postgres", Completed(0, "ready", ""))}), ["postgres", "edge"])

        check_logs(ctx)

        self.assertEqual(results(ctx)[0][0], FAIL)
        self.assertIn("no log read for edge", results(ctx)[0][2])

    def test_a_secret_in_a_log_fails_x2_without_printing_it(self):
        ctx = context(FakeDocker({"c1": ("postgres", Completed(0, f"password={SECRET}", ""))}), ["postgres"])

        check_logs(ctx)

        self.assertEqual([status for status, _, _ in results(ctx)], [PASS, FAIL])
        self.assertNotIn(SECRET, "\n".join(ctx.report.lines))


class StackLogsTest(unittest.TestCase):
    def test_a_service_log_that_cannot_be_read_raises_instead_of_reading_as_empty(self):
        stack = Stack(Docker(lambda _: False, lambda text: text), REPO, RUN, Path("env"), Path("override.yml"))

        with mock.patch("stackcheck.docker.subprocess.run", return_value=Completed(1, b"", b"No such container")):
            with self.assertRaises(DockerError):
                stack.logs("edge")


class ScanBeforeCleanupTest(unittest.TestCase):
    """The run's own log scan: once, before cleanup removes the logs, and never silently skipped."""

    def setUp(self):
        self.verification = Verification(REPO, REPO, Settings.parse(), [], keep=False, any_frontend_revision=False)
        self.verification.report = Report(self.verification.redactor.redact, io.StringIO())
        self.verification.ctx = object()  # a stack was created

    def x2(self):
        return [(r.status, r.detail) for r in self.verification.report.results if r.check_id == "X2"]

    def test_a_scan_that_raises_fails_x2(self):
        with mock.patch("stackcheck.verification.checks_infra.check_logs", side_effect=RuntimeError("broken")):
            self.verification._scan_logs()

        self.assertEqual(self.x2(), [(FAIL, "RuntimeError: broken")])

    def test_a_scan_cut_short_by_ctrl_c_runs_again_before_cleanup(self):
        with mock.patch("stackcheck.verification.checks_infra.check_logs", side_effect=[KeyboardInterrupt, None]) as scan:
            with self.assertRaises(KeyboardInterrupt):
                self.verification._scan_logs()
            self.assertFalse(self.verification.logs_scanned)

            self.verification._scan_logs()
            self.verification._scan_logs()

        self.assertEqual(scan.call_count, 2)
        self.assertTrue(self.verification.logs_scanned)

    def test_a_run_whose_stack_was_never_scanned_fails(self):
        status = self.verification._finish(0)

        self.assertEqual(status, EXIT_FAILED)
        self.assertIn((FAIL, "the scan never completed"), self.x2())


if __name__ == "__main__":
    unittest.main()
