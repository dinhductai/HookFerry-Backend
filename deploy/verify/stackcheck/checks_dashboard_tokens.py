"""The operator's tokens (R3-R6, M1-4): Delivery reads them as a resource server, and the BFF relays and refreshes them.

What needs Keycloak's administrator is done through its admin API on the admin port, as hookferry-admin: the run
completes the administrator's first sign-in there, as the owner does once, and chooses the new password. Only this
disposable stack is changed, and every change is undone before the checks end:
  - a temporary user without the role hookferry-admin, to show the BFF and Delivery refuse it (R3, R5);
  - the BFF client's password grant, on for the moment the run asks for the users' tokens as the BFF's client, so each
    token carries exactly the audiences and roles the BFF's do (R3, R4);
  - the realm's access tokens shortened to 30 seconds, so the BFF must refresh before every relay (R6).

Every password and token is registered as a secret the moment it exists, so it is redacted, refused in any argument
and scanned for in every log. Delivery publishes no port: its API is called from inside Ingestion's container, like
Management's.
"""

import json
import secrets as random
import time
from base64 import b64encode, urlsafe_b64encode
from contextlib import contextmanager
from hashlib import sha256
from typing import Iterator, Optional
from urllib.parse import quote, urlencode

from .browser import Browser, SignInError, sign_in, through_keycloak
from .checks_auth import (ADMIN, ADMIN_PASSWORD_NAME, DASHBOARD_PASSWORD_NAME, DASHBOARD_USER, password_grant,
                          register_secret, token_error)
from .checks_flow import relayed_by_bff
from .checks_tokens import (INGESTION_VIEW, TOKEN_PATH, UNAUTHENTICATED, claims_of, internal_get, management_get,
                            service_token)
from .context import Abort, Context
from .httpraw import Response, request
from .poll import ConditionBroken, WaitTimeout, holds_for, wait_until
from .secret_values import generate_password

ADMIN_NEW_PASSWORD_NAME = "KEYCLOAK_ADMIN_NEW_PASSWORD"
ROLELESS_USER = "test-only-no-role"
ROLELESS_PASSWORD_NAME = "ROLELESS_USER_PASSWORD"
ADMIN_ROLE = "hookferry-admin"
FORBIDDEN = "urn:hookferry:problem:forbidden"
EVENTS = "/api/delivery/events?limit=1"
SHORT_LIFESPAN_SECONDS = 30


# --------------------------------------------------------------------------------------------------------------------
# Keycloak's administrator


def _admin_password(ctx: Context) -> str:
    """hookferry-admin's own password: chosen by the run at the administrator's first sign-in on the admin port."""
    secrets = ctx.redactor.secrets
    if ADMIN_NEW_PASSWORD_NAME in secrets:
        return secrets[ADMIN_NEW_PASSWORD_NAME]
    one_time = secrets.get(ADMIN_PASSWORD_NAME)
    if not one_time:
        raise Abort(f"install.sh printed no password for {ADMIN} in this run")
    new_password = generate_password()
    register_secret(ctx, ADMIN_NEW_PASSWORD_NAME, new_password)
    port = ctx.settings.port("keycloak_admin")
    browser = Browser(port, host_name="127.0.0.1")
    console = "/auth/admin/master/console/"
    verifier = random.token_urlsafe(48)
    challenge = urlsafe_b64encode(sha256(verifier.encode()).digest()).rstrip(b"=").decode()
    query = urlencode({"client_id": "security-admin-console", "redirect_uri": f"{browser.origin}{console}",
                       "response_type": "code", "scope": "openid", "state": random.token_urlsafe(16),
                       "nonce": random.token_urlsafe(16), "code_challenge": challenge,
                       "code_challenge_method": "S256"})
    through_keycloak(browser, f"/auth/realms/master/protocol/openid-connect/auth?{query}", ADMIN, one_time,
                     new_password, back_to=console)
    return new_password


