"""The walking skeleton's 15 demonstration steps, followed for one webhook by its identifiers, its correlation ID
traced through every log and record (S1-S15, T1), and the dashboard's query routes through the edge and the BFF (T2)."""

import hashlib
import json
from typing import Optional

from . import checks_login
from .context import DELIVERY_DB, INGESTION_DB, MANAGEMENT_DB, Accepted, Context, is_uuid
from .poll import wait_until

# The development file's HOOKFERRY_DEV_SEED_DESTINATION: no secret.
SEED_DESTINATION = "http://test-destination:8080/hook"
FORBIDDEN_AT_DESTINATION = {"x-correlation-id", "traceparent", "tracestate", "baggage", "cookie"}


def check_seed_and_replicas(ctx: Context) -> None:
    token_hash = hashlib.sha256(ctx.token.encode()).hexdigest()
    # Management stores the token encrypted beside its SHA-256 (M1-8), and its destination beside a keyed digest.
    endpoint = wait_until(
        "Management to seed the Generic endpoint",
        lambda: ctx.stack.psql(MANAGEMENT_DB, "select id || ' ' || status || ' ' || source_type || ' ' || config_version "
                                              "from endpoint where encode(ingest_token_sha256, 'hex') "
                                              f"= '{token_hash}'").split(), 60)
    endpoint_id, status, source_type, version = endpoint
    ctx.report.check("S3", "3. Management holds one ACTIVE GENERIC endpoint for the seed token (found by its hash)",
                     status == "ACTIVE" and source_type == "GENERIC", f"{status} {source_type} version {version}")
    # Ingestion keeps the token's hash; Delivery keeps the destination, the development file's seed destination.
    destination_hash = hashlib.sha256(SEED_DESTINATION.encode()).hexdigest()
    for name, database, condition in (
        ("Ingestion", INGESTION_DB, f"encode(ingest_token_sha256, 'hex') = '{token_hash}'"),
        ("Delivery", DELIVERY_DB, f"encode(sha256(convert_to(destination_url, 'UTF8')), 'hex') = '{destination_hash}'"),
    ):
        replica = wait_until(
            f"{name}'s replica to reach config_version {version}",
            lambda: ctx.stack.psql(database, "select status || ' ' || config_version from endpoint_replica where "
                                             f"endpoint_id = '{endpoint_id}' and {condition}"),
            90, until=lambda row: row == f"ACTIVE {version}")
        copied = "token hash" if name == "Ingestion" else "destination"
        ctx.report.check("S4", f"4. {name} copied the endpoint: same {copied}, ACTIVE, config_version {version}",
                         replica == f"ACTIVE {version}", replica)


