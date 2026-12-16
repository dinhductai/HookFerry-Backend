"""Group V (M1-7, priVacy; P is the preflight's): what the running stack shows, logs, ships and stores of a
webhook's secrets (AC-17, NFR-14).

One webhook carries generated markers where secrets travel: in Authorization, Cookie, X-Hub-Signature-256, a header
the run lists in HOOKFERRY_MASKED_HEADERS, and a query parameter. Its endpoint's destination holds a marker in its
query, and the test destination answers it with a Set-Cookie marker. The markers are the run's own, registered like
its secrets: redacted in the report, refused in any argument, and scanned for in every log by X2.

- V1: the event list and detail, through the edge and the BFF, hold none of the markers, and show the masked forms.
- V2: the reveal answers the markers; without the CSRF token, or as a user without the role, it is refused with 403;
  each reveal logs one line naming the event and the operator, and no value.
- V3: Management's answers for the endpoint and its project's list hold neither the destination's query marker nor
  its path; they hold its host.
- V4: (in X2) no container's log but the test destination's holds a marker.
- V5: the static files of the Shell, Operations and Management UI images hold no generated value or marker.
- V6: a dump of HookFerry's three databases holds no generated value but a webhook's own: no infrastructure secret, no
  ingest token and no destination marker (M1-8). The endpoint rows hold their tokens and destinations encrypted. The
  webhook's header values, query string and body are stored as received on purpose (TD-73): reported, not failed.
- V7: an event whose header and body hold markup is answered as application/json with nosniff, and the edge's
  Content-Security-Policy allows no inline script.
"""

import json
from typing import Optional

from . import httpraw
from .browser import SignInError, sign_in
from .checks_dashboard_tokens import ROLELESS_USER, _roleless_user
from .checks_login import ensure_signed_in
from .checks_management import Admin, seconds_until_status
from .context import DELIVERY_DB, INGESTION_DB, MANAGEMENT_DB, Abort, Context, is_uuid
from .poll import WaitTimeout, wait_until

# Delivery masks this header because the run lists it in HOOKFERRY_MASKED_HEADERS (verification.py sets it).
LISTED_HEADER = "X-Privacy-Listed"
MARKER_NAMES = ("P_AUTH_MARKER", "P_COOKIE_MARKER", "P_SIGNATURE_MARKER", "P_LISTED_MARKER", "P_QUERY_MARKER",
                "P_DESTINATION_MARKER", "P_REPLY_MARKER")
DESTINATION_PATH = "/p-privacy"
FRONTEND_SERVICES = ("shell", "operations", "management-ui")
STATIC_ROOT = "/usr/share/nginx/html"
HOOKFERRY_DATABASES = (MANAGEMENT_DB, INGESTION_DB, DELIVERY_DB)
# What webhooks carried, stored as received and forwarded unchanged (TD-73): the only generated values a dump may hold.
WEBHOOK_VALUES = ("QUERY_MARKER", "BODY_MARKER") + tuple(name for name in MARKER_NAMES if name != "P_DESTINATION_MARKER")
# Every stored ingest token and destination, encrypted (M1-8): the count of rows that are not.
PLAIN_ROWS = {
    MANAGEMENT_DB: "select count(*) from endpoint where ingest_token not like 'hfenc1:%' "
                   "or destination_url not like 'hfenc1:%'",
    DELIVERY_DB: "select (select count(*) from endpoint_replica where destination_url not like 'hfenc1:%') "
                 "+ (select count(*) from delivery_run where destination_url not like 'hfenc1:%')",
}
MARKUP = "<script>alert(1)</script><img src=x onerror=alert(2)>"
ATTEMPT_SECONDS = 60
REVEALED = "Masked values revealed"


def markers(ctx: Context) -> dict[str, str]:
    return {name: ctx.redactor.markers[name] for name in MARKER_NAMES}


