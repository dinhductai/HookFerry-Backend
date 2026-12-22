"""Durable acceptance and recovery across outages, each event followed by its event ID and Broker Message ID.

Delivery is at least once: a destination may receive an event more than once, and the accounting at the end counts
such repeats instead of hiding them. Nothing here claims exactly once.
"""

import time
from collections import Counter
from itertools import groupby

from . import checks_login, checks_tokens
from .checks_edge import READINESS, is_edge_problem
from .context import DELIVERY_DB, INGESTION_DB, Abort, Accepted, Context
from .poll import holds_for, wait_until
from .run import LABEL

RELAY_WINDOW_SECONDS = 5  # ten relay intervals of 500 ms
MAX_PLACEHOLDERS = 8
RECOVERY_TIMEOUT_SECONDS = 180


def _started(ctx: Context, service: str) -> tuple[str, str, int]:
    info = ctx.stack.inspect(service)
    return info["Id"], info["State"]["StartedAt"], info["RestartCount"]


def _wait_health(ctx: Context, service: str, timeout_seconds: float) -> str:
    return wait_until(f"{service} to be healthy", lambda: ctx.stack.health(service), timeout_seconds,
                      until=lambda state: state == "running healthy")


def wait_stopped(ctx: Context, service: str) -> str:
    return wait_until(f"{service} to stop", lambda: ctx.stack.health(service), 90,
                      until=lambda state: state.startswith("exited"))


def accept(ctx: Context, check_id: str, name: str, suffix: str) -> Accepted:
    response, accepted = ctx.send_webhook(suffix)
    ctx.report.check(check_id, name, accepted is not None, response.status)
    if accepted is None:
        raise Abort(f"{check_id}: the webhook was not accepted ({response.status})")
    return accepted


def delivered(ctx: Context, check_id: str, name: str, accepted: Accepted, message_id: str) -> None:
    """The event reached Delivery under its Broker Message ID, its run succeeded and the destination received it."""
    status = wait_until(f"event {accepted.event_id[:8]}'s run to finish", lambda: ctx.run_status(accepted.event_id), 120,
                        until=lambda value: value in ("SUCCEEDED", "FAILED", "EXHAUSTED"))
    processed = ctx.processed(message_id)
    received = ctx.destination_requests(accepted.event_id)
    intact = all(ctx.request_body_sha256(item) == accepted.body_sha256 for item in received)
    ctx.report.check(check_id, name, status == "SUCCEEDED" and processed == [accepted.event_id] and received and intact,
                     f"run {status}, processed {len(processed)}, received {len(received)}")


def _service_down(response) -> bool:
    """The edge's answer for a stopped service. It looks a service up again every 5 s; until then it may still try the
    gone container's address and give up after its 2 s connect timeout (504). Once the name is gone it answers 502."""
    return is_edge_problem(response, 502, "upstream-unavailable") or is_edge_problem(response, 504, "upstream-timeout")


def _delivery_down(response) -> bool:
    """The BFF's answer while Delivery is stopped (M1-1), passed on by the edge: 502 upstream-unavailable, or 504
    upstream-timeout while the JVM still holds the gone container's address and the 2 s connect timeout expires (D8
    measures for how long). Unlike the edge's own, it carries the request's correlation ID."""
    correlation_id = response.first("x-correlation-id")
    return (_service_down(response) and correlation_id is not None
            and response.json().get("correlationId") == correlation_id)