def check_demonstration(ctx: Context) -> Optional[Accepted]:
    """Steps 5 to 15 for one webhook; returns it for the correlation trace, or None if it was not accepted."""
    response, accepted = ctx.send_webhook("demo")
    ctx.report.check("S5", "5. a webhook is sent through the edge's webhook listener (the token only in the request)",
                     response.status is not None, response.status)
    if accepted is None:
        ctx.report.fail("S7", "7. the webhook is answered 200 with an event ID", f"{response.status}")
        return None
    event_id = accepted.event_id

    rows, outbox = ctx.intake_rows(event_id), ctx.outbox(event_id)
    orphans = ctx.stack.psql(INGESTION_DB, "select count(*) from intake_event e where not exists "
                                           "(select 1 from outbox_message o where o.event_id = e.event_id)")
    ctx.report.check("S6", "6. at the 200, the event and its outbox record are already committed; no event lacks one",
                     rows == 1 and len(outbox) == 1 and orphans == "0", f"events {rows}, outbox {outbox}, orphans {orphans}")
    ctx.report.check("S7", "7. 200 with a JSON event ID, the correlation ID echoed",
                     response.status == 200 and is_uuid(event_id)
                     and response.first("x-correlation-id") == accepted.correlation_id, response.status)

    message_id = outbox[0][0] if outbox else None
    status = wait_until("the outbox record to be dispatched", lambda: ctx.outbox(event_id), 30,
                        until=lambda found: [s for _, s in found] == ["DISPATCHED"])
    ctx.report.check("S8", "8. the relay published event.accepted: the outbox record is DISPATCHED",
                     status == [(message_id, "DISPATCHED")], status)

    processed = wait_until("Delivery to store the event", lambda: ctx.processed(message_id), 30)
    ctx.report.check("S9", "9. Delivery stored the event and recorded its Broker Message ID once",
                     processed == [event_id] and ctx.delivery_event_rows(event_id) == 1, processed)
    runs = wait_until("Delivery to create the run", lambda: ctx.runs(event_id), 30)
    ctx.report.check("S10", "10. exactly one INITIAL run was created", [kind for kind, _, _ in runs] == ["INITIAL"], runs)

    received = wait_until("the test destination to receive the event", lambda: ctx.destination_requests(event_id), 60)
    headers = set(ctx.request_header_names(received[0]))
    ctx.report.check("S11", "11. the test destination received it once, the body intact, with no correlation, "
                            "trace or cookie header",
                     len(received) == 1 and ctx.request_body_sha256(received[0]) == accepted.body_sha256
                     and not headers & FORBIDDEN_AT_DESTINATION, f"{len(received)} requests, {sorted(headers & FORBIDDEN_AT_DESTINATION)}")

    status = wait_until("the run to succeed", lambda: ctx.run_status(event_id), 60,
                        until=lambda value: value in ("SUCCEEDED", "FAILED"))
    attempts = ctx.attempts(event_id)
    ctx.report.check("S12", "12. one attempt with status 200 is stored; the run SUCCEEDED",
                     status == "SUCCEEDED" and attempts == [("SUCCEEDED", "200")], f"{status} {attempts}")

    listing = ctx.dashboard_get("/api/delivery/events?limit=50")
    listed = [item.get("eventId") for item in listing.json().get("events", [])]
    detail_response = ctx.dashboard_get(f"/api/delivery/events/{event_id}")
    detail = detail_response.json()
    run = (detail.get("runs") or [{}])[0]
    ctx.report.check("S13", "13. the query API, through the dashboard listener, lists the event and shows its run, "
                            "attempt and correlation ID, uncached",
                     event_id in listed and run.get("status") == "SUCCEEDED"
                     and [a.get("statusCode") for a in run.get("attempts", [])] == [200]
                     and detail.get("correlationId") == accepted.correlation_id
                     and listing.all("cache-control") == ["no-store"] and detail_response.all("cache-control") == ["no-store"],
                     f"listed {event_id in listed}, run {run.get('status')}")
    return accepted


def check_operations_loads(ctx: Context, accepted: Optional[Accepted]) -> None:
    page = ctx.dashboard_get("/operations/events")
    manifest = ctx.dashboard_get("/config/remotes.json")
    entry = ctx.dashboard_get("/apps/operations/remoteEntry.js")
    try:
        remotes = json.loads(manifest.body)
    except ValueError:
        remotes = None
    ctx.report.check("S14", "14. the Shell's page, its runtime manifest naming Operations, and Operations' remote entry "
                            "are served through the edge",
                     page.status == 200 and manifest.status == 200 and "/apps/operations/remoteEntry.js" in json.dumps(remotes)
                     and entry.status == 200 and "javascript" in (entry.first("content-type") or ""),
                     f"page {page.status}, manifest {manifest.status}, entry {entry.status}")
    ctx.report.manual("S14", "14. in a browser, Operations loads inside the Shell", "not automated: checked by hand with "
                      "screenshots (docs/walking-skeleton.md)")
    ctx.report.check("S15", "15. the data Operations shows is served: the event, SUCCEEDED and 200 (as in S13)",
                     accepted is not None and ctx.run_status(accepted.event_id) == "SUCCEEDED")
    ctx.report.manual("S15", "15. in a browser, the list and detail show the event and its result",
                      "not automated: checked by hand with screenshots (docs/walking-skeleton.md)")


def _json_lines(text: str) -> list[dict]:
    lines = []
    for line in text.splitlines():
        if line.startswith("{"):
            try:
                lines.append(json.loads(line))
            except ValueError:
                continue
    return lines


def _messages_with(ctx: Context, service: str, correlation_id: str) -> set[str]:
    stdout, _ = ctx.stack.logs(service)
    return {str(entry.get("message")) for entry in _json_lines(stdout) if entry.get("correlationId") == correlation_id}


