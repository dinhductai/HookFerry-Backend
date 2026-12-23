"""Group M (M1-5): Management's admin API through the edge and the BFF, and how its changes reach Ingestion and Delivery.

Every change is made as the operator, through the edge, with the session, the CSRF token and If-Match, as the
Management app makes it. The checks create their own projects and endpoints; the development seed's endpoint is never
changed. Every ingest token is registered as a secret the moment it is read, so it is redacted, refused in any argument
and scanned for in every log.

- M1: the admin API needs a session, the CSRF token, the role and If-Match.
- M2: a new endpoint's token is accepted at Ingestion within a few seconds, and its events are delivered.
- M3: a rotated token: the new one is accepted and the old one refused.
- M4: a disabled endpoint: Ingestion refuses it, and its queued runs are Cancelled as ENDPOINT_DISABLED; enabled again.
- M5: a destination change: queued runs are Cancelled as DESTINATION_CHANGED, the run in progress finishes, and new
  events go to the new destination.
- M6: with the change notifications unrouted (both consumers' queues unbound), a change still applies through
  reconciliation, within its 60 s interval.
- M7: deleting an endpoint, then its project.
- M8: a new configuration epoch: Management's database is recreated, and the replicas drop what it no longer has.
"""

import json
import time
from contextlib import contextmanager
from typing import Iterator, Optional
from urllib.parse import quote

from . import httpraw
from .checks_auth import register_secret
from .browser import Browser, SignInError, sign_in
from .checks_dashboard_tokens import ROLELESS_USER, _roleless_user
from .checks_login import ensure_signed_in
from .context import DELIVERY_DB, INGESTION_DB, MANAGEMENT_DB, Abort, Context, is_uuid
from .poll import WaitTimeout, wait_until

API = "/api/management"
PROBLEM = "urn:hookferry:problem:"
DESTINATION = "http://test-destination:8080/hook"
SLOW_PATH = "/m-slow"
SLOW_DESTINATION = f"http://test-destination:8080{SLOW_PATH}"
# Below the endpoint's 10 s timeout, so a slow attempt succeeds; long enough that queued runs wait behind it.
SLOW_MILLIS = 6000
# An endpoint's requests at once by default (M2-2): more events than this leave some runs QUEUED behind a slow
# destination.
AT_ONCE = 5
# "About a second" in the plan; the check allows for a loaded CI runner and reports the time measured.
PROPAGATION_SECONDS = 5
# Reconciliation runs every 60 s; the check allows one interval plus the time to fetch and apply.
RECONCILE_SECONDS = 75
CONFIG_EXCHANGE, CONFIG_QUEUES, CONFIG_BINDING = "hookferry.config", ("ingestion.config", "delivery.config"), "endpoint.*"


# --------------------------------------------------------------------------------------------------------------------
# The admin API, as the Management app calls it


class Admin:
    def __init__(self, ctx: Context, browser: Browser):
        self.ctx = ctx
        self.browser = browser
        self.token_count = 0

    def send(self, method: str, path: str, body: Optional[dict] = None, version: Optional[int] = None,
             csrf: bool = True) -> httpraw.Response:
        headers = ["Accept: application/json"]
        if body is not None:
            headers.append("Content-Type: application/json")
        if version is not None:
            headers.append(f'If-Match: "{version}"')
        encoded = None if body is None else json_bytes(body)
        return self.browser.send(method, API + path, body=encoded, headers=tuple(headers), csrf=csrf)

    def ok(self, method: str, path: str, body: Optional[dict] = None, version: Optional[int] = None,
           expected: int = 200) -> dict:
        response = self.send(method, path, body, version)
        if response.status != expected:
            raise Abort(f"{method} {API}{path}: {response.status} {problem_type(response)}, expected {expected}")
        return self.remember(response.json()) if response.body else {}

    def remember(self, document: dict) -> dict:
        """Registers an endpoint's ingest token as a secret before anything can print it."""
        token = document.get("ingestToken") if isinstance(document, dict) else None
        if isinstance(token, str) and token:
            self.token_count += 1
            register_secret(self.ctx, f"M_INGEST_TOKEN_{self.token_count}", token)
        return document

    def project(self, name: str) -> dict:
        return self.ok("POST", "/projects", {"name": name}, expected=201)

    def endpoint(self, project_id: str, name: str, destination: str = DESTINATION) -> dict:
        return self.ok("POST", f"/projects/{project_id}/endpoints", {"name": name, "destinationUrl": destination},
                       expected=201)

    def action(self, endpoint: dict, action: str) -> dict:
        return self.ok("POST", f"/endpoints/{endpoint['id']}/{action}", version=endpoint["version"])

    def edit(self, endpoint: dict, fields: dict) -> dict:
        return self.ok("PATCH", f"/endpoints/{endpoint['id']}", fields, version=endpoint["version"])


