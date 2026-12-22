"""M1-12: 1,000 webhooks are accepted while Ingestion, Delivery and RabbitMQ are killed in turn, and none is lost.

Runs only when named (--phases crash). A webhook counts once its sender has the 200: one refused or cut off is the
sender's to repeat. Delivery is at least once, so the destination may receive an event again; repeats are counted.
"""

import hashlib
import time
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass, field
from threading import Event, Lock, Thread

from . import httpraw, memory
from .checks_outages import wait_stopped
from .context import DELIVERY_DB, INGESTION_DB, Context
from .poll import holds_for, wait_until

ACCEPTED = 1000
SEND_INTERVAL_SECONDS = 0.125
SENDERS = 10  # the edge allows one client 10 connections (TD-54); a request to a killed service can take 2 s
VICTIMS = ("ingestion-service", "delivery-service", "rabbitmq")
DESTINATION_DELAY_MILLIS = 300  # so that killing Delivery finds attempts in flight
SEND_TIMEOUT_SECONDS = 900
SETTLE_TIMEOUT_SECONDS = 600


@dataclass
class Sent:
    """What the senders saw, shared by their threads."""
    accepted: dict[str, str] = field(default_factory=dict)  # event ID -> SHA-256 of the body sent
    other: Counter = field(default_factory=Counter)  # any answer but a 200 with an event ID
    lock: Lock = field(default_factory=Lock)

    def add(self, outcome, accepted) -> None:
        with self.lock:
            if accepted is None:
                self.other[outcome] += 1
            else:
                self.accepted[accepted.event_id] = accepted.body_sha256


def _send(ctx: Context, sent: Sent, number: int) -> None:
    try:
        response, accepted = ctx.send_webhook(f"K-{number}")
        sent.add(response.status or "no answer", accepted)
    except OSError as error:
        sent.add(type(error).__name__, None)


def _send_until(ctx: Context, sent: Sent, stop: Event) -> None:
    with ThreadPoolExecutor(SENDERS) as pool:
        number = 0
        while not stop.wait(SEND_INTERVAL_SECONDS):
            number += 1
            pool.submit(_send, ctx, sent, number)


def _kill(ctx: Context, sent: Sent, service: str) -> str:
    container = ctx.stack.container(service)
    ctx.docker.run(["kill", "--signal", "KILL", container])
    wait_stopped(ctx, service)
    exit_code = ctx.stack.state(service)["ExitCode"]
    before = len(sent.accepted)
    holds_for(f"{service} to stay down", lambda: ctx.stack.health(service), 5,
              condition=lambda state: state.startswith("exited"))
    ctx.docker.run(["start", container])
    wait_until(f"{service} to be healthy", lambda: ctx.stack.health(service), 240,
               until=lambda state: state == "running healthy")
    return f"{service} exit {exit_code}, {len(sent.accepted) - before} accepted until it was healthy again"


def _unfinished(ctx: Context) -> tuple[int, int]:
    """Webhooks not handed to RabbitMQ yet, and runs not finished yet."""
    return (int(ctx.stack.psql(INGESTION_DB, "select count(*) from outbox_message where status <> 'DISPATCHED'")),
            int(ctx.stack.psql(DELIVERY_DB, "select count(*) from delivery_run where status in ('QUEUED', 'IN_PROGRESS')")))


def _received(ctx: Context) -> dict[str, list[str]]:
    """Every body the destination received, as its SHA-256, by event ID."""
    url = f"http://127.0.0.1:{ctx.settings.port('destination')}/__admin/requests"
    received: dict[str, list[str]] = {}
    for entry in httpraw.get_json(url, timeout_seconds=60)["requests"]:
        headers = {name.lower(): value for name, value in entry["request"].get("headers", {}).items()}
        received.setdefault(headers.get("x-hookferry-event-id", ""), []).append(ctx.request_body_sha256(entry["request"]))
    return received


def _delay_destination(ctx: Context, millis: int) -> None:
    httpraw.get_json(f"http://127.0.0.1:{ctx.settings.port('destination')}/__admin/settings", None, "POST",
                     {"fixedDelay": millis})


