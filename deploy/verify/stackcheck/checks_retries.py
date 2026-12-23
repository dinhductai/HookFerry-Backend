"""M2-1: failed webhooks are sent again on a schedule (AC-7, AC-8), also when Delivery is killed while one waits.

The stack runs with RETRY_DELAYS instead of the hours-long default: the last wait leaves time to kill Delivery.
The checks use an endpoint of their own that allows ATTEMPTS attempts (M2-2). RT4 covers an endpoint's limits.
"""

from . import httpraw
from .checks_login import ensure_signed_in
from .checks_management import DESTINATION, Admin, webhook
from .checks_outages import wait_stopped
from .context import DELIVERY_DB, INGESTION_DB, Context
from .poll import wait_until

RETRY_DELAYS = "1s,2s,20s"
ATTEMPTS = 4
FAILED_ATTEMPT = ("HTTP_ERROR", "503")

# RT4: more webhooks than the endpoint may send at once, and a destination slow enough for them to overlap.
LIMITS = {"maxAttempts": 3, "maxConcurrentAttempts": 2}
LIMITED_WEBHOOKS = 5
LIMITED_MILLIS = 1000


def _mappings_url(ctx: Context, suffix: str = "") -> str:
    return f"http://127.0.0.1:{ctx.settings.port('destination')}/__admin/mappings{suffix}"


def _answer_503(ctx: Context, check: str, times: int) -> list[str]:
    """Makes the test destination answer this check's webhook 503 this many times, then as usual; returns the stubs."""
    return [httpraw.get_json(_mappings_url(ctx), None, "POST", {
        "priority": 1,
        "scenarioName": check,
        "requiredScenarioState": "Started" if number == 0 else str(number),
        "newScenarioState": str(number + 1),
        "request": {"method": "POST", "url": "/hook", "bodyPatterns": [{"contains": f'"check":"{check}"'}]},
        "response": {"status": 503},
    })["id"] for number in range(times)]


def _endpoint(ctx: Context, name: str, settings: dict) -> str:
    """A new endpoint with these delivery settings that Ingestion and Delivery already know; returns its token."""
    admin = Admin(ctx, ensure_signed_in(ctx))
    project = admin.project(f"{name} {ctx.run_id}")
    endpoint = admin.ok("POST", f"/projects/{project['id']}/endpoints",
                        {"name": name, "destinationUrl": DESTINATION, **settings}, expected=201)
    for database in (INGESTION_DB, DELIVERY_DB):
        wait_until(f"{database} to have the new endpoint",
                   lambda: ctx.stack.psql(database, "select count(*) from endpoint_replica "
                                                    f"where endpoint_id = '{endpoint['id']}'").strip(), 75,
                   until=lambda count: count == "1")
    return endpoint["ingestToken"]


def _send(ctx: Context, token: str, check: str) -> str:
    status, event_id = webhook(ctx, token, check)
    if event_id is None:
        raise RuntimeError(f"{check}: the webhook was not accepted ({status})")
    return event_id


def _finished(ctx: Context, event_id: str) -> tuple[str, list[tuple[str, str]]]:
    status = wait_until(f"event {event_id[:8]}'s run to end", lambda: ctx.run_status(event_id), 120,
                        until=lambda value: value in ("SUCCEEDED", "FAILED", "EXHAUSTED", "CANCELLED"))
    return status, ctx.attempts(event_id)


def most_at_once(attempts: list[tuple[float, float]]) -> int:
    """The largest number of (start, end) attempts in progress at one moment; one that starts as another ends is not."""
    changes = sorted([(start, 1) for start, _ in attempts] + [(end, -1) for _, end in attempts])
    most = current = 0
    for _, change in changes:
        current += change
        most = max(most, current)
    return most


