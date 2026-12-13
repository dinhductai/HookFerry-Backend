"""Service-account tokens (R1, R2, R4, R7; M1-4): Ingestion and Delivery call Management's internal API with their
Keycloak tokens, and the shared internal token is gone. The operator's tokens are checked in checks_dashboard_tokens.

Tokens are asked for on Keycloak's admin port, as the services ask on the Compose network; each one is registered as a
secret at once, so it is redacted, refused in any argument and scanned for in every log. Management publishes no port:
its API is called from inside Ingestion's container with BusyBox nc, the request on standard input, so no token is ever
an argument.
"""

import json
import re
import time
from base64 import b64decode, b64encode
from datetime import datetime, timezone
from typing import Optional
from urllib.parse import urlencode

from .browser import SignInError, sign_in
from .checks_auth import DASHBOARD_PASSWORD_NAME, DASHBOARD_USER, expected_issuer, register_secret
from .context import Abort, Context
from .httpraw import request
from .poll import WaitTimeout, wait_until
from .secret_values import generate_token

TOKEN_PATH = "/auth/realms/hookferry/protocol/openid-connect/token"
INGESTION_VIEW = "/internal/v1/ingestion/endpoints"
DELIVERY_VIEW = "/internal/v1/delivery/endpoints"
UNAUTHENTICATED = "urn:hookferry:problem:unauthenticated"
DASHBOARD_EVENTS = "/api/delivery/events?limit=1"
TOKEN_SERVICES = ("ingestion", "delivery")
_STATUS = re.compile(r"^HTTP/1\.1 (\d{3}) ")
_PROBLEM_TYPE = re.compile(r'"type":"([^"]+)"')


def answer_of(raw: str) -> tuple[Optional[int], Optional[str]]:
    """(status, Problem Details type) of a raw HTTP/1.1 answer; None for what it does not hold."""
    status = _STATUS.match(raw)
    problem = _PROBLEM_TYPE.search(raw.partition("\r\n\r\n")[2])
    return (int(status.group(1)) if status else None), (problem.group(1) if problem else None)


def claims_of(token: str) -> dict:
    """The payload of a JWT, read without checking it: only to report what Keycloak put in it."""
    payload = token.split(".")[1]
    return json.loads(b64decode(payload + "=" * (-len(payload) % 4), altchars=b"-_"))


def service_token(ctx: Context, account: str) -> Optional[str]:
    """hookferry-<account>'s token, by the client-credentials grant with the run's secret, or None."""
    secret = ctx.values[f"HOOKFERRY_{account.upper()}_CLIENT_SECRET"]
    basic = b64encode(f"hookferry-{account}:{secret}".encode()).decode()
    admin_port = ctx.settings.port("keycloak_admin")
    response = request(admin_port, "POST", TOKEN_PATH, host=f"127.0.0.1:{admin_port}",
                       body=b"grant_type=client_credentials",
                       headers=["Content-Type: application/x-www-form-urlencoded", f"Authorization: Basic {basic}"])
    token = response.json().get("access_token") if response.status == 200 else None
    if token:
        register_secret(ctx, f"{account.upper()}_ACCESS_TOKEN", token)
    return token


def user_token(ctx: Context) -> Optional[str]:
    """The dashboard user's token from the realm's admin-cli client (audience account, no config.read), or None when
    the login checks have not set the user's password."""
    password = ctx.redactor.secrets.get(DASHBOARD_PASSWORD_NAME)
    if not password:
        return None
    admin_port = ctx.settings.port("keycloak_admin")
    body = urlencode({"client_id": "admin-cli", "grant_type": "password", "username": DASHBOARD_USER,
                      "password": password}).encode()
    response = request(admin_port, "POST", TOKEN_PATH, host=f"127.0.0.1:{admin_port}", body=body,
                       headers=["Content-Type: application/x-www-form-urlencoded"])
    token = response.json().get("access_token") if response.status == 200 else None
    if token:
        register_secret(ctx, "DASHBOARD_ACCESS_TOKEN", token)
    return token


def management_get(ctx: Context, target: str, authorization: Optional[str]) -> tuple[Optional[int], Optional[str]]:
    """A GET to Management from inside Ingestion's container, on the default network."""
    return internal_get(ctx, "management-service", target, authorization)


def internal_get(ctx: Context, service: str, target: str,
                 authorization: Optional[str]) -> tuple[Optional[int], Optional[str]]:
    """A GET to a service that publishes no port, from inside Ingestion's container, on the default network."""
    address = ctx.address(ctx.stack.container(service))
    lines = [f"GET {target} HTTP/1.1", f"Host: {address}:8080", "Connection: close"]
    if authorization is not None:
        lines.append(f"Authorization: {authorization}")
    message = ("\r\n".join(lines) + "\r\n\r\n").encode()
    result = ctx.docker.run(["exec", "-i", ctx.stack.container("ingestion-service"), "nc", "-w", "5", address, "8080"],
                            input_bytes=message, check=False, timeout_seconds=30)
    return answer_of(result.stdout)


def check_shared_token_gone(ctx: Context) -> None:
    holders = [service for service in ctx.stack.services()
               if any(item.split("=", 1)[0] == "HOOKFERRY_INTERNAL_TOKEN"
                      for item in ctx.stack.inspect(service)["Config"].get("Env") or [])]
    ctx.report.check("R1", "no container gets HOOKFERRY_INTERNAL_TOKEN, the shared token M1-4 removed", not holders,
                     holders)