def check_correlation_trace(ctx: Context, accepted: Accepted) -> None:
    cid = accepted.correlation_id
    edge = [entry for entry in _json_lines(ctx.stack.logs("edge")[0]) if entry.get("correlation_id") == cid]
    ctx.report.check("T1", "the edge's access log has the webhook's line with its correlation ID",
                     [entry.get("route") for entry in edge] == ["webhook"], [entry.get("route") for entry in edge])
    # wait_until raises at its deadline, which fails the phase; the checks state the same condition for the report.
    expected = {"ingestion-service": {"Webhook accepted", "Outbox record dispatched"},
                "delivery-service": {"Event stored", "Webhook delivered"}}
    for service, what in (("ingestion-service", "the request and the relay"),
                          ("delivery-service", "the consumer and the dispatcher")):
        found = wait_until(f"{service}'s log lines for the correlation ID",
                           lambda: _messages_with(ctx, service, cid), 30, until=lambda found: expected[service] <= found)
        ctx.report.check("T1", f"{service} logged {what} with the correlation ID", expected[service] <= found,
                         sorted(found))
    stored = ctx.stack.psql(INGESTION_DB, f"select correlation_id from intake_event where event_id = '{accepted.event_id}'")
    detail = ctx.event_detail(accepted.event_id) or {}
    ctx.report.check("T1", "Ingestion's stored event and Delivery's API detail carry the correlation ID",
                     stored == cid and detail.get("correlationId") == cid)


def relayed_by_bff(ctx: Context, correlation_id: str) -> list[tuple]:
    """(route, status, outcome, tokenRefreshed) of each request the BFF logged as relayed to Delivery."""
    stdout, _ = ctx.stack.logs("bff-service")
    return [(entry.get("route"), entry.get("status"), entry.get("outcome"), entry.get("tokenRefreshed"))
            for entry in _json_lines(stdout)
            if entry.get("correlationId") == correlation_id and entry.get("message") == "Relayed to Delivery"]


def check_query_routes(ctx: Context, accepted: Accepted) -> None:
    """T2 (M1-1): the dashboard's two query routes go through the edge and the BFF to Delivery, with one correlation ID
    in the edge's and the BFF's logs. Delivery logs no line for a query it answers; the BFF's tests show the ID
    reaches it."""
    for route, target in (("delivery-events", "/api/delivery/events?limit=50"),
                          ("delivery-event", f"/api/delivery/events/{accepted.event_id}")):
        cid = ctx.correlation_id(f"T2-{route}")
        response = ctx.dashboard_get(target, correlation_id=cid)
        body = response.json() if response.status == 200 else {}
        answered = accepted.event_id in json.dumps(body) and response.first("x-correlation-id") == cid
        ctx.report.check("T2", f"{route}: 200 with the event, through the edge and the BFF, the correlation ID echoed",
                         response.status == 200 and answered, response.status)
        edge = wait_until(f"the edge's line for {route}",
                          lambda: [entry.get("route") for entry in _json_lines(ctx.stack.logs("edge")[0])
                                   if entry.get("correlation_id") == cid], 30)
        ctx.report.check("T2", f"{route}: the edge logged it once, as route api", edge == ["api"], edge)
        relayed = wait_until(f"the BFF's line for {route}", lambda: relayed_by_bff(ctx, cid), 30)
        ctx.report.check("T2", f"{route}: the BFF logged it once, relayed to Delivery with the operator's token: 200, "
                               "completed, and whether it refreshed the token first (M1-4)",
                         len(relayed) == 1 and relayed[0][:3] == (route, 200, "completed")
                         and isinstance(relayed[0][3], bool), relayed)


def run_flow_checks(ctx: Context) -> Optional[Accepted]:
    checks_login.ensure_signed_in(ctx)  # the dashboard's API answers only with a session (M1-3)
    states = {service: ctx.stack.health(service) for service in ("postgres", "rabbitmq")}
    ctx.report.check("S1", "1. PostgreSQL and RabbitMQ are healthy", set(states.values()) == {"running healthy"}, states)
    states = {service: ctx.stack.health(service) for service in ("management-service", "ingestion-service",
                                                                 "delivery-service")}
    ctx.report.check("S2", "2. the three services are ready", set(states.values()) == {"running healthy"}, states)
    check_seed_and_replicas(ctx)
    accepted = check_demonstration(ctx)
    check_operations_loads(ctx, accepted)
    if accepted is not None:
        check_correlation_trace(ctx, accepted)
        check_query_routes(ctx, accepted)
    return accepted
