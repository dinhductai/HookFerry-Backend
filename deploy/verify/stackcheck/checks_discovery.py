"""M1-11: the discovery profile. The services register with Eureka and reach each other through LoadBalancer: with two
Management instances, the BFF's calls and the services' configuration syncs spread across both, and with Eureka
stopped, the registry the services last fetched keeps them routing and webhooks keep flowing. The other phases run
with discovery off, which is the static-URL fallback. One Delivery dispatcher only, as V1 requires.
"""

import json
import re
from pathlib import Path

from . import memory
from .checks_login import ensure_signed_in
from .checks_management import Admin
from .checks_outages import accept, delivered
from .context import Context
from .poll import wait_until
from .run import DISCOVERY_SERVER

MANAGEMENT = "management-service"
CLIENTS = ("management-service", "ingestion-service", "delivery-service", "bff-service")
# Every 60 s each of Ingestion and Delivery syncs from Management; two rounds reach both instances.
SYNC_SECONDS = 200
# The BFF reads the registry every 10 s and LoadBalancer may keep the instances it found for another 35 s, so a
# registered instance is not yet one the BFF can call.
ROUTING_SECONDS = 120
REQUESTS = re.compile(r'^http_server_requests_seconds_count\{[^}]*uri="([^"]+)"[^}]*\} ([0-9.eE+]+)$', re.MULTILINE)


def _wget(ctx: Context, container: str, url: str, accept_json: bool = False) -> str:
    args = ["exec", container, "wget", "-q", "-O", "-"]
    if accept_json:
        args += ["--header", "Accept: application/json"]
    result = ctx.docker.run([*args, url], check=False)
    return result.stdout if result.returncode == 0 else ""


def _registered(ctx: Context) -> dict[str, int]:
    """Instances per application in Eureka, read inside the registry's container: it is never published."""
    answer = _wget(ctx, ctx.stack.container(DISCOVERY_SERVER), "http://127.0.0.1:8080/eureka/apps", accept_json=True)
    try:
        apps = json.loads(answer)["applications"]["application"]
    except (ValueError, KeyError, TypeError):
        return {}
    return {app["name"].lower(): len(app.get("instance", [])) for app in apps}


def _management_containers(ctx: Context) -> list[str]:
    names = ctx.docker.text("ps", "--format", "{{.Names}}", "--filter",
                            f"label=com.docker.compose.project={ctx.stack.project}", "--filter",
                            f"label=com.docker.compose.service={MANAGEMENT}")
    return sorted(names.split())


def _served(ctx: Context, container: str) -> dict[str, float]:
    """Requests one Management instance served so far: admin API (through the BFF) and internal API (the syncs)."""
    counts = {"admin": 0.0, "internal": 0.0}
    for uri, value in REQUESTS.findall(_wget(ctx, container, "http://127.0.0.1:8080/actuator/prometheus")):
        if uri.startswith("/api/management"):
            counts["admin"] += float(value)
        elif uri.startswith("/internal"):
            counts["internal"] += float(value)
    return counts


def start(ctx: Context, enabled: Path) -> None:
    ctx.stack.compose("--profile", "discovery", "up", "-d", "--no-build", "--no-deps", "--wait", DISCOVERY_SERVER,
                      timeout_seconds=300)
    ctx.stack.compose("up", "-d", "--no-build", "--no-deps", "--wait", "--scale", f"{MANAGEMENT}=2", *CLIENTS,
                      extra_env_file=enabled, timeout_seconds=600)
    registered = wait_until("both Management instances and the other services to register",
                            lambda: _registered(ctx), 120,
                            until=lambda apps: apps.get(MANAGEMENT) == 2 and all(apps.get(c) for c in CLIENTS))
    ctx.report.check("Y1", "the registry runs; two Management instances, Ingestion, Delivery and the BFF register",
                     registered.get(MANAGEMENT) == 2 and all(registered.get(c) for c in CLIENTS), registered)


def _probe_routing(ctx: Context, admin: Admin, containers: list[str]) -> tuple[list[int], list[float]]:
    """The statuses of a few BFF calls, and how many of them each Management instance served."""
    before = {c: _served(ctx, c)["admin"] for c in containers}
    statuses = sorted({admin.send("GET", "/projects").status for _ in range(4)})
    return statuses, [_served(ctx, c)["admin"] - before[c] for c in containers]


def _routes_to_all(probe: tuple[list[int], list[float]]) -> bool:
    statuses, calls = probe
    return statuses == [200] and all(n > 0 for n in calls)


def spread(ctx: Context, admin: Admin) -> None:
    containers = _management_containers(ctx)
    wait_until("the BFF to find both Management instances in the registry",
               lambda: _probe_routing(ctx, admin, containers), ROUTING_SECONDS, until=_routes_to_all,
               interval_seconds=2)
    before = {c: _served(ctx, c) for c in containers}
    statuses = {admin.send("GET", "/projects").status for _ in range(20)}
    after = {c: _served(ctx, c) for c in containers}
    admin_calls = {c: after[c]["admin"] - before[c]["admin"] for c in containers}
    ctx.report.check("Y2", "20 BFF calls to the admin API spread across both Management instances",
                     statuses == {200} and len(containers) == 2 and all(n > 0 for n in admin_calls.values()),
                     f"statuses {sorted(statuses)}, per instance {sorted(admin_calls.values())}")
    synced = wait_until("the configuration syncs to reach both instances",
                        lambda: {c: _served(ctx, c)["internal"] - before[c]["internal"] for c in containers},
                        SYNC_SECONDS, until=lambda calls: all(n > 0 for n in calls.values()), interval_seconds=10)
    ctx.report.check("Y3", "the services' configuration syncs reach both Management instances",
                     all(n > 0 for n in synced.values()), sorted(synced.values()))


def registry_down(ctx: Context, admin: Admin) -> None:
    memory.observe(ctx, "of the app and discovery profiles, with a second Management")
    ctx.stack.compose("--profile", "discovery", "stop", DISCOVERY_SERVER)
    statuses = {admin.send("GET", "/projects").status for _ in range(5)}
    ctx.report.check("Y4", "with Eureka stopped, the BFF still reaches Management from its cached registry",
                     statuses == {200}, sorted(statuses))
    accepted = accept(ctx, "Y5", "with Eureka stopped, a webhook is still accepted", "Y5")
    delivered(ctx, "Y5", "and delivered: its run SUCCEEDED and the destination received it", accepted,
              ctx.outbox(accepted.event_id)[0][0])


def run_discovery_checks(ctx: Context, state_dir: Path) -> None:
    enabled = state_dir / "discovery-enabled.env"
    enabled.write_text("HOOKFERRY_DISCOVERY_ENABLED=true\n", encoding="utf-8")
    admin = Admin(ctx, ensure_signed_in(ctx))
    start(ctx, enabled)
    spread(ctx, admin)
    registry_down(ctx, admin)