def stub_reply_cookie(ctx: Context) -> None:
    """The test destination answers the phase's path with a Set-Cookie that holds a marker."""
    url = f"http://127.0.0.1:{ctx.settings.port('destination')}/__admin/mappings"
    reply = markers(ctx)["P_REPLY_MARKER"]
    httpraw.get_json(url, None, "POST", {"request": {"method": "POST", "urlPath": DESTINATION_PATH},
                                         "response": {"status": 200, "headers": {"Set-Cookie": f"s={reply}"}}})


def send_marked_webhook(ctx: Context, token: str, suffix: str, extra: tuple = (),
                        body: Optional[bytes] = None) -> Optional[str]:
    """POSTs a webhook with a marker in every place a secret travels; its event ID on 200, otherwise None."""
    found = markers(ctx)
    headers = [
        "Content-Type: application/json",
        f"Authorization: Bearer {found['P_AUTH_MARKER']}",
        f"Cookie: sid={found['P_COOKIE_MARKER']}",
        f"X-Hub-Signature-256: sha256={found['P_SIGNATURE_MARKER']}",
        f"{LISTED_HEADER}: {found['P_LISTED_MARKER']}",
        *extra,
    ]
    response = httpraw.request(ctx.webhook_port, "POST", f"/hooks/{token}?token={found['P_QUERY_MARKER']}&page=2",
                               body=body or b'{"check":"%s"}' % suffix.encode(),
                               correlation_id=ctx.correlation_id(suffix), headers=headers)
    event_id = response.json().get("eventId") if response.status == 200 else None
    return event_id if is_uuid(event_id) else None


def answered_detail(ctx: Context, event_id: str) -> Optional[dict]:
    """The event's detail once its first attempt received a response, or None before."""
    detail = ctx.event_detail(event_id)
    runs = (detail or {}).get("runs") or []
    attempts = runs[-1].get("attempts") if runs else []
    return detail if attempts and attempts[0].get("responseHeaders") is not None else None


def header_values(lines: list, name: str) -> list[str]:
    return [line.get("value") for line in lines or [] if str(line.get("name")).lower() == name.lower()]


# --------------------------------------------------------------------------------------------------------------------


def check_answers(ctx: Context, event_id: str, detail: dict) -> None:
    listed = ctx.browser.send("GET", "/api/delivery/events?limit=50")
    held = {**ctx.redactor.find(listed.body.decode("utf-8", "replace"), MARKER_NAMES),
            **ctx.redactor.find(json.dumps(detail), MARKER_NAMES)}
    ctx.report.check("V1", "the event list and detail through the edge and the BFF hold none of the markers",
                     listed.status == 200 and not held, f"{listed.status} {held}")
    headers = detail.get("headers") or []
    response_headers = detail["runs"][-1]["attempts"][0]["responseHeaders"]
    shown = {
        "Authorization": header_values(headers, "Authorization") == ["Bearer ***"],
        "Cookie": header_values(headers, "Cookie") == ["***"],
        "X-Hub-Signature-256": header_values(headers, "X-Hub-Signature-256") == ["***"],
        LISTED_HEADER: header_values(headers, LISTED_HEADER) == ["***"],
        "query": detail.get("queryString") == "token=***&page=2",
        "Set-Cookie": header_values(response_headers, "Set-Cookie") == ["***"],
    }
    ctx.report.check("V1", "the detail shows each of them masked: Bearer ***, ***, token=*** and the response's "
                           "Set-Cookie ***", all(shown.values()), [name for name, ok in shown.items() if not ok])


def delivery_audit_lines(ctx: Context, correlation_id: str) -> list[dict]:
    stdout, _ = ctx.stack.logs("delivery-service")
    lines = []
    for line in stdout.splitlines():
        try:
            entry = json.loads(line)
        except ValueError:
            continue
        if isinstance(entry, dict) and entry.get("message") == REVEALED and entry.get("correlationId") == correlation_id:
            lines.append(entry)
    return lines


