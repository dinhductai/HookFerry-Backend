"""Group S (M1-6): the SSRF guard in the running stack, at save time in Management and at attempt time in Delivery.

The development file allows private destinations, because the test destination has a private Docker address. The
phase recreates Management and Delivery with them blocked, checks both halves of the guard, and recreates them with
the run's own settings again.

- S1: with private destinations allowed, the development seed's endpoint still delivers.
- S2: with them blocked, Management refuses to save every AC-15 address, and test-destination (a name with a private
  address), with 400.
- S3: with them blocked, the seed's endpoint, saved while they were allowed, gets an attempt that ends BLOCKED with
  DESTINATION_BLOCKED, and the test destination receives nothing.
- S4: allowed again, a destination at host.docker.internal is saved and its attempt is not BLOCKED; nothing listens
  there, so it ends CONNECTION_ERROR or TIMEOUT.
- S5: no backend log holds a destination this phase used, nor the test destination's address.
"""

from pathlib import Path
from typing import Optional

from .checks_login import ensure_signed_in
from .checks_management import Admin, problem_type, seconds_until_status, webhook
from .context import DELIVERY_DB, Context, is_uuid
from .poll import WaitTimeout, wait_until

PRIVATE_SETTING = "HOOKFERRY_ALLOW_PRIVATE_DESTINATIONS"
GUARDED = ("management-service", "delivery-service")
BACKEND = ("management-service", "ingestion-service", "delivery-service", "bff-service")
# AC-15: loopback, RFC 1918 and unique-local addresses, plus the name the development file resolves to a private one.
REFUSED_AT_SAVE = ("http://127.0.0.1:8080/s2", "http://10.1.2.3/s2", "http://172.16.5.4/s2", "http://192.168.0.10/s2",
                   "http://[::1]/s2", "http://[fc00::1]/s2", "http://[fd12::1]/s2", "http://localhost:8080/s2",
                   "http://169.254.169.254/latest/meta-data", "http://test-destination:8080/s2")
HOST_DESTINATION = "http://host.docker.internal:9/s4"
LOGGED_NEVER = ("test-destination:8080", "host.docker.internal", "169.254.169.254", "fd12::1", "10.1.2.3")
ATTEMPT_SECONDS = 60


def recreate(ctx: Context, extra_env_file: Optional[Path]) -> None:
    ctx.stack.compose("up", "-d", "--no-deps", "--wait", *GUARDED, extra_env_file=extra_env_file,
                      timeout_seconds=300)


def first_attempt(ctx: Context, event_id: str) -> Optional[tuple[str, str]]:
    """(outcome, error detail) of the event's first finished attempt, or None before it has one."""
    row = ctx.stack.psql(DELIVERY_DB, "select a.outcome || ' ' || coalesce(a.error_detail, '-') from delivery_attempt a "
                                      "join delivery_run r on r.run_id = a.run_id where r.event_id = "
                                      f"'{event_id}' and a.outcome is not null order by a.attempt_number limit 1")
    return tuple(row.split(" ", 1)) if row else None


def attempt_of(ctx: Context, token: str, suffix: str) -> tuple[int, Optional[str], Optional[tuple[str, str]]]:
    status, event_id = webhook(ctx, token, suffix)
    if status != 200 or not is_uuid(event_id):
        return status, None, None
    try:
        attempt = wait_until("the first attempt", lambda: first_attempt(ctx, event_id), ATTEMPT_SECONDS)
    except WaitTimeout:
        attempt = None
    return status, event_id, attempt


def check_allowed(ctx: Context) -> None:
    status, event_id = webhook(ctx, ctx.token, "S1")
    delivered = wait_until("the event delivered", lambda: ctx.destination_requests(event_id), ATTEMPT_SECONDS) \
        if status == 200 and event_id else []
    ctx.report.check("S1", "with private destinations allowed, the seed's endpoint delivers", bool(delivered), status)


def check_blocked(ctx: Context, admin: Admin) -> None:
    project = admin.project(f"s2 {ctx.run_id}")
    answers = {destination: admin.send("POST", f"/projects/{project['id']}/endpoints",
                                       {"name": "s2 refused", "destinationUrl": destination})
               for destination in REFUSED_AT_SAVE}
    wrong = {destination: f"{answer.status} {problem_type(answer)}" for destination, answer in answers.items()
             if answer.status != 400 or problem_type(answer) != "invalid-request"}
    ctx.report.check("S2", f"with private destinations blocked, Management refuses all {len(REFUSED_AT_SAVE)} AC-15 "
                           "and private destinations at save: 400 invalid-request", not wrong, wrong)
    listed = admin.ok("GET", f"/projects/{project['id']}/endpoints").get("endpoints", [])
    ctx.report.check("S2", "nothing refused was saved", not listed, len(listed))
    latest = admin.ok("GET", f"/projects/{project['id']}")
    admin.ok("DELETE", f"/projects/{project['id']}", version=latest["version"], expected=204)

    status, event_id, attempt = attempt_of(ctx, ctx.token, "S3")
    reached = ctx.destination_requests(event_id) if event_id else []
    ctx.report.check("S3", "the seed's endpoint, saved while private was allowed, is BLOCKED DESTINATION_BLOCKED at "
                           "its attempt, and the test destination receives nothing",
                     attempt == ("BLOCKED", "DESTINATION_BLOCKED") and not reached,
                     f"{status} {attempt} {len(reached)} requests")


def check_host(ctx: Context, admin: Admin) -> None:
    project = admin.project(f"s4 {ctx.run_id}")
    endpoint = admin.endpoint(project["id"], "s4 host", HOST_DESTINATION)
    if seconds_until_status(ctx, endpoint["ingestToken"], 200, "S4-ready", 30) is None:
        ctx.report.fail("S4", "the host.docker.internal endpoint's token is accepted at Ingestion")
        return
    status, _, attempt = attempt_of(ctx, endpoint["ingestToken"], "S4")
    ctx.report.check("S4", "a destination at host.docker.internal is saved, and its attempt is not BLOCKED: nothing "
                           "listens, so CONNECTION_ERROR or TIMEOUT",
                     attempt is not None and attempt[0] in ("CONNECTION_ERROR", "TIMEOUT"), f"{status} {attempt}")
    # Deleted, so no run of it is left queued for the persistence phase.
    current = admin.ok("GET", f"/endpoints/{endpoint['id']}")
    admin.ok("DELETE", f"/endpoints/{endpoint['id']}", version=current["version"], expected=204)
    latest = admin.ok("GET", f"/projects/{project['id']}")
    admin.ok("DELETE", f"/projects/{project['id']}", version=latest["version"], expected=204)


def check_logs(ctx: Context) -> None:
    never = (*LOGGED_NEVER, ctx.address(ctx.stack.container("test-destination")))
    found = {}
    for service in BACKEND:
        stdout, stderr = ctx.stack.logs(service)
        hits = sorted({value for value in never if value and value in stdout + stderr})
        if hits:
            found[service] = len(hits)
    ctx.report.check("S5", "no backend log holds a destination this phase used, nor the test destination's address",
                     not found, found)


def run_ssrf_checks(ctx: Context, state_dir: Path) -> None:
    admin = Admin(ctx, ensure_signed_in(ctx))
    check_allowed(ctx)
    blocked = state_dir / "private-blocked.env"
    blocked.write_text(f"{PRIVATE_SETTING}=false\n", encoding="utf-8")
    try:
        recreate(ctx, blocked)
        check_blocked(ctx, admin)
    finally:
        recreate(ctx, None)
        blocked.unlink(missing_ok=True)
    check_host(ctx, admin)
    check_logs(ctx)
