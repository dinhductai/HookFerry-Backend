"""One run from start to end: preflight, build, start, the check phases, the log scan, cleanup and the ownership checks.

Cleanup runs whatever happens once anything was created: after failed checks, a timeout, Ctrl+C or SIGTERM.
"""

import json
import os
import signal
import subprocess
import tempfile
from pathlib import Path
from typing import Optional

from . import (checks_auth, checks_crash, checks_dashboard_tokens, checks_discovery, checks_edge, checks_flow,
               checks_infra, checks_login, checks_management, checks_observability, checks_outages,
               checks_persistence, checks_privacy, checks_retries, checks_ssrf, checks_tokens)
from .context import Abort, Context
from .docker import Docker, DockerError, SecretInArgument
from .pins import check_pins, read_frontend_revision
from .poll import ConditionBroken, WaitTimeout
from .preflight import run_preflight
from .report import Report
from .run import (
    LABEL, LockHeld, RunLock, Stack, acquire_locks, cleanup, compare_snapshots, image_ref, image_variables,
    list_resources, lock_paths, locks_of_run, new_run_id, override_document, owned_resources, release_locks,
    remove_local_state, snapshot,
)
from .secret_values import Redactor, generate_marker, generate_secrets, write_env_file
from .settings import Settings

EXIT_PASSED, EXIT_FAILED, EXIT_REFUSED, EXIT_ENVIRONMENT = 0, 1, 2, 3
BACKEND_SERVICES = ("management-service", "ingestion-service", "delivery-service", "bff-service", "keycloak",
                    "discovery-server")
# HookFerry-Frontend's images, built from its pinned revision: the run's image name and the app's folder in apps/.
FRONTEND_APPS = {"shell": "shell", "operations": "operations", "management-ui": "management"}
START_TIMEOUT_SECONDS = 300
FAILURES = (WaitTimeout, ConditionBroken, Abort, DockerError, SecretInArgument)