def admin_api(ctx: Context, method: str, path: str, body: Optional[dict] = None) -> tuple[Optional[int], object]:
    """(status, JSON) of a call to the hookferry realm's admin API, with a new administrator's token each time: the
    master realm's tokens last only a minute."""
    response = password_grant(ctx, ADMIN, _admin_password(ctx))
    token = response.json().get("access_token") if response.status == 200 else None
    if not token:
        raise Abort(f"{ADMIN} could not sign in on the admin port: {token_error(response)}")
    register_secret(ctx, "KEYCLOAK_ADMIN_ACCESS_TOKEN", token)
    port = ctx.settings.port("keycloak_admin")
    headers = [f"Authorization: Bearer {token}"]
    data = None
    if body is not None:
        data = json.dumps(body).encode()
        headers.append("Content-Type: application/json")
    answer = request(port, method, f"/auth/admin/realms/hookferry{path}", host=f"127.0.0.1:{port}", headers=headers,
                     body=data)
    try:
        value = json.loads(answer.body) if answer.body else None
    except ValueError:
        value = None
    return answer.status, value


def _admin(ctx: Context, method: str, path: str, body: Optional[dict] = None) -> object:
    status, value = admin_api(ctx, method, path, body)
    if status not in (200, 201, 204):
        raise Abort(f"Keycloak's admin API answered {method} {path.split('?', 1)[0]} with {status}")
    return value


def _id_of(ctx: Context, kind: str, query: str) -> str:
    found = _admin(ctx, "GET", f"/{kind}?{query}")
    if not isinstance(found, list) or len(found) != 1:
        raise Abort(f"Keycloak's admin API found {len(found) if isinstance(found, list) else 'no'} {kind} for {query}")
    return found[0]["id"]


def _user_id(ctx: Context, username: str) -> str:
    return _id_of(ctx, "users", f"username={quote(username)}&exact=true")


@contextmanager
def _roleless_user(ctx: Context) -> Iterator[str]:
    """A temporary user of the hookferry realm with the realm's default roles only; deleted afterwards."""
    password = generate_password()
    register_secret(ctx, ROLELESS_PASSWORD_NAME, password)
    _admin(ctx, "POST", "/users", {"username": ROLELESS_USER, "enabled": True,
                                   "credentials": [{"type": "password", "value": password, "temporary": False}]})
    user_id = _user_id(ctx, ROLELESS_USER)
    try:
        yield password
    finally:
        _admin(ctx, "DELETE", f"/users/{user_id}")


@contextmanager
def _bff_password_grant(ctx: Context) -> Iterator[None]:
    """The BFF client's password grant (Keycloak's direct access grants), on for the moment, then off again."""
    client_id = _id_of(ctx, "clients", "clientId=hookferry-bff")
    _admin(ctx, "PUT", f"/clients/{client_id}", {"directAccessGrantsEnabled": True})
    try:
        yield
    finally:
        _admin(ctx, "PUT", f"/clients/{client_id}", {"directAccessGrantsEnabled": False})


def _bff_token(ctx: Context, username: str, password: str, name: str) -> Response:
    """A user's token as the BFF's client gets it at sign-in: the same audiences, roles and lifespan."""
    secret = ctx.values["HOOKFERRY_BFF_CLIENT_SECRET"]
    basic = b64encode(f"hookferry-bff:{secret}".encode()).decode()
    port = ctx.settings.port("keycloak_admin")
    body = urlencode({"grant_type": "password", "scope": "openid", "username": username, "password": password})
    response = request(port, "POST", TOKEN_PATH, host=f"127.0.0.1:{port}", body=body.encode(),
                       headers=["Content-Type: application/x-www-form-urlencoded", f"Authorization: Basic {basic}"])
    token = response.json().get("access_token") if response.status == 200 else None
    if token:
        register_secret(ctx, name, token)
    return response


# --------------------------------------------------------------------------------------------------------------------
# R3, R4: Delivery's query API as a resource server


def delivery_get(ctx: Context, authorization: Optional[str]) -> tuple[Optional[int], Optional[str]]:
    return internal_get(ctx, "delivery-service", EVENTS, authorization)