def ingestion_crash(ctx: Context) -> None:
    """D1, D2: Ingestion is killed while an accepted event has not been published yet."""
    ctx.docker.run(["stop", ctx.stack.container("rabbitmq")])
    wait_stopped(ctx, "rabbitmq")
    accepted = accept(ctx, "D1", "RabbitMQ stopped: a webhook is still accepted (200 and an event ID)", "D1")
    outbox = ctx.outbox(accepted.event_id)
    ctx.report.check("D1", "at the 200, the event and a PENDING outbox record are committed",
                     ctx.intake_rows(accepted.event_id) == 1 and [s for _, s in outbox] == ["PENDING"], outbox)
    message_id = outbox[0][0]
    pending_status(ctx, "D1", "the pending-ingestion status shows the waiting webhook and its age",
                   lambda status: status.get("pendingCount", 0) >= 1 and status.get("oldestPendingSince") is not None)

    ctx.docker.run(["kill", "--signal", "KILL", ctx.stack.container("ingestion-service")])
    state = wait_stopped(ctx, "ingestion-service")
    exit_code = ctx.stack.state("ingestion-service")["ExitCode"]
    ctx.report.check("D1", "Ingestion killed with SIGKILL before the event was published", exit_code == 137,
                     f"{state}, exit {exit_code}")
    response = ctx.send_webhook("D1-down")[0]
    refused = _service_down(response)
    ctx.report.check("D1", "while Ingestion is down, the edge refuses the webhook with 502 upstream-unavailable or 504 "
                           "upstream-timeout, and nothing is stored", refused and ctx.stored(ctx.correlation_id("D1-down")) == 0,
                     response.status)
    ctx.report.check("D1", "after the crash, the event and the same PENDING outbox record are still stored",
                     ctx.intake_rows(accepted.event_id) == 1 and ctx.outbox(accepted.event_id) == [(message_id, "PENDING")])

    ctx.docker.run(["start", ctx.stack.container("ingestion-service")])
    _wait_health(ctx, "ingestion-service", 240)
    restarted = _started(ctx, "ingestion-service")
    # holds_for raises as soon as the condition breaks, which fails the phase.
    observations = holds_for("the outbox record to stay PENDING while RabbitMQ is down",
                             lambda: ctx.outbox(accepted.event_id), RELAY_WINDOW_SECONDS,
                             condition=lambda found: found == [(message_id, "PENDING")])
    ctx.report.check("D1", f"Ingestion restarted: the record stays PENDING for {RELAY_WINDOW_SECONDS} s with RabbitMQ down",
                     observations > 0, f"{observations} observations")

    ctx.docker.run(["start", ctx.stack.container("rabbitmq")])
    _wait_health(ctx, "rabbitmq", 120)
    dispatched = wait_until("the same outbox record to be dispatched", lambda: ctx.outbox(accepted.event_id), 180,
                            until=lambda found: found == [(message_id, "DISPATCHED")])
    ctx.report.check("D2", "RabbitMQ back: the same record (same Broker Message ID) is DISPATCHED",
                     dispatched == [(message_id, "DISPATCHED")], dispatched)
    delivered(ctx, "D2", "the event is stored by Delivery under that message ID, its run SUCCEEDED, the destination "
                          "received it intact", accepted, message_id)
    ctx.report.check("D2", "no service was restarted to recover: Ingestion's container and start time are unchanged",
                     _started(ctx, "ingestion-service") == restarted)
    pending_status(ctx, "D2", "the pending-ingestion status clears: nothing waits, no oldest age",
                   lambda status: status.get("pendingCount") == 0 and status.get("oldestPendingSince") is None)


def pending_status(ctx: Context, check_id: str, name: str, expected) -> None:
    """M1-9: Ingestion's status API through the BFF, as the Operations banner reads it."""
    def read():
        response = ctx.dashboard_get("/api/ingestion/status")
        return response.status, response.json() if response.status == 200 else {}
    status, body = wait_until("the pending-ingestion status", read, 30, until=lambda found: expected(found[1]))
    ctx.report.check(check_id, name, status == 200 and expected(body), f"{status} {body}")