class Verification:
    def __init__(self, repo_root: Path, frontend: Path, settings: Settings, phases: list[str], keep: bool,
                 any_frontend_revision: bool):
        self.repo_root, self.frontend, self.settings = repo_root, frontend, settings
        self.phases, self.keep, self.any_frontend_revision = phases, keep, any_frontend_revision
        self.run_id = new_run_id()
        self.run_lock = RunLock(self.run_id)
        secrets = generate_secrets()
        markers = {"QUERY_MARKER": generate_marker("q"), "BODY_MARKER": generate_marker("b"),
                   **{name: generate_marker("p") for name in checks_privacy.MARKER_NAMES}}
        self.redactor = Redactor(secrets, markers)
        self.report = Report(self.redactor.redact)
        self.docker = Docker(self.redactor.contains_any, self.redactor.redact)
        self.values = {
            **settings.compose_variables(),
            "HOOKFERRY_DELIVERY_RETRY_DELAYS": checks_retries.RETRY_DELAYS,
            **image_variables(self.run_id),
            "RABBITMQ_DEFAULT_USER": "hookferry-verify",
            "RABBITMQ_DEFAULT_VHOST": "hookferry",
            # The privacy phase (M1-7) checks that Delivery masks a header an administrator lists.
            "HOOKFERRY_MASKED_HEADERS": checks_privacy.LISTED_HEADER,
            **secrets,
        }
        self.locks = lock_paths(settings)
        self.state_dir: Optional[Path] = None
        self.stack: Optional[Stack] = None
        self.ctx: Optional[Context] = None
        self.before: Optional[dict] = None
        self.compose_digests: dict[str, str] = {}
        self.pinned: set[str] = set()
        self.logs_scanned = False

    # ----------------------------------------------------------------------------------------------------------------

    def run(self) -> int:
        if os.environ.get("GITHUB_ACTIONS") == "true":
            for command in self.redactor.github_mask_commands():
                print(command, flush=True)  # GitHub's runner hides these lines and every later occurrence
        self.report.section(f"run {self.run_id}: project hookferry-verify-{self.run_id}, ports "
                            f"{self.settings.port_base}-{self.settings.port_base + len(self.settings.ports) - 1}, edge subnet {self.settings.edge_subnet}")
        self.report.info(f"after a crash: python deploy/verify/verify_stack.py cleanup --run-id {self.run_id}")
        refused = self._check_sources()
        if refused is not None:
            return self._finish(refused)
        if not self.run_lock.acquire():
            self.report.fail("P5", f"no other process works on run {self.run_id}", self.run_lock.path.name)
            return self._finish(EXIT_REFUSED)
        try:
            return self._run_holding_the_run_lock()
        finally:
            self.run_lock.release()

    def _run_holding_the_run_lock(self) -> int:
        try:
            acquire_locks(self.locks, self.run_id)
        except LockHeld as held:
            self.report.fail("P5", "no other run holds these ports or this subnet", str(held))
            return self._finish(EXIT_REFUSED)

        created = False
        try:
            outcome = run_preflight(self.report, self.docker, self.settings, self.run_id)
            if not outcome.ok:
                return self._finish(EXIT_ENVIRONMENT if not outcome.environment_ok else EXIT_REFUSED)
            self.before = snapshot(list_resources(self.docker), self.run_id)
            created = True
            self._create_and_check()
        except KeyboardInterrupt:
            self.report.fail("RUN", "the run was interrupted", "cleaning up what it created")
        except FAILURES as error:
            self.report.fail("RUN", "the run stopped", str(error))
        except Exception as error:  # a bug: reported through the redactor, never as a raw traceback
            self.report.fail("RUN", "the run stopped on an unexpected error", f"{type(error).__name__}: {error}")
        finally:
            if not created:
                release_locks(self.locks, self.run_id)
            elif self.keep:
                self._scan_logs()
                self.report.info(f"kept for inspection; remove it with: python deploy/verify/verify_stack.py cleanup "
                                 f"--run-id {self.run_id}")
            else:
                self._cleanup_and_verify()
        return self._finish(EXIT_FAILED if self.report.failed else EXIT_PASSED)

    def write_evidence(self, directory: Path, metadata: dict) -> bool:
        """Writes the redacted results and checks the files hold no generated value (X3)."""
        paths = self.report.write_evidence(directory, metadata)
        leaked = [path.name for path in paths if self.redactor.contains_any(path.read_text(encoding="utf-8"))]
        for path in paths:
            if path.name in leaked:
                path.unlink()
            else:
                print(f"evidence: {path}")
        if leaked:
            print(f"FAIL X3 evidence files hold a generated value and were deleted: {leaked}")
        return not leaked

    # ----------------------------------------------------------------------------------------------------------------

    def _check_sources(self) -> Optional[int]:
        """The pins and the frontend revision, before anything is created."""
        pins, problems = check_pins(self.repo_root, self.frontend)
        self.compose_digests = {pin.name: pin.digest for pin in pins if pin.file.startswith("deploy/")}
        self.pinned = {pin.digest for pin in pins}
        self.report.check("B2", f"{len(pins)} image references are pinned and consistent", not problems,
                          [f"{p.file}: {p.message}" for p in problems])
        if problems:
            return EXIT_REFUSED
        expected = read_frontend_revision(self.repo_root)
        actual = _git(self.frontend, "rev-parse", "HEAD")
        dirty = _git(self.frontend, "status", "--porcelain", "--untracked-files=no")
        ok = actual == expected and not dirty
        if not ok and self.any_frontend_revision:
            self.report.skip("B1", f"the frontend checkout is at the pinned revision {expected[:12]}",
                             f"--any-frontend-revision: using {actual[:12]}{' with changes' if dirty else ''}")
            return None
        self.report.check("B1", f"the frontend checkout is at the pinned revision {expected[:12]}, without changes", ok,
                          f"checkout {actual[:12]}{', changed files' if dirty else ''}")
        return None if ok else EXIT_REFUSED

    def _create_and_check(self) -> None:
        self.state_dir = Path(tempfile.mkdtemp(prefix=f"hookferry-verify-{self.run_id}-"))
        env_file = write_env_file(self.state_dir, self.values)
        self.stack = Stack(self.docker, self.repo_root, self.run_id, env_file, self.state_dir / "override.yml")
        self.ctx = Context(self.report, self.docker, self.stack, self.settings, self.run_id, self.values, self.redactor,
                           self.repo_root, self.frontend, self.compose_digests)
        try:
            services = self.stack.services(with_override=False, all_profiles=True)
            self.stack.override_file.write_text(json.dumps(override_document(self.run_id, services, BACKEND_SERVICES)),
                                                encoding="utf-8")
            built = self._build()
            self._start()
        except FAILURES as error:
            self.report.fail("B1", "the images build and the stack starts", str(error))
            self._scan_logs()
            return
        checks_infra.check_env_file(self.ctx, env_file)
        if "auth" not in self.phases:
            # The services' syncs need their service accounts' secrets in Keycloak (M1-4): install.sh sets them.
            checks_auth.install(self.ctx)

        phases = {
            "infra": lambda: self._infra(built),
            "auth": lambda: (checks_auth.run_auth_checks(self.ctx),
                             checks_login.run_login_checks(self.ctx, self.state_dir),
                             checks_tokens.run_token_checks(self.ctx),
                             checks_dashboard_tokens.run_dashboard_token_checks(self.ctx)),
            "flow": lambda: checks_flow.run_flow_checks(self.ctx),
            "edge": lambda: checks_edge.run_edge_checks(self.ctx),
            "outages": lambda: checks_outages.run_outage_checks(self.ctx),
            "retries": lambda: checks_retries.run_retry_checks(self.ctx),
            "management": lambda: checks_management.run_management_checks(self.ctx),
            "ssrf": lambda: checks_ssrf.run_ssrf_checks(self.ctx, self.state_dir),
            "privacy": lambda: checks_privacy.run_privacy_checks(self.ctx),
            "persistence": lambda: checks_persistence.check_persistence(self.ctx),
            "observability": lambda: checks_observability.run_observability_checks(self.ctx),
            "discovery": lambda: checks_discovery.run_discovery_checks(self.ctx, self.state_dir),
            "crash": lambda: checks_crash.run_crash_checks(self.ctx),
        }
        aborted = None
        for name in self.phases:
            if aborted:
                self.report.skip(name.upper(), f"phase {name}", f"phase {aborted} could not finish")
                continue
            self.report.section(f"phase {name}")
            try:
                phases[name]()
            except FAILURES as error:
                self.report.fail(name.upper(), f"phase {name} stopped", str(error))
                aborted = name
        self._scan_logs()

    def _infra(self, built: dict[str, str]) -> None:
        ctx = self.ctx
        checks_infra.check_images(ctx, built)
        checks_infra.check_containers(ctx)
        checks_infra.check_init_script(ctx)
        checks_infra.check_databases(ctx)
        checks_infra.check_isolation(ctx)
        checks_infra.check_connections(ctx)
        checks_infra.check_rabbitmq(ctx)
        checks_infra.check_broker_users(ctx)
        checks_infra.check_destination(ctx)
        checks_infra.check_ready(ctx)
        checks_infra.check_new_volume_brokers(ctx)

    def _build(self) -> dict[str, str]:
        self.report.section("build the images")
        built = {}
        for app, folder in FRONTEND_APPS.items():
            ref = image_ref(app, self.run_id)
            self.docker.run(["build", "--label", f"{LABEL}={self.run_id}", "--tag", ref, "--file",
                             str(self.frontend / "apps" / folder / "Dockerfile"), str(self.frontend)],
                            timeout_seconds=1200)
            built[app] = ref
        self.stack.compose("build", *BACKEND_SERVICES, timeout_seconds=1800)
        for service in BACKEND_SERVICES:
            built[service.split("-")[0]] = image_ref(service.split("-")[0], self.run_id)
        for app, ref in built.items():
            labels = self.docker.json("image", "inspect", "--format", "{{json .Config.Labels}}", ref) or {}
            self.report.check("B1", f"{ref} built, labelled with the run", labels.get(LABEL) == self.run_id)
        return built

    def _start(self) -> None:
        self.report.section("start the stack")
        self.stack.compose("up", "-d", "--no-build", "--wait", "--wait-timeout", str(START_TIMEOUT_SECONDS),
                           timeout_seconds=START_TIMEOUT_SECONDS + 120)

    def _scan_logs(self) -> None:
        """Once, before cleanup removes the containers and their logs. A scan that raises fails X2; one cut short by
        Ctrl+C is run again by cleanup, and a stack whose scan never completed fails the run in _finish."""
        if self.logs_scanned or self.ctx is None:
            return
        try:
            checks_infra.check_logs(self.ctx)
        except Exception as error:  # FAILURES, or a bug: either way the scan is incomplete
            self.report.fail("X2", "every container's log was read and scanned", f"{type(error).__name__}: {error}")
        self.logs_scanned = True

    def _cleanup_and_verify(self) -> None:
        self.report.section("clean up")
        # A second Ctrl+C, or the SIGTERM a cancelled CI step sends after its SIGINT, must not cut cleanup short.
        stop_signals = [signal.SIGINT] + ([signal.SIGTERM] if os.name == "posix" else [])
        previous = {number: signal.signal(number, signal.SIG_IGN) for number in stop_signals}
        try:
            self._scan_logs()  # when the run was interrupted before its own scan
            self._remove_and_compare()
        except FAILURES as error:
            self.report.fail("O2", "cleanup could not finish", f"{error}; retry with: python "
                             f"deploy/verify/verify_stack.py cleanup --run-id {self.run_id}")
        finally:
            for number, handler in previous.items():
                signal.signal(number, handler)

    def _remove_and_compare(self) -> None:
        result = cleanup(self.docker, self.run_lock, self.stack)
        remove_local_state(self.run_lock, [self.state_dir] if self.state_dir else [])
        left = [f"{kind[:-1]} {r.get('name') or r.get('tags')}"
                for kind, items in owned_resources(list_resources(self.docker), self.run_id).items() for r in items]
        self.report.check("O2", f"nothing of the run is left ({len(result.removed)} resources removed)",
                          not left and not result.failures, result.failures + left)
        gone = (self.state_dir is None or not self.state_dir.exists()) and not locks_of_run(self.run_id)
        self.report.check("O3", "the temporary env directory and the run's locks are gone", gone)
        difference = compare_snapshots(self.before, snapshot(list_resources(self.docker), self.run_id), self.pinned)
        self.report.check("O1", "every container, volume, network and image the run did not create is unchanged, "
                                "and nothing else was added", not difference.changed and not difference.added,
                          difference.changed + difference.added)
        if difference.pulled:
            self.report.info(f"OBSERVE pinned base images pulled during the run, kept like the build cache: "
                             f"{difference.pulled}")
        if difference.other_runs:
            self.report.info(f"OBSERVE another verification run created or removed its own resources meanwhile: "
                             f"{difference.other_runs}")

    def _finish(self, status: int) -> int:
        if self.ctx is not None and not self.logs_scanned:
            self.report.fail("X2", "every container's log was read and scanned before cleanup", "the scan never completed")
        leaked = sum(1 for line in self.report.lines if self.redactor.contains_any(line))
        self.report.check("X3", "the script's own output holds no generated value", leaked == 0, f"{leaked} lines")
        self.report.summary()
        if status in (EXIT_REFUSED, EXIT_ENVIRONMENT):
            return status
        return EXIT_FAILED if self.report.failed else EXIT_PASSED


def _git(directory: Path, *args: str) -> str:
    return subprocess.run(["git", "-C", str(directory), *args], capture_output=True, text=True).stdout.strip()