def check_delivery_tokens(ctx: Context, roleless_password: str) -> None:
    with _bff_password_grant(ctx):
        operator = _bff_token(ctx, DASHBOARD_USER, ctx.redactor.secrets[DASHBOARD_PASSWORD_NAME],
                              "OPERATOR_ACCESS_TOKEN").json().get("access_token")
        roleless = _bff_token(ctx, ROLELESS_USER, roleless_password, "ROLELESS_ACCESS_TOKEN").json().get("access_token")
    refused = _bff_token(ctx, DASHBOARD_USER, ctx.redactor.secrets[DASHBOARD_PASSWORD_NAME], "UNEXPECTED_TOKEN")
    ctx.report.check("R3", "the BFF client's password grant, on only while the run asked for two tokens, is off again",
                     refused.status == 400 and refused.json().get("error") == "unauthorized_client",
                     f"{refused.status} {refused.json().get('error')}")
    if not operator or not roleless:
        ctx.report.check("R3", "Keycloak issues the operator and the user without the role a token as the BFF's client",
                         False, {"operator": bool(operator), "no role": bool(roleless)})
        return
    claims = claims_of(operator)
    audience = claims.get("aud") if isinstance(claims.get("aud"), list) else [claims.get("aud")]
    roles = (claims.get("realm_access") or {}).get("roles", [])
    ctx.report.check("R3", "the operator's token names Delivery and Management as audiences, carries the role "
                           "hookferry-admin, and no config.read",
                     {"hookferry-delivery", "hookferry-management"} <= set(audience) and ADMIN_ROLE in roles
                     and "config.read" not in str(claims.get("scope", "")).split(),
                     f"aud {audience}, roles {roles}, scope {claims.get('scope')}")
    delivery_account = service_token(ctx, "delivery")
    refused = {"no token": delivery_get(ctx, None)}
    if delivery_account:
        refused["Delivery's own service-account token"] = delivery_get(ctx, f"Bearer {delivery_account}")
    ctx.report.check("R3", f"Delivery's query API answers 401 unauthenticated to {', '.join(refused)}",
                     all(answer == (401, UNAUTHENTICATED) for answer in refused.values()), refused)
    answer = delivery_get(ctx, f"Bearer {roleless}")
    ctx.report.check("R3", "Delivery's query API answers 403 forbidden to a valid token without the role",
                     answer == (403, FORBIDDEN), answer)
    answer = delivery_get(ctx, f"Bearer {operator}")
    ctx.report.check("R3", "Delivery's query API answers the operator's token: 200", answer[0] == 200, answer)
    answer = management_get(ctx, INGESTION_VIEW, f"Bearer {operator}")
    ctx.report.check("R4", "Management's internal API answers 403 forbidden to the operator's token (no config.read)",
                     answer == (403, FORBIDDEN), answer)


# --------------------------------------------------------------------------------------------------------------------
# R5: the BFF checks the role itself


def check_roleless_sign_in(ctx: Context, roleless_password: str) -> None:
    try:
        browser = sign_in(ctx.dashboard, ROLELESS_USER, roleless_password).browser
    except SignInError as error:
        ctx.report.check("R5", "a user without the role signs in through the BFF", False, str(error))
        return
    session = browser.send("GET", "/api/session")
    roles = session.json().get("roles")
    ctx.report.check("R5", "a user without the role signs in through the BFF, and the session shows no hookferry-admin",
                     session.status == 200 and isinstance(roles, list) and ADMIN_ROLE not in roles,
                     f"{session.status} {roles}")
    cid = ctx.correlation_id("R5-no-role")
    response = browser.send("GET", EVENTS, correlation_id=cid)
    ctx.report.check("R5", "the dashboard API answers that user 403 forbidden, with the correlation ID",
                     response.status == 403 and response.json().get("type") == FORBIDDEN
                     and response.json().get("correlationId") == cid, response.status)
    try:  # the BFF writes its relay line as it answers: none may appear
        holds_for("no relay line for the refused request", lambda: relayed_by_bff(ctx, cid), 5,
                  lambda lines: not lines)
        relayed = []
    except ConditionBroken as broken:
        relayed = str(broken)
    ctx.report.check("R5", "the BFF relayed nothing to Delivery for it (no relay line in its log)", not relayed,
                     relayed)