def json_bytes(document: dict) -> bytes:
    return json.dumps(document).encode()


def problem_type(response: httpraw.Response) -> str:
    try:
        value = response.json().get("type")
    except ValueError:
        return "not JSON"
    return value[len(PROBLEM):] if isinstance(value, str) and value.startswith(PROBLEM) else str(value)


# --------------------------------------------------------------------------------------------------------------------
# Ingestion, Delivery and the test destination


def webhook(ctx: Context, token: str, suffix: str) -> tuple[int, Optional[str]]:
    """POSTs a small JSON body to the token through the edge: (status, event ID on 200)."""
    response = httpraw.request(ctx.webhook_port, "POST", f"/hooks/{token}", body=b'{"check":"%s"}' % suffix.encode(),
                               correlation_id=ctx.correlation_id(suffix), headers=["Content-Type: application/json"])
    event_id = response.json().get("eventId") if response.status == 200 else None
    return response.status, event_id if is_uuid(event_id) else None


def seconds_until_status(ctx: Context, token: str, status: int, suffix: str, timeout: float) -> Optional[float]:
    """Seconds until a webhook to the token gets the status, or None. Each probe that is accepted stores an event."""
    start = time.monotonic()
    try:
        wait_until(f"a webhook gets {status}", lambda: webhook(ctx, token, suffix)[0], timeout,
                   lambda answer: answer == status, interval_seconds=0.2)
    except WaitTimeout:
        return None
    return round(time.monotonic() - start, 1)


def run_states(ctx: Context, event_ids: list[str]) -> dict[str, tuple[str, str]]:
    """Event ID -> (status, cancel reason or "-") of its initial run; an event Delivery has not stored yet is left
    out."""
    listed = ", ".join(f"'{event_id}'" for event_id in event_ids if is_uuid(event_id))
    if not listed:
        return {}
    rows = ctx.stack.psql(DELIVERY_DB, "select event_id || ' ' || status || ' ' || coalesce(cancel_reason, '-') "
                                       f"from delivery_run where event_id in ({listed}) and kind = 'INITIAL'")
    return {event_id: (status, reason) for event_id, status, reason in (row.split(" ") for row in rows.splitlines()
                                                                          if row)}


def stub_slow_destination(ctx: Context) -> None:
    url = f"http://127.0.0.1:{ctx.settings.port('destination')}/__admin/mappings"
    httpraw.get_json(url, None, "POST", {"request": {"method": "POST", "urlPath": SLOW_PATH},
                                         "response": {"status": 200, "fixedDelayMilliseconds": SLOW_MILLIS}})


def send_batch(ctx: Context, token: str, suffix: str, count: int) -> list[str]:
    events = [webhook(ctx, token, f"{suffix}-{n}") for n in range(count)]
    accepted = [event_id for status, event_id in events if status == 200 and event_id]
    if len(accepted) != count:
        raise Abort(f"{suffix}: {count - len(accepted)} of {count} webhooks were not accepted")
    return accepted


def wait_finished(ctx: Context, event_ids: list[str], timeout: float = 60) -> dict[str, tuple[str, str]]:
    return wait_until("every run finished", lambda: run_states(ctx, event_ids), timeout,
                      lambda states: len(states) == len(event_ids)
                      and all(status not in ("QUEUED", "IN_PROGRESS") for status, _ in states.values()))


# --------------------------------------------------------------------------------------------------------------------
# M1: access