def check_internal_api(ctx: Context) -> None:
    tokens = {account: service_token(ctx, account) for account in TOKEN_SERVICES}
    ctx.report.check("R4", "Keycloak issues both service accounts a token by the client-credentials grant",
                     all(tokens.values()), [account for account, token in tokens.items() if not token])
    if tokens["ingestion"]:
        claims = claims_of(tokens["ingestion"])
        audience = claims.get("aud") if isinstance(claims.get("aud"), list) else [claims.get("aud")]
        ctx.report.check("R4", "Ingestion's token names the public issuer, the audience hookferry-management and the "
                               "scope config.read, though Keycloak was asked on another address",
                         claims.get("iss") == expected_issuer(ctx.dashboard) and "hookferry-management" in audience
                         and "config.read" in str(claims.get("scope", "")).split(),
                         f"iss {claims.get('iss')}, aud {audience}, scope {claims.get('scope')}")
    refused = {
        "no token": management_get(ctx, INGESTION_VIEW, None),
        "a value shaped like the old shared token": management_get(ctx, INGESTION_VIEW, f"Bearer {generate_token()}"),
    }
    user = user_token(ctx)
    if user:
        refused["the dashboard user's token (audience account)"] = management_get(ctx, INGESTION_VIEW, f"Bearer {user}")
    else:
        ctx.report.info("R4: no dashboard user's token: the login checks did not run, so its refusal is not checked")
    ctx.report.check("R4", f"Management's internal API answers 401 unauthenticated to {', '.join(refused)}",
                     all(answer == (401, UNAUTHENTICATED) for answer in refused.values()), refused)
    for account, view in (("ingestion", INGESTION_VIEW), ("delivery", DELIVERY_VIEW)):
        token = tokens[account]
        status = management_get(ctx, view, f"Bearer {token}")[0] if token else None
        ctx.report.check("R4", f"{account.capitalize()}'s token reads its view of the endpoints ({view}): 200",
                         status == 200, status)


LOG_POLL_SECONDS = 3


def _logs_since(ctx: Context, service: str, since: str) -> str:
    result = ctx.docker.run(["logs", "--since", since, ctx.stack.container(service)], check=False)
    return result.stdout + result.stderr


def _logged(ctx: Context, service: str, since: str, text: str, timeout_seconds: float) -> bool:
    """Whether the service's log since then holds the text, within the timeout."""
    try:
        return wait_until(f"{service} to log {text}", lambda: text in _logs_since(ctx, service, since), timeout_seconds,
                          until=bool, interval_seconds=LOG_POLL_SECONDS)
    except WaitTimeout:
        return False


def keycloak_down(ctx: Context, accept, delivered, wait_stopped, wait_health) -> None:
    """R7: Keycloak stopped. First the dashboard: a session whose access token is still valid keeps reading the API,
    since Delivery checks the token with the keys it already has (M1-4). Then the three services restarted without
    Keycloak, so no token or key is cached. Webhooks are still accepted and delivered from the configuration copies;
    the sync logs its token failure and recovers once Keycloak is back."""
    keycloak = ctx.stack.container("keycloak")
    password = ctx.redactor.secrets.get(DASHBOARD_PASSWORD_NAME)
    # A new session, so its token lasts 5 minutes, longer than the BFF's 60 seconds of refresh margin; its first
    # request has Delivery fetch Keycloak's keys, if it had not yet.
    try:
        browser = sign_in(ctx.dashboard, DASHBOARD_USER, password).browser if password else None
    except SignInError as error:
        raise Abort(f"the dashboard user could not sign in before Keycloak was stopped: {error}") from error
    warm = browser.send("GET", DASHBOARD_EVENTS).status if browser else None
    ctx.docker.run(["stop", keycloak])
    try:
        wait_stopped(ctx, "keycloak")
        if browser is None:
            ctx.report.info("R7: the login checks did not run, so the dashboard without Keycloak is not checked")
        else:
            during = browser.send("GET", DASHBOARD_EVENTS, correlation_id=ctx.correlation_id("R7-dashboard")).status
            ctx.report.check("R7", "Keycloak stopped: the dashboard API keeps answering a session whose token is still "
                                   "valid", warm == 200 and during == 200, f"before {warm}, during {during}")
        restarted = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        services = ("management-service", "ingestion-service", "delivery-service")
        for service in services:
            ctx.docker.run(["restart", ctx.stack.container(service)], timeout_seconds=120)
        healthy = [wait_health(ctx, service, 240) for service in services]  # a timeout stops the phase
        ctx.report.check("R7", "Keycloak stopped: Management, Ingestion and Delivery start again and become healthy",
                         healthy == ["running healthy"] * 3, healthy)
        for service in ("ingestion-service", "delivery-service"):
            logged = _logged(ctx, service, restarted, '"reason":"TOKEN_UNAVAILABLE"', 120)
            ctx.report.check("R7", f"{service}'s sync logs TOKEN_UNAVAILABLE and keeps its configuration copy",
                             logged)
        accepted = accept(ctx, "R7", "Keycloak stopped: a webhook is still accepted", "R7")
        found = wait_until("the outbox record to be dispatched", lambda: ctx.outbox(accepted.event_id), 30,
                           until=lambda rows: [s for _, s in rows] == ["DISPATCHED"])
        delivered(ctx, "R7", "the event is still delivered", accepted, found[0][0])
    finally:
        back = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        ctx.docker.run(["start", keycloak])  # also when a check above stopped the phase: later phases need Keycloak
        wait_health(ctx, "keycloak", 300)
    started = time.monotonic()
    for service in ("ingestion-service", "delivery-service"):
        synced = _logged(ctx, service, back, "Configuration replica reconciled", 180)
        ctx.report.check("R7", f"Keycloak back: {service}'s next sync succeeds", synced)
    ctx.report.info(f"OBSERVE the syncs recovered within {time.monotonic() - started:.0f} s of Keycloak being healthy")


def run_token_checks(ctx: Context) -> None:
    check_shared_token_gone(ctx)
    check_internal_api(ctx)
