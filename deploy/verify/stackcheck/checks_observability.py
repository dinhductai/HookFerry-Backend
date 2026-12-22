"""M1-10: the observability profile. Alloy ships the containers' JSON logs to Loki, redacted; Prometheus scrapes the
services and RabbitMQ; Grafana shows them. One correlation ID finds a webhook's logs in every service it passed, no
ID is a metric label, and stopping the profile changes nothing for webhooks.

Loki and Prometheus are queried through Grafana's datasource proxy, as an anonymous viewer: only Grafana is published.
"""

import re
import time
from urllib.error import URLError
from urllib.parse import quote, urlencode

from . import httpraw, memory
from .checks_outages import accept, delivered
from .context import Context
from .poll import wait_until
from .run import OBSERVABILITY_SERVICES

UUID = re.compile(r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", re.IGNORECASE)
WEBHOOK_SERVICES = {"ingestion-service", "delivery-service"}


def _grafana(ctx: Context, path: str):
    try:
        return httpraw.get_json(f"http://127.0.0.1:{ctx.settings.port('grafana')}{path}", timeout_seconds=15)
    except (URLError, OSError, ValueError):
        return None


def _loki(ctx: Context, query: str) -> list[dict]:
    """The streams that match a LogQL query over the last hour."""
    now = time.time_ns()
    params = urlencode({"query": query, "start": now - 3600 * 10**9, "end": now, "limit": 1000})
    answer = _grafana(ctx, f"/api/datasources/proxy/uid/loki/loki/api/v1/query_range?{params}")
    return (answer or {}).get("data", {}).get("result", [])


def _prometheus(ctx: Context, path: str):
    answer = _grafana(ctx, f"/api/datasources/proxy/uid/prometheus/api/v1/{path}")
    return (answer or {}).get("data")


def _series(ctx: Context, query: str) -> list[dict]:
    return _prometheus(ctx, "query?" + urlencode({"query": query})) or {"result": []}


def _values(ctx: Context, query: str) -> list[dict]:
    data = _series(ctx, query)
    return data.get("result", []) if isinstance(data, dict) else []


def start_profile(ctx: Context) -> None:
    ctx.stack.compose("--profile", "observability", "up", "-d", *OBSERVABILITY_SERVICES, timeout_seconds=600)
    ready = wait_until("Grafana to answer", lambda: _grafana(ctx, "/api/health"), 120,
                       until=lambda answer: answer is not None and answer.get("database") == "ok")
    ctx.report.check("V1", "the observability profile starts: Alloy, Loki, Prometheus and Grafana, Grafana on loopback",
                     ready is not None)


def logs_by_correlation_id(ctx: Context) -> None:
    accept(ctx, "V2", "a webhook is accepted while the profile runs", "V2")
    correlation_id = ctx.correlation_id("V2")
    streams = wait_until(
        "the webhook's logs in Loki",
        lambda: _loki(ctx, '{service=~".+"} |= "%s"' % correlation_id),
        180,
        until=lambda found: WEBHOOK_SERVICES <= {s["stream"].get("service") for s in found})
    services = sorted({s["stream"].get("service") for s in streams})
    ctx.report.check("V2", "one correlation ID finds the webhook's logs in every service it passed (Ingestion, Delivery)",
                     WEBHOOK_SERVICES <= set(services), services)
    labels = sorted({key for s in streams for key in s["stream"]})
    ctx.report.check("V2", "log labels are the service and level only, never an ID",
                     set(labels) <= {"service", "level", "service_name", "detected_level"}, labels)
    leaked = _loki(ctx, '{service=~".+"} |= "%s"' % ctx.token)
    ctx.report.check("V3", "redaction: the ingest token appears in no log line in Loki", leaked == [],
                     f"{len(leaked)} streams")


def metrics(ctx: Context) -> None:
    up = wait_until("Prometheus to scrape every target", lambda: _values(ctx, "up"), 120,
                    until=lambda found: len(found) >= 5 and all(r["value"][1] == "1" for r in found))
    targets = sorted(r["metric"].get("service") or r["metric"].get("job", "?") for r in up)
    ctx.report.check("V4", "Prometheus scrapes the four services and RabbitMQ", len(up) >= 5, targets)
    names = {
        "hookferry_outbox_pending": "outbox waiting",
        "hookferry_outbox_oldest_age_seconds": "outbox oldest age",
        "hookferry_delivery_attempts_total": "delivery outcomes",
        "rabbitmq_detailed_queue_messages": "queue depth",
    }
    missing = [label for name, label in names.items() if not _values(ctx, name)]
    ctx.report.check("V4", "the dashboard's metrics exist: outbox, delivery outcomes, queue depth", not missing,
                     missing or "all present")
    found = []
    for label in _prometheus(ctx, "labels") or []:
        if label == "__name__":
            continue
        for value in _prometheus(ctx, f"label/{quote(label)}/values") or []:
            if UUID.search(value) or ctx.token in value or "s14-" in value:
                found.append(f"{label}={value}")
    ctx.report.check("V5", "no metric label holds an ID, a correlation ID or a token", not found, found[:5])
    dashboard = _grafana(ctx, "/api/dashboards/uid/hookferry")
    panels = [p.get("title") for p in (dashboard or {}).get("dashboard", {}).get("panels", [])]
    ctx.report.check("V6", "Grafana has the HookFerry dashboard with its four panels", len(panels) == 4, panels)


def stopped_changes_nothing(ctx: Context) -> None:
    memory.observe(ctx, "of the app and observability profiles")
    ctx.stack.compose("--profile", "observability", "rm", "--stop", "--force", *OBSERVABILITY_SERVICES)
    accepted = accept(ctx, "V7", "with the profile stopped, a webhook is still accepted", "V7")
    outbox = ctx.outbox(accepted.event_id)
    delivered(ctx, "V7", "and delivered: its run SUCCEEDED and the destination received it", accepted, outbox[0][0])


def run_observability_checks(ctx: Context) -> None:
    start_profile(ctx)
    logs_by_correlation_id(ctx)
    metrics(ctx)
    stopped_changes_nothing(ctx)