def run_crash_checks(ctx: Context) -> None:
    memory.observe(ctx, "of the app profile, idle")
    _delay_destination(ctx, DESTINATION_DELAY_MILLIS)
    sent, stop = Sent(), Event()
    sender = Thread(target=_send_until, args=(ctx, sent, stop), daemon=True)
    started = time.monotonic()
    sender.start()
    try:
        wait_until("the first webhooks", lambda: len(sent.accepted), 60, until=lambda count: count >= 50)
        kills = [_kill(ctx, sent, service) for service in VICTIMS]
        during = len(sent.accepted)
        wait_until(f"{ACCEPTED} accepted webhooks", lambda: len(sent.accepted), SEND_TIMEOUT_SECONDS,
                   until=lambda count: count >= ACCEPTED)
    finally:
        stop.set()
        sender.join(120)
    sending = time.monotonic() - started
    ctx.report.check("K1", f"{', '.join(VICTIMS)} were killed with SIGKILL while webhooks arrived",
                     all("exit 137" in kill for kill in kills) and not sender.is_alive(), kills)
    total = len(sent.accepted) + sum(sent.other.values())
    ctx.report.info(f"OBSERVE crash check: {total} sent in {sending:.0f} s, {len(sent.accepted)} accepted ({during} by "
                    f"the time the last killed service was back), the rest {dict(sent.other)}")

    settled = time.monotonic()
    left = wait_until("every webhook to be handed over and every run to finish", lambda: _unfinished(ctx),
                      SETTLE_TIMEOUT_SECONDS, until=lambda counts: counts == (0, 0), interval_seconds=2)
    # A dispatched message may still be in the queue, without a run yet.
    accepted = set(sent.accepted)
    runs = wait_until("every accepted webhook to have a finished run", lambda: _runs(ctx), SETTLE_TIMEOUT_SECONDS,
                      until=lambda found: accepted <= {event for event, status in found.items()
                                                       if status in ("SUCCEEDED", "FAILED", "EXHAUSTED",
                                                                      "CANCELLED")},
                      interval_seconds=2)
    ctx.report.info(f"OBSERVE crash check: everything was delivered {time.monotonic() - settled:.0f} s after the last "
                    "webhook was sent")
    stored = set(ctx.stack.psql(INGESTION_DB, "select event_id from intake_event").split())
    ctx.report.check("K2", f"all {len(accepted)} accepted webhooks are stored by Ingestion", accepted <= stored,
                     f"missing {len(accepted - stored)}")
    statuses = Counter(runs[event] for event in accepted)
    ctx.report.check("K3", "every accepted webhook has a run, and every run SUCCEEDED",
                     statuses == Counter({"SUCCEEDED": len(accepted)}) and left == (0, 0), dict(statuses))
    received = _received(ctx)
    missing = accepted - set(received)
    changed = [event for event in accepted - missing if set(received[event]) != {sent.accepted[event]}]
    ctx.report.check("K4", "the destination received every accepted webhook at least once, with the body sent",
                     not missing and not changed, f"missing {len(missing)}, changed {len(changed)}")
    repeated = [event for event in accepted - missing if len(received[event]) > 1]
    interrupted = int(ctx.stack.psql(DELIVERY_DB,
                                     "select count(*) from delivery_attempt where outcome = 'INTERRUPTED'"))
    ctx.report.check("K5", "Delivery was killed with attempts in flight, and they were made again", interrupted > 0,
                     interrupted)
    ctx.report.info(f"OBSERVE at-least-once: {len(repeated)} of {len(accepted)} webhooks were received more than once")
    memory.observe(ctx, f"of the app profile, after {total} webhooks and three crashes")
    _delay_destination(ctx, 0)


def _runs(ctx: Context) -> dict[str, str]:
    rows = ctx.stack.psql(DELIVERY_DB, "select event_id || ' ' || status from delivery_run")
    return dict(row.split(" ") for row in rows.splitlines() if row)