# --------------------------------------------------------------------------------------------------------------------
# R6: refreshed tokens, and a Keycloak session ended by the administrator


def _relayed(ctx: Context, browser: Browser, name: str) -> tuple[Optional[int], list[tuple]]:
    cid = ctx.correlation_id(name)
    status = browser.send("GET", EVENTS, correlation_id=cid).status
    if status != 200:
        return status, []
    return status, wait_until(f"the BFF's relay line for {name}", lambda: relayed_by_bff(ctx, cid), 30)


def check_refresh_and_revocation(ctx: Context) -> None:
    before = _admin(ctx, "GET", "")
    lifespan = before.get("accessTokenLifespan") if isinstance(before, dict) else None
    _admin(ctx, "PUT", "", {"accessTokenLifespan": SHORT_LIFESPAN_SECONDS})
    try:
        browser = sign_in(ctx.dashboard, DASHBOARD_USER, ctx.redactor.secrets[DASHBOARD_PASSWORD_NAME]).browser
        first = _relayed(ctx, browser, "R6-refresh-1")
        expired = time.monotonic() + SHORT_LIFESPAN_SECONDS + 5  # every token issued so far has expired by then
        wait_until("the session's tokens to expire", time.monotonic, SHORT_LIFESPAN_SECONDS + 10,
                   until=lambda now: now >= expired)
        later = _relayed(ctx, browser, "R6-refresh-2")
        ctx.report.check("R6", f"with {SHORT_LIFESPAN_SECONDS}-second access tokens, the dashboard API keeps answering, "
                               "also after the last token expired, and the BFF logs tokenRefreshed: true",
                         [first[0], later[0]] == [200, 200]
                         and all(len(lines) == 1 and lines[0][3] is True for lines in (first[1], later[1])),
                         f"{first} {later}")
        _admin(ctx, "POST", f"/users/{_user_id(ctx, DASHBOARD_USER)}/logout")
        ended = browser.send("GET", EVENTS, correlation_id=ctx.correlation_id("R6-ended"))
        session = browser.send("GET", "/api/session")
        ctx.report.check("R6", "after the administrator ends the operator's Keycloak sessions, the next API call gets "
                               "401 unauthenticated, and so does /api/session",
                         ended.status == 401 and ended.json().get("type") == UNAUTHENTICATED and session.status == 401,
                         f"{ended.status} {ended.json().get('type')}, session {session.status}")
    finally:
        ctx.browser = None  # the operator's other sessions ended too: the next phase signs in again
        _admin(ctx, "PUT", "", {"accessTokenLifespan": lifespan})
    restored = _admin(ctx, "GET", "")
    ctx.report.check("R6", "the realm's access-token lifespan is restored",
                     isinstance(restored, dict) and restored.get("accessTokenLifespan") == lifespan == 300,
                     restored.get("accessTokenLifespan") if isinstance(restored, dict) else restored)


def run_dashboard_token_checks(ctx: Context) -> None:
    if DASHBOARD_PASSWORD_NAME not in ctx.redactor.secrets:
        ctx.report.check("R3", "the dashboard user's password is known (the login checks ran)", False)
        return
    try:
        _admin_password(ctx)
    except (Abort, SignInError) as error:
        ctx.report.check("A6", f"{ADMIN} completes the first sign-in on the admin port, choosing a new password", False,
                         str(error))
        return
    ctx.report.check("A6", f"{ADMIN} completes the first sign-in on the admin port, choosing a new password", True)
    try:
        with _roleless_user(ctx) as roleless_password:
            check_delivery_tokens(ctx, roleless_password)
            check_roleless_sign_in(ctx, roleless_password)
        check_refresh_and_revocation(ctx)
    except (Abort, SignInError, WaitTimeout) as error:
        # Reported, not raised: the later phases need no change these checks make, and each one is undone in a finally.
        ctx.report.check("R6", "the operator's token checks could finish", False, f"{type(error).__name__}: {error}")