def queued_while_delivery_down(ctx: Context) -> None:
    """D3-D5: Delivery is down; the message waits in the durable queue, survives the broker's recreation, and is
    delivered once Delivery is back."""
    ctx.docker.run(["stop", ctx.stack.container("delivery-service")])
    wait_stopped(ctx, "delivery-service")
    accepted = accept(ctx, "D3", "Delivery stopped: a webhook is accepted", "D3")
    found = wait_until("the outbox record to be dispatched", lambda: ctx.outbox(accepted.event_id), 30,
                       until=lambda rows: [s for _, s in rows] == ["DISPATCHED"])
    message_id = found[0][0]
    ctx.report.check("D3", "the outbox record is DISPATCHED", [s for _, s in found] == ["DISPATCHED"], found)
    waiting = waiting_message(ctx, message_id)
    ctx.report.check("D3", "delivery.events holds the message by its Broker Message ID, persistent, with the "
                           "correlation ID", waiting is not None, f"{ctx.queue_counts()} ready/unacked")
    api = ctx.dashboard_get("/api/delivery/events")
    shell = ctx.dashboard_get("/")
    ctx.report.check("D3", "the BFF answers the dashboard API with 502 upstream-unavailable or 504 upstream-timeout, "
                           "with its correlation ID; the Shell is still served", _delivery_down(api) and shell.status == 200,
                     f"{api.status}, {shell.status}")

    before = _started(ctx, "rabbitmq")
    ctx.collect_logs()  # the recreation removes the old container's log
    ctx.stack.compose("up", "-d", "--no-deps", "--no-build", "--force-recreate", "--wait", "--wait-timeout", "120",
                      "rabbitmq", timeout_seconds=240)
    after = ctx.stack.inspect("rabbitmq")
    log = "".join(ctx.stack.logs("rabbitmq"))
    ctx.report.check("D4", "RabbitMQ recreated on its existing volume: a new container, healthy, as 100:101, hostname "
                           "rabbitmq, no eacces",
                     after["Id"] != before[0] and ctx.stack.health("rabbitmq") == "running healthy"
                     and after["Config"]["User"] == "100:101" and after["Config"]["Hostname"] == "rabbitmq"
                     and "eacces" not in log)
    vhost = ctx.values["RABBITMQ_DEFAULT_VHOST"]
    users = [item["user"] for item in ctx.stack.rabbitmqctl("list_users")]
    queues = {q["name"]: q for q in ctx.stack.rabbitmqctl("list_queues", "-p", vhost, "name", "durable")}
    ctx.report.check("D4", "the broker user, virtual host and durable queue are kept (I11)",
                     ctx.values["RABBITMQ_DEFAULT_USER"] in users and queues.get("delivery.events", {}).get("durable") is True)
    ctx.report.check("D4", "the waiting message is still in delivery.events, same Broker Message ID (I11)",
                     waiting_message(ctx, message_id) is not None, ctx.queue_counts())

    ctx.docker.run(["start", ctx.stack.container("delivery-service")])
    _wait_health(ctx, "delivery-service", 240)
    delivered(ctx, "D5", "Delivery back: it consumed the waiting message, the run SUCCEEDED, the destination received "
                          "the event", accepted, message_id)
    counts = wait_until("delivery.events to drain", ctx.queue_counts, 120, until=lambda c: c == (0, 0))
    detail = ctx.event_detail(accepted.event_id) or {}
    ctx.report.check("D5", "the queue drained; the API Operations uses shows the run SUCCEEDED",
                     counts == (0, 0) and (detail.get("runs") or [{}])[0].get("status") == "SUCCEEDED", counts)


def waiting_message(ctx: Context, message_id: str):
    def find():
        for message in ctx.peek_messages():
            properties = message.get("properties", {})
            if properties.get("message_id") == message_id:
                return message
        return None
    message = wait_until(f"message {message_id[:8]} in delivery.events", find, 30)
    properties = message.get("properties", {})
    headers = properties.get("headers") or {}
    if properties.get("delivery_mode") != 2 or not str(headers.get("x-correlation-id", "")).startswith(f"s14-{ctx.run_id}"):
        return None
    return message


def run_lengths(statuses: list[int]) -> str:
    """Statuses in the order seen, repeats counted: "502 x3, 504, 200"."""
    return ", ".join(f"{status} x{count}" if count > 1 else str(status)
                     for status, count in ((status, len(list(group))) for status, group in groupby(statuses)))