def check_reveal(ctx: Context, event_id: str) -> None:
    path = f"/api/delivery/events/{event_id}/reveal"
    cid = ctx.correlation_id("V2-reveal")
    revealed = ctx.browser.send("POST", path, body=b"", csrf=True, correlation_id=cid)
    found = ctx.redactor.find(revealed.body.decode("utf-8", "replace"), MARKER_NAMES)
    expected = {"P_AUTH_MARKER", "P_COOKIE_MARKER", "P_SIGNATURE_MARKER", "P_LISTED_MARKER", "P_QUERY_MARKER",
                "P_REPLY_MARKER"}
    ctx.report.check("V2", "the reveal answers every masked marker, never the destination's",
                     revealed.status == 200 and set(found) == expected
                     and revealed.first("cache-control") == "no-store",
                     f"{revealed.status} {sorted(found)}")
    try:
        lines = wait_until("Delivery's reveal line", lambda: delivery_audit_lines(ctx, cid), 15)
    except WaitTimeout:
        lines = []
    line = lines[0] if len(lines) == 1 else {}
    ctx.report.check("V2", "Delivery logs one reveal line with the event and the operator, and no value",
                     line.get("eventId") == event_id and bool(line.get("operator"))
                     and not ctx.redactor.find(json.dumps(line), MARKER_NAMES), len(lines))

    refused = ctx.browser.send("POST", path, body=b"", correlation_id=ctx.correlation_id("V2-no-csrf"))
    ctx.report.check("V2", "a reveal without the CSRF token: 403, and no marker in the answer",
                     refused.status == 403 and not ctx.redactor.find(refused.body.decode("utf-8", "replace"),
                                                                     MARKER_NAMES), refused.status)
    with _roleless_user(ctx) as password:
        try:
            browser = sign_in(ctx.dashboard, ROLELESS_USER, password).browser
        except SignInError as error:
            ctx.report.check("V2", "a user without the role is refused the reveal", False, str(error))
            return
        roleless = browser.send("POST", path, body=b"", csrf=True, correlation_id=ctx.correlation_id("V2-no-role"))
    ctx.report.check("V2", "a user without the role: 403, and no marker in the answer",
                     roleless.status == 403 and not ctx.redactor.find(roleless.body.decode("utf-8", "replace"),
                                                                      MARKER_NAMES), roleless.status)


def check_management(ctx: Context, admin: Admin, project: dict, endpoint: dict) -> None:
    answers = [admin.send("GET", f"/endpoints/{endpoint['id']}"),
               admin.send("GET", f"/projects/{project['id']}/endpoints")]
    text = "".join(answer.body.decode("utf-8", "replace") for answer in answers)
    read = answers[0].json() if answers[0].status == 200 else {}
    ctx.report.check("V3", "Management's endpoint and project-list answers hold neither the destination's query "
                           "marker nor its path",
                     all(answer.status == 200 for answer in answers)
                     and not ctx.redactor.find(text, ("P_DESTINATION_MARKER",)) and DESTINATION_PATH not in text
                     and "destinationUrl" not in text, [answer.status for answer in answers])
    ctx.report.check("V3", "they hold the destination's host and its display form",
                     read.get("destinationHost") == "test-destination:8080"
                     and read.get("destination") == "http://test-destination:8080/…",
                     read.get("destinationHost"))


def check_bundles(ctx: Context) -> None:
    for service in FRONTEND_SERVICES:
        files = ctx.docker.run(["exec", ctx.stack.container(service), "find", STATIC_ROOT, "-type", "f",
                                "-exec", "cat", "{}", "+"], check=False)
        found = ctx.redactor.find(files.stdout)
        ctx.report.check("V5", f"the {service} image's static files hold no generated value or marker",
                         files.returncode == 0 and len(files.stdout) > 0 and not found,
                         f"exit {files.returncode}, {len(files.stdout)} characters, {found}")


