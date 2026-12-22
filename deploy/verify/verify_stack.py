#!/usr/bin/env python3
"""Verifies the HookFerry stack in a disposable Compose project, then removes only what it created.

  verify_stack.py pins [--frontend PATH]
  verify_stack.py preflight [--port-base N] [--edge-subnet CIDR]
  verify_stack.py run --frontend PATH [--port-base N] [--edge-subnet CIDR] [--phases LIST] [--keep]
                      [--evidence DIR] [--any-frontend-revision]
  verify_stack.py cleanup --run-id ID

Exit codes: 0 every check passed, 1 a check failed, 2 refused before changing anything (preflight, or cleanup of a
run that is still running), 3 environment error.
Python 3.10 or later, standard library only. docs/walking-skeleton.md describes what each check proves.
"""

import argparse
import os
import platform
import signal
import subprocess
import sys
from pathlib import Path

MINIMUM_PYTHON = (3, 10)
EXIT_PASSED, EXIT_FAILED, EXIT_REFUSED, EXIT_ENVIRONMENT = 0, 1, 2, 3
PHASES = ("infra", "auth", "flow", "edge", "outages", "retries", "management", "ssrf", "privacy", "persistence",
          "observability", "discovery", "crash")
ON_REQUEST = {"crash"}  # minutes of load and crashes: a release check, not one for every pull request
REPO_ROOT = Path(__file__).resolve().parents[2]


def parse_arguments(argv):
    from stackcheck.settings import DEFAULT_EDGE_SUBNET, DEFAULT_PORT_BASE

    parser = argparse.ArgumentParser(prog="verify_stack.py", description=__doc__.split("\n\n")[0])
    commands = parser.add_subparsers(dest="command", required=True)
    pins = commands.add_parser("pins", help="check the image pins; needs no Docker")
    pins.add_argument("--frontend", type=Path, help="also check a HookFerry-Frontend checkout's Dockerfiles")
    for name in ("preflight", "run"):
        command = commands.add_parser(name, help="check, create nothing" if name == "preflight" else "build, start, "
                                      "check and remove a disposable stack")
        command.add_argument("--port-base", type=int, default=DEFAULT_PORT_BASE, help="nine ports from here (32100)")
        command.add_argument("--edge-subnet", default=DEFAULT_EDGE_SUBNET, help="a free /28 (172.31.252.0/28)")
    run = commands.choices["run"]
    run.add_argument("--frontend", type=Path, required=True, help="a HookFerry-Frontend checkout")
    run.add_argument("--phases", default=",".join(p for p in PHASES if p not in ON_REQUEST),
                     help=f"a subset of {','.join(PHASES)}, run in that order; {', '.join(ON_REQUEST)} only when named")
    run.add_argument("--keep", action="store_true", help="leave the stack running; print the cleanup command")
    run.add_argument("--evidence", type=Path, help="write the redacted results to this directory")
    run.add_argument("--any-frontend-revision", action="store_true",
                     help="accept a frontend checkout at another revision or with changes")
    cleanup = commands.add_parser("cleanup", help="remove what an earlier run left behind")
    cleanup.add_argument("--run-id", required=True)
    return parser.parse_args(argv)


def main(argv=None) -> int:
    if sys.version_info < MINIMUM_PYTHON:
        print(f"Python {MINIMUM_PYTHON[0]}.{MINIMUM_PYTHON[1]} or later is required, not {platform.python_version()}",
              file=sys.stderr)
        return EXIT_ENVIRONMENT
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    args = parse_arguments(argv)
    if args.command == "pins":
        return command_pins(args.frontend)
    if args.command == "cleanup":
        return command_cleanup(args.run_id)
    from stackcheck.settings import Settings, SettingsError

    try:
        settings = Settings.parse(args.port_base, args.edge_subnet)
    except SettingsError as error:
        print(error, file=sys.stderr)
        return EXIT_ENVIRONMENT
    if args.command == "preflight":
        return command_preflight(settings)
    return command_run(args, settings)


def plain_docker():
    from stackcheck.docker import Docker

    return Docker(contains_secret=lambda _: False, redact=lambda text: text)