def check_access(ctx: Context, admin: Admin) -> None:
    anonymous = httpraw.request(ctx.dashboard, "GET", f"{API}/projects", host=f"hookferry.localhost:{ctx.dashboard}")
    ctx.report.check("M1", "the admin API without a session: 401", anonymous.status == 401, anonymous.status)
    no_csrf = admin.send("POST", "/projects", {"name": "m1 no csrf"}, csrf=False)
    ctx.report.check("M1", "a change without the CSRF token: 403 csrf-token-invalid",
                     no_csrf.status == 403 and problem_type(no_csrf) == "csrf-token-invalid",
                     f"{no_csrf.status} {problem_type(no_csrf)}")
    project = admin.project(f"m1 {ctx.run_id}")
    missing = admin.send("PATCH", f"/projects/{project['id']}", {"name": "m1 renamed"})
    ctx.report.check("M1", "a change without If-Match: 428 version-required",
                     missing.status == 428 and problem_type(missing) == "version-required",
                     f"{missing.status} {problem_type(missing)}")
    renamed = admin.send("PATCH", f"/projects/{project['id']}", {"name": "m1 renamed"}, version=project["version"])
    stale = admin.send("PATCH", f"/projects/{project['id']}", {"name": "m1 again"}, version=project["version"])
    ctx.report.check("M1", "a change with the version read: 200 and a new ETag; with it again: 412 version-mismatch",
                     renamed.status == 200 and renamed.first("etag") == f'"{project["version"] + 1}"'
                     and stale.status == 412 and problem_type(stale) == "version-mismatch",
                     f"{renamed.status} {renamed.first('etag')}, {stale.status} {problem_type(stale)}")
    admin.ok("DELETE", f"/projects/{project['id']}", version=renamed.json().get("version"), expected=204)

    with _roleless_user(ctx) as password:
        try:
            browser = sign_in(ctx.dashboard, ROLELESS_USER, password).browser
        except SignInError as error:
            ctx.report.check("M1", "a user without the role signs in through the BFF", False, str(error))
            return
        read = browser.send("GET", f"{API}/projects")
        change = browser.send("POST", f"{API}/projects", body=json_bytes({"name": "m1 no role"}),
                              headers=("Content-Type: application/json",), csrf=True)
        ctx.report.check("M1", "a user without the role: 403 forbidden, to a read and to a change",
                         read.status == 403 and change.status == 403, f"{read.status}, {change.status}")


# --------------------------------------------------------------------------------------------------------------------
# M2-M5, M7: changes reaching Ingestion and Delivery


def check_create(ctx: Context, admin: Admin, project: dict) -> dict:
    endpoint = admin.endpoint(project["id"], "m2 created")
    token = endpoint["ingestToken"]
    seconds = seconds_until_status(ctx, token, 200, "M2", 30)
    ctx.report.check("M2", f"a new endpoint's token is accepted at Ingestion within {PROPAGATION_SECONDS} s",
                     seconds is not None and seconds <= PROPAGATION_SECONDS, f"{seconds} s")
    status, event_id = webhook(ctx, token, "M2-delivered")
    delivered = wait_until("the event delivered", lambda: ctx.destination_requests(event_id) if event_id else [], 30) \
        if status == 200 and event_id else []
    ctx.report.check("M2", "its event is delivered to its destination", bool(delivered), status)
    return endpoint


def check_rotate(ctx: Context, admin: Admin, endpoint: dict) -> dict:
    old_token = endpoint["ingestToken"]
    rotated = admin.action(endpoint, "rotate-token")
    new_token = rotated.get("ingestToken")
    ctx.report.check("M3", "rotate-token answers a new token of 43 characters",
                     isinstance(new_token, str) and len(new_token) == 43 and new_token != old_token)
    new_seconds = seconds_until_status(ctx, new_token, 200, "M3-new", 30)
    old_seconds = seconds_until_status(ctx, old_token, 404, "M3-old", 30)
    ctx.report.check("M3", f"the new token is accepted and the old one refused with 404, each within "
                           f"{PROPAGATION_SECONDS} s",
                     new_seconds is not None and new_seconds <= PROPAGATION_SECONDS
                     and old_seconds is not None and old_seconds <= PROPAGATION_SECONDS,
                     f"new {new_seconds} s, old {old_seconds} s")
    return rotated