def check_dumps(ctx: Context) -> None:
    known: dict[str, int] = {}
    for database in HOOKFERRY_DATABASES:
        dump = ctx.docker.run(["exec", ctx.stack.container("postgres"), "pg_dump", "-U", "postgres", "-d", database],
                              check=False, timeout_seconds=120)
        everything = ctx.redactor.find(dump.stdout)
        found = {name: count for name, count in everything.items() if name not in WEBHOOK_VALUES}
        ctx.report.check("V6", f"a dump of {database} holds no infrastructure secret, ingest token or destination "
                               "marker", dump.returncode == 0 and "PostgreSQL database dump" in dump.stdout
                         and not found, f"exit {dump.returncode}, {found}")
        for name, count in everything.items():
            if name in WEBHOOK_VALUES:
                known[name] = known.get(name, 0) + count
    for database, sql in PLAIN_ROWS.items():
        plain = ctx.stack.psql(database, sql).strip()
        ctx.report.check("V6", f"{database} stores every ingest token and destination encrypted (hfenc1:)",
                         plain == "0", f"{plain} plain rows")
    ctx.report.info("V6 stored as received on purpose (TD-73): the webhooks' header values, query strings and "
                    "bodies; found: " + (", ".join(f"{name} x{count}" for name, count in sorted(known.items()))
                                         or "none"))


def check_text_only(ctx: Context, token: str) -> None:
    event_id = send_marked_webhook(ctx, token, "V7", extra=(f"X-Privacy-Markup: {MARKUP}",),
                                   body=json.dumps({"title": MARKUP}).encode())
    if event_id is not None:
        try:
            wait_until("the markup event in Delivery", lambda: ctx.event_detail(event_id), ATTEMPT_SECONDS)
        except WaitTimeout:
            pass
    detail = ctx.browser.send("GET", f"/api/delivery/events/{event_id}") if event_id else None
    ctx.report.check("V7", "an event whose header and body hold markup is answered as application/json, nosniff",
                     detail is not None and detail.status == 200
                     and (detail.first("content-type") or "").startswith("application/json")
                     and detail.first("x-content-type-options") == "nosniff",
                     detail.status if detail else "not accepted")
    page = ctx.browser.send("GET", "/")
    policy = page.first("content-security-policy") or ""
    script = next((part.strip() for part in policy.split(";") if part.strip().startswith("script-src")), "")
    ctx.report.check("V7", "the edge's Content-Security-Policy allows no inline script",
                     bool(script) and "'unsafe-inline'" not in script and "'unsafe-eval'" not in script, script)


def run_privacy_checks(ctx: Context) -> None:
    admin = Admin(ctx, ensure_signed_in(ctx))
    stub_reply_cookie(ctx)
    project = admin.project(f"p {ctx.run_id}")
    destination = (f"http://test-destination:8080{DESTINATION_PATH}?key={markers(ctx)['P_DESTINATION_MARKER']}")
    endpoint = admin.endpoint(project["id"], "p privacy", destination)
    if seconds_until_status(ctx, endpoint["ingestToken"], 200, "P-ready", 30) is None:
        raise Abort("the privacy endpoint's token was not accepted at Ingestion within 30 s")
    event_id = send_marked_webhook(ctx, endpoint["ingestToken"], "V1")
    if event_id is None:
        raise Abort("the marked webhook was not accepted")
    detail = wait_until("the marked event's first response", lambda: answered_detail(ctx, event_id), ATTEMPT_SECONDS)
    check_answers(ctx, event_id, detail)
    check_reveal(ctx, event_id)
    check_management(ctx, admin, project, endpoint)
    check_bundles(ctx)
    check_text_only(ctx, endpoint["ingestToken"])
    check_dumps(ctx)
    # Deleted, so nothing of it is left queued for the persistence phase.
    current = admin.ok("GET", f"/endpoints/{endpoint['id']}")
    admin.ok("DELETE", f"/endpoints/{endpoint['id']}", version=current["version"], expected=204)
    latest = admin.ok("GET", f"/projects/{project['id']}")
    admin.ok("DELETE", f"/projects/{project['id']}", version=latest["version"], expected=204)