def delivery_recreated(ctx: Context) -> None:
    """D8: Delivery is recreated at another address while the BFF keeps running (M1-1). The BFF must reach it again
    by itself; the check measures how long that takes instead of assuming the JVM's DNS cache.

    Docker gives a starting container the lowest free address on its network, so a recreated Delivery would get its
    old address back. Placeholder containers, labelled with the run, take the free addresses up to and including the
    old one first, and are removed as soon as the new Delivery has its address."""
    bff_before = _started(ctx, "bff-service")
    delivery = ctx.stack.container("delivery-service")
    old_id, old_address = ctx.stack.inspect("delivery-service")["Id"], ctx.address(delivery)
    before = ctx.dashboard_get("/api/delivery/events?limit=1")
    ctx.report.check("D8", "before: the BFF relays the list from Delivery (200)",
                     before.status == 200 and bool(old_address), before.status)

    ctx.collect_logs()  # the recreation removes the old container's log
    ctx.docker.run(["stop", delivery])
    wait_stopped(ctx, "delivery-service")
    placeholders = []
    try:
        for _ in range(MAX_PLACEHOLDERS):
            name = ctx.probe_name()
            ctx.docker.run(["run", "-d", "--name", name, "--label", f"{LABEL}={ctx.run_id}",
                            "--network", f"{ctx.stack.project}_default", "--entrypoint", "sleep",
                            ctx.compose_image("nginx"), "600"])
            placeholders.append(name)
            if ctx.address(name) == old_address:
                break
        recreated = time.monotonic()
        ctx.stack.compose("up", "-d", "--no-deps", "--no-build", "--force-recreate", "delivery-service",
                          timeout_seconds=240)
        new_id, new_address = ctx.stack.inspect("delivery-service")["Id"], ctx.address(delivery)
    finally:
        for name in placeholders:
            ctx.docker.run(["rm", "-f", name], check=False)
    ctx.report.check("D8", f"Delivery recreated: a new container at another address on the default network "
                           f"({len(placeholders)} placeholders)",
                     new_id != old_id and bool(new_address) and new_address != old_address,
                     "same address" if new_address == old_address else new_address or "no address")

    bff = ctx.stack.container("bff-service")
    answers, ready = [], []

    def probe():
        if not ready and ctx.tcp_get(bff, new_address, READINESS)[0].startswith("HTTP/1.1 200"):
            ready.append(time.monotonic())
        response = ctx.dashboard_get("/api/delivery/events?limit=1")
        answers.append(response)
        return response

    wait_until("the BFF to reach the recreated Delivery", probe, RECOVERY_TIMEOUT_SECONDS,
               until=lambda response: response.status == 200)
    recovered = time.monotonic()
    statuses = run_lengths([response.status for response in answers])
    ctx.report.check("D8", "until then, every answer was the BFF's 502 or 504 with its correlation ID",
                     all(_delivery_down(response) for response in answers[:-1]), statuses)
    ctx.report.check("D8", "the BFF reached the recreated Delivery without a restart: 200 through the edge, the BFF's "
                           "container, start time and restart count unchanged",
                     _started(ctx, "bff-service") == bff_before, statuses)
    if ready:
        timing = (f"Delivery answered the BFF's container at its new address {ready[0] - recreated:.1f} s after the "
                  f"recreation began, and the BFF relayed again {recovered - ready[0]:.1f} s after that")
    else:
        timing = f"the BFF relayed again {recovered - recreated:.1f} s after the recreation began"
    ctx.report.info(f"OBSERVE D8 recovery: {timing} ({len(answers)} probes); answers through the edge: {statuses}")
    _wait_health(ctx, "delivery-service", 240)


def management_down(ctx: Context) -> None:
    """D6: Management is down; Ingestion and Delivery use their copies of the configuration."""
    ctx.docker.run(["stop", ctx.stack.container("management-service")])
    wait_stopped(ctx, "management-service")
    accepted = accept(ctx, "D6", "Management stopped: a webhook is still accepted (Ingestion's copy)", "D6")
    found = wait_until("the outbox record to be dispatched", lambda: ctx.outbox(accepted.event_id), 30,
                       until=lambda rows: [s for _, s in rows] == ["DISPATCHED"])
    delivered(ctx, "D6", "the event is still delivered (Delivery's copy)", accepted, found[0][0])
    ctx.docker.run(["start", ctx.stack.container("management-service")])
    _wait_health(ctx, "management-service", 240)


def accounting(ctx: Context) -> None:
    """D7: every event the run's Ingestion accepted reached the destination at least once; repeats are counted."""
    event_ids = ctx.stack.psql(INGESTION_DB, "select event_id from intake_event order by received_at").split()
    unfinished = wait_until("every run to finish",
                            lambda: ctx.stack.psql(DELIVERY_DB, "select count(*) from delivery_run "
                                                                         "where status in ('QUEUED', 'IN_PROGRESS')"), 120,
                            until=lambda count: count == "0")
    statuses = Counter(ctx.run_status(event_id) for event_id in event_ids)
    received = {event_id: len(ctx.destination_requests(event_id)) for event_id in event_ids}
    missing = [event_id for event_id, count in received.items() if count == 0]
    repeats = {event_id[:8]: count for event_id, count in received.items() if count > 1}
    ctx.report.check("D7", f"each of the {len(event_ids)} accepted events reached the destination at least once, every "
                           "run SUCCEEDED", not missing and statuses == Counter({"SUCCEEDED": len(event_ids)})
                     and unfinished == "0", f"runs {dict(statuses)}, not received {len(missing)}")
    ctx.report.info(f"OBSERVE at-least-once: {len(repeats)} events were received more than once {repeats or ''}")


def run_outage_checks(ctx: Context) -> None:
    checks_login.ensure_signed_in(ctx)  # the dashboard's API answers only with a session (M1-3)
    ingestion_crash(ctx)
    queued_while_delivery_down(ctx)
    delivery_recreated(ctx)
    management_down(ctx)
    checks_tokens.keycloak_down(ctx, accept, delivered, wait_stopped, _wait_health)
    checks_login.check_redis_outage(ctx, accept, delivered)
    accounting(ctx)