def check_disable(ctx: Context, admin: Admin, project: dict) -> None:
    endpoint = admin.endpoint(project["id"], "m4 slow", SLOW_DESTINATION)
    token = endpoint["ingestToken"]
    if seconds_until_status(ctx, token, 200, "M4-ready", 30) is None:
        raise Abort("M4: the new endpoint's token was never accepted")
    events = send_batch(ctx, token, "M4", AT_ONCE + 3)
    disabled = admin.action(endpoint, "disable")
    seconds = seconds_until_status(ctx, token, 404, "M4-refused", 30)
    ctx.report.check("M4", f"a disabled endpoint's token is refused with 404 within {PROPAGATION_SECONDS} s",
                     disabled.get("status") == "DISABLED" and seconds is not None and seconds <= PROPAGATION_SECONDS,
                     f"{seconds} s")
    states = wait_finished(ctx, events)
    cancelled = [event_id for event_id, state in states.items() if state == ("CANCELLED", "ENDPOINT_DISABLED")]
    unexpected = [state for state in states.values()
                  if state not in (("CANCELLED", "ENDPOINT_DISABLED"), ("SUCCEEDED", "-"))]
    ctx.report.check("M4", "its queued runs are Cancelled as ENDPOINT_DISABLED; runs already sent finish",
                     bool(cancelled) and not unexpected, sorted(states.values()))
    detail = ctx.event_detail(cancelled[0]) if cancelled else None
    runs = (detail or {}).get("runs") or [{}]
    latest = runs[-1] if isinstance(runs[-1], dict) else {}
    ctx.report.check("M4", "Delivery's query API shows the run CANCELLED with its reason, and no attempt",
                     latest.get("status") == "CANCELLED" and latest.get("cancelReason") == "ENDPOINT_DISABLED"
                     and latest.get("attempts") == [],
                     {key: latest.get(key) for key in ("status", "cancelReason")})
    admin.action(disabled, "enable")
    seconds = seconds_until_status(ctx, token, 200, "M4-enabled", 30)
    ctx.report.check("M4", f"enabled again: accepted within {PROPAGATION_SECONDS} s",
                     seconds is not None and seconds <= PROPAGATION_SECONDS, f"{seconds} s")


def check_destination_change(ctx: Context, admin: Admin, project: dict) -> None:
    endpoint = admin.endpoint(project["id"], "m5 slow", SLOW_DESTINATION)
    token = endpoint["ingestToken"]
    if seconds_until_status(ctx, token, 200, "M5-ready", 30) is None:
        raise Abort("M5: the new endpoint's token was never accepted")
    events = send_batch(ctx, token, "M5", AT_ONCE + 3)
    wait_until("a run in progress", lambda: run_states(ctx, events), 30,
               lambda states: any(status == "IN_PROGRESS" for status, _ in states.values()))
    admin.edit(endpoint, {"destinationUrl": DESTINATION})
    states = wait_finished(ctx, events)
    cancelled = [state for state in states.values() if state == ("CANCELLED", "DESTINATION_CHANGED")]
    succeeded = [state for state in states.values() if state == ("SUCCEEDED", "-")]
    ctx.report.check("M5", "queued runs are Cancelled as DESTINATION_CHANGED; the runs in progress finish (Q7)",
                     bool(cancelled) and bool(succeeded) and len(cancelled) + len(succeeded) == len(states),
                     sorted(states.values()))
    status, event_id = webhook(ctx, token, "M5-new")
    delivered = wait_until("the event delivered", lambda: ctx.destination_requests(event_id) if event_id else [], 30) \
        if status == 200 and event_id else []
    ctx.report.check("M5", "a new event goes to the new destination", bool(delivered), status)


def check_delete(ctx: Context, admin: Admin, endpoint: dict, project: dict) -> None:
    current = admin.ok("GET", f"/endpoints/{endpoint['id']}")
    admin.ok("DELETE", f"/endpoints/{endpoint['id']}", version=current["version"], expected=204)
    seconds = seconds_until_status(ctx, current["ingestToken"], 404, "M7", 30)
    gone = admin.send("GET", f"/endpoints/{endpoint['id']}")
    ctx.report.check("M7", f"a deleted endpoint: 404 at Ingestion within {PROPAGATION_SECONDS} s, and "
                           "endpoint-not-found in the API",
                     seconds is not None and seconds <= PROPAGATION_SECONDS and gone.status == 404
                     and problem_type(gone) == "endpoint-not-found", f"{seconds} s, {gone.status}")
    latest = admin.ok("GET", f"/projects/{project['id']}")
    admin.ok("DELETE", f"/projects/{project['id']}", version=latest["version"], expected=204)
    listed = [item.get("id") for item in admin.ok("GET", "/projects").get("projects", [])]
    gone = admin.send("GET", f"/projects/{project['id']}")
    ctx.report.check("M7", "a deleted project leaves the list, and reads as project-not-found",
                     project["id"] not in listed and gone.status == 404 and problem_type(gone) == "project-not-found",
                     gone.status)