def command_pins(frontend) -> int:
    from stackcheck.pins import check_pins, frontend_revision_problem
    from stackcheck.report import Report

    report = Report()
    pins, problems = check_pins(REPO_ROOT, frontend.resolve() if frontend else None)
    for problem in problems:
        report.fail("PIN", problem.file, problem.message)
    revision = frontend_revision_problem(REPO_ROOT)
    report.check("PIN", "deploy/verify/frontend-revision is a full commit SHA", revision is None, revision or "")
    report.check("PIN", f"{len(pins)} image references are pinned and consistent", not problems)
    report.summary()
    return EXIT_FAILED if report.failed else EXIT_PASSED


def command_preflight(settings) -> int:
    from stackcheck.preflight import run_preflight
    from stackcheck.report import Report
    from stackcheck.run import new_run_id

    report = Report()
    outcome = run_preflight(report, plain_docker(), settings, new_run_id())
    report.summary()
    if not outcome.environment_ok:
        return EXIT_ENVIRONMENT
    return EXIT_REFUSED if outcome.refusals else EXIT_PASSED


def command_cleanup(run_id: str) -> int:
    from stackcheck.preflight import require_local_endpoint
    from stackcheck.report import Report
    from stackcheck.run import RunLock, cleanup, list_resources, owned_resources, remove_local_state, validate_run_id

    try:
        validate_run_id(run_id)
    except ValueError as error:
        print(error, file=sys.stderr)
        return EXIT_ENVIRONMENT
    report = Report()
    run_lock = RunLock(run_id)
    if not run_lock.acquire():
        report.fail("O4", f"no process is still working on run {run_id}",
                    "it is still running, or another cleanup of it is; nothing was removed")
        report.summary()
        return EXIT_REFUSED
    try:
        docker = plain_docker()
        if not require_local_endpoint(report, docker):
            report.summary()
            return EXIT_ENVIRONMENT
        result = cleanup(docker, run_lock)
        removed = result.removed + remove_local_state(run_lock)
        for item in removed:
            report.info(f"removed {item}")
        left = [r for items in owned_resources(list_resources(docker), run_id).values() for r in items]
        report.check("O2", f"nothing of run {run_id} is left", not left and not result.failures,
                     result.failures + [str(r.get("name") or r.get("tags")) for r in left])
    finally:
        run_lock.release()
    report.summary()
    return EXIT_FAILED if report.failed else EXIT_PASSED


def git(*args: str) -> str:
    return subprocess.run(["git", *args], capture_output=True, text=True).stdout.strip()


def command_run(args, settings) -> int:
    from stackcheck.verification import Verification

    phases = [phase.strip() for phase in args.phases.split(",") if phase.strip()]
    unknown = [phase for phase in phases if phase not in PHASES]
    if unknown:
        print(f"unknown phases: {unknown}; choose from {','.join(PHASES)}", file=sys.stderr)
        return EXIT_ENVIRONMENT
    frontend = args.frontend.resolve()
    if not (frontend / "apps" / "shell" / "Dockerfile").is_file():
        print(f"{frontend} is not a HookFerry-Frontend checkout", file=sys.stderr)
        return EXIT_ENVIRONMENT

    verification = Verification(REPO_ROOT, frontend, settings, [p for p in PHASES if p in phases], args.keep,
                                args.any_frontend_revision)
    if os.name == "posix":
        signal.signal(signal.SIGTERM, _interrupt)
    status = verification.run()
    if args.evidence:
        metadata = {
            "run_id": verification.run_id, "backend_commit": git("-C", str(REPO_ROOT), "rev-parse", "HEAD"),
            "backend_uncommitted_changes": bool(git("-C", str(REPO_ROOT), "status", "--porcelain")),
            "frontend_commit": git("-C", str(frontend), "rev-parse", "HEAD"), "python": platform.python_version(),
            "platform": platform.platform(), "phases": phases,
        }
        if not verification.write_evidence(args.evidence.resolve(), metadata):
            status = EXIT_FAILED
    return status


def _interrupt(signum, frame):
    raise KeyboardInterrupt(f"signal {signum}")


if __name__ == "__main__":
    sys.exit(main())