def check_limits(ctx: Context) -> None:
    token = _endpoint(ctx, "limits", LIMITS)
    stub = httpraw.get_json(_mappings_url(ctx), None, "POST", {
        "priority": 1,
        "request": {"method": "POST", "url": "/hook", "bodyPatterns": [{"contains": '"check":"RT4-'}]},
        "response": {"status": 503, "fixedDelayMilliseconds": LIMITED_MILLIS},
    })["id"]
    try:
        events = [_send(ctx, token, f"RT4-{number}") for number in range(LIMITED_WEBHOOKS)]
        ended = [_finished(ctx, event_id) for event_id in events]
    finally:
        httpraw.get_json(_mappings_url(ctx, f"/{stub}"), None, "DELETE")
    ids = ", ".join(f"'{event_id}'" for event_id in events)
    rows = ctx.stack.psql(DELIVERY_DB, "select extract(epoch from a.started_at) || ' ' || extract(epoch from a.finished_at) "
                                       "from delivery_attempt a join delivery_run r on r.run_id = a.run_id "
                                       f"where r.event_id in ({ids})").splitlines()
    most = most_at_once([(float(start), float(end)) for start, end in (row.split() for row in rows if row)])
    expected = ("EXHAUSTED", [FAILED_ATTEMPT] * LIMITS["maxAttempts"])
    ctx.report.check("RT4", f"an endpoint set to {LIMITS['maxConcurrentAttempts']} requests at once and "
                            f"{LIMITS['maxAttempts']} attempts: {LIMITED_WEBHOOKS} webhooks never overlap more, and each "
                            "ends EXHAUSTED after its attempts",
                     most == LIMITS["maxConcurrentAttempts"] and ended == [expected] * LIMITED_WEBHOOKS,
                     f"at most {most} at once, {ended}")


def run_retry_checks(ctx: Context) -> None:
    check_limits(ctx)
    token = _endpoint(ctx, "retries", {"maxAttempts": ATTEMPTS})
    stubs = _answer_503(ctx, "RT1", 2) + _answer_503(ctx, "RT2", ATTEMPTS) + _answer_503(ctx, "RT3", ATTEMPTS - 1)
    try:
        recovers, never, waits = (_send(ctx, token, check) for check in ("RT1", "RT2", "RT3"))
        status, attempts = _finished(ctx, recovers)
        ctx.report.check("RT1", "a destination that answers 503 twice and then 200 gets the webhook: SUCCEEDED with 3 "
                                "attempts (AC-7)",
                         status == "SUCCEEDED" and attempts == [FAILED_ATTEMPT] * 2 + [("SUCCEEDED", "200")],
                         f"{status} {attempts}")

        waiting = [("INITIAL", "QUEUED", ATTEMPTS - 1)]
        wait_until("both runs to wait for their last attempt", lambda: [ctx.runs(event_id) for event_id in (never, waits)], 60,
                   until=lambda found: found == [waiting, waiting])
        container = ctx.stack.container("delivery-service")
        ctx.docker.run(["kill", "--signal", "KILL", container])
        wait_stopped(ctx, "delivery-service")
        kept = ctx.runs(waits)
        ctx.docker.run(["start", container])
        wait_until("delivery-service to be healthy", lambda: ctx.stack.health("delivery-service"), 240,
                   until=lambda state: state == "running healthy")

        status, attempts = _finished(ctx, never)
        ctx.report.check("RT2", f"a destination that always answers 503 is tried {ATTEMPTS} times: EXHAUSTED (AC-8)",
                         status == "EXHAUSTED" and attempts == [FAILED_ATTEMPT] * ATTEMPTS, f"{status} {attempts}")
        status, attempts = _finished(ctx, waits)
        ctx.report.check("RT3", "a run that waits for its retry survives a SIGKILL of Delivery: SUCCEEDED at the next "
                                "attempt, none interrupted",
                         kept == waiting and status == "SUCCEEDED"
                         and attempts == [FAILED_ATTEMPT] * (ATTEMPTS - 1) + [("SUCCEEDED", "200")],
                         f"while stopped {kept}, then {status} {attempts}")
    finally:
        for stub in stubs:
            httpraw.get_json(_mappings_url(ctx, f"/{stub}"), None, "DELETE")