# --------------------------------------------------------------------------------------------------------------------
# M6: reconciliation while notifications cannot reach the consumers


def _binding_url(ctx: Context, queue: str, key: Optional[str] = None) -> str:
    vhost = quote(ctx.values["RABBITMQ_DEFAULT_VHOST"], safe="")
    url = (f"http://127.0.0.1:{ctx.settings.port('rabbitmq_ui')}/api/bindings/{vhost}/e/{CONFIG_EXCHANGE}"
           f"/q/{quote(queue, safe='')}")
    return url if key is None else f"{url}/{quote(key, safe='')}"


@contextmanager
def unbound_config_queues(ctx: Context) -> Iterator[None]:
    """Both consumers' queues unbound from the configuration exchange, then bound again as the services declare them.
    Management's relay is then refused (returned) and keeps its outbox records until the queues are back."""
    credentials = (ctx.values["RABBITMQ_DEFAULT_USER"], ctx.values["RABBITMQ_DEFAULT_PASS"])
    for queue in CONFIG_QUEUES:
        httpraw.get_json(_binding_url(ctx, queue, CONFIG_BINDING), credentials, "DELETE")
    try:
        yield
    finally:
        for queue in CONFIG_QUEUES:
            httpraw.get_json(_binding_url(ctx, queue), credentials, "POST", {"routing_key": CONFIG_BINDING})


def check_reconciliation(ctx: Context, admin: Admin, endpoint: dict) -> dict:
    with unbound_config_queues(ctx):
        disabled = admin.action(endpoint, "disable")
        start = time.monotonic()
        still = webhook(ctx, endpoint["ingestToken"], "M6-unrouted")[0]
        refused = seconds_until_status(ctx, endpoint["ingestToken"], 404, "M6", RECONCILE_SECONDS)
        total = None if refused is None else round(time.monotonic() - start, 1)
    ctx.report.check("M6", "with the notifications unrouted, the change has not reached Ingestion at once",
                     still == 200, still)
    ctx.report.check("M6", f"it applies through reconciliation within {RECONCILE_SECONDS} s",
                     total is not None and total <= RECONCILE_SECONDS, f"{total} s")
    enabled = admin.action(disabled, "enable")
    seconds = seconds_until_status(ctx, endpoint["ingestToken"], 200, "M6-bound", 30)
    ctx.report.check("M6", f"bound again, a change propagates within {PROPAGATION_SECONDS} s",
                     seconds is not None and seconds <= PROPAGATION_SECONDS, f"{seconds} s")
    return enabled


# --------------------------------------------------------------------------------------------------------------------
# M8: the configuration epoch


def recreate_management_database(ctx: Context) -> None:
    """Management stopped, its database dropped and created again exactly as the init script creates it, Management
    started: Flyway builds it afresh, with a new epoch, and the development seed writes its endpoint again."""
    ctx.stack.compose("stop", "management-service", timeout_seconds=120)
    ctx.stack.psql("postgres", f"drop database {MANAGEMENT_DB} with (force)")
    ctx.stack.psql("postgres", f"create database {MANAGEMENT_DB} owner management_svc")
    ctx.stack.psql("postgres", f"revoke connect, temporary on database {MANAGEMENT_DB} from public")
    ctx.stack.compose("start", "management-service", timeout_seconds=120)
    wait_until("Management healthy", lambda: ctx.stack.health("management-service"), 180,
               lambda health: health == "running healthy")


def replica_epochs(ctx: Context) -> tuple[str, str]:
    """The configuration epoch Ingestion's and Delivery's replicas were built from ("" before they have one)."""
    return tuple(ctx.stack.psql(database, "select coalesce(max(epoch::text), '') from config_epoch")
                 for database in (INGESTION_DB, DELIVERY_DB))


def check_epoch(ctx: Context, endpoint: dict) -> None:
    before = ctx.stack.psql(MANAGEMENT_DB, "select epoch from configuration_epoch")
    recreate_management_database(ctx)
    after = ctx.stack.psql(MANAGEMENT_DB, "select epoch from configuration_epoch")
    ctx.report.check("M8", "the recreated database has a new configuration epoch", before and after and before != after)
    seconds = seconds_until_status(ctx, endpoint["ingestToken"], 404, "M8", RECONCILE_SECONDS)
    ctx.report.check("M8", f"an endpoint the new database does not have is refused at Ingestion within "
                           f"{RECONCILE_SECONDS} s", seconds is not None, f"{seconds} s")
    # Each replica reconciles on its own 60 s schedule: Ingestion refusing the token says nothing of Delivery. The
    # phase waits for both, so the persistence phase after it compares a settled stack.
    start = time.monotonic()
    try:
        epochs = wait_until("both replicas on the new epoch", lambda: replica_epochs(ctx), RECONCILE_SECONDS,
                            lambda held: held == (after, after), interval_seconds=1)
        waited = round(time.monotonic() - start, 1)
    except WaitTimeout as timeout:
        epochs, waited = timeout.last_value, None
    ctx.report.check("M8", f"Ingestion and Delivery both rebuilt their replicas from the new epoch within "
                           f"{RECONCILE_SECONDS} s", waited is not None,
                     f"{waited} s" if waited is not None else f"same as Management: {[e == after for e in epochs]}")
    tombstone = ctx.stack.psql(DELIVERY_DB, "select status || ' ' || config_version from endpoint_replica "
                                            f"where endpoint_id = '{endpoint['id']}'")
    ctx.report.check("M8", "Delivery keeps that endpoint as a tombstone of the old epoch: DELETED, config_version 0",
                     tombstone == "DELETED 0", tombstone)
    seed = seconds_until_status(ctx, ctx.token, 200, "M8-seed", 60)
    ctx.report.check("M8", "the development seed's endpoint, written again, is accepted", seed is not None,
                     f"{seed} s")
    status, event_id = webhook(ctx, ctx.token, "M8-delivered")
    delivered = wait_until("the event delivered", lambda: ctx.destination_requests(event_id) if event_id else [], 60) \
        if status == 200 and event_id else []
    ctx.report.check("M8", "Delivery delivers the seed endpoint's events after the epoch change", bool(delivered),
                     status)


# --------------------------------------------------------------------------------------------------------------------


def run_management_checks(ctx: Context) -> None:
    admin = Admin(ctx, ensure_signed_in(ctx))
    stub_slow_destination(ctx)
    check_access(ctx, admin)
    project = admin.project(f"m {ctx.run_id}")
    created = check_create(ctx, admin, project)
    rotated = check_rotate(ctx, admin, created)
    check_disable(ctx, admin, project)
    check_destination_change(ctx, admin, project)
    survivor = admin.endpoint(project["id"], "m6 reconciled")
    if seconds_until_status(ctx, survivor["ingestToken"], 200, "M6-ready", 30) is None:
        raise Abort("M6: the new endpoint's token was never accepted")
    survivor = check_reconciliation(ctx, admin, survivor)
    # M6 just saw the relay publish; M8 recreates Management's database, after which it has published nothing yet.
    connected = {item["user"] for item in ctx.stack.rabbitmqctl("list_connections", "user")}
    ctx.report.check("M6", "Management's relay published as its own broker user, management_svc (TD-50)",
                     "management_svc" in connected and ctx.values["RABBITMQ_DEFAULT_USER"] not in connected,
                     sorted(connected))
    # M7 deletes the rotated endpoint and a project of its own; the survivor's project stays for M8.
    other = admin.project(f"m7 {ctx.run_id}")
    doomed = admin.endpoint(other["id"], "m7 deleted")
    if seconds_until_status(ctx, doomed["ingestToken"], 200, "M7-ready", 30) is None:
        raise Abort("M7: the new endpoint's token was never accepted")
    check_delete(ctx, admin, doomed, other)
    kept = seconds_until_status(ctx, rotated["ingestToken"], 200, "M7-kept", 5)
    ctx.report.check("M7", "an endpoint of another project is unaffected by the delete", kept is not None, f"{kept} s")
    check_epoch(ctx, survivor)
