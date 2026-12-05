"""Keycloak (A1-A7, M1-2): the first administrator, the issuer, brute-force detection, and what the edge exposes.

Nothing uses Keycloak yet (login is M1-3, tokens M1-4), so these checks read Keycloak itself: its database as the
PostgreSQL superuser, its token endpoint on the admin port, and its discovery document through the edge and from inside
the BFF's container. The administrator's one-time password is read from install.sh's output, kept only in the redactor
and never printed.
"""

import os
import re
from pathlib import Path
from typing import Optional
from urllib.parse import urlencode

from .context import KEYCLOAK_DB, Context
from .docker import Completed
from .httpraw import Response, request
from .secret_values import SECRET_NAMES, variants

INSTALL_SCRIPT = Path("deploy") / "keycloak" / "install.sh"
ADMIN = "hookferry-admin"
ADMIN_PASSWORD_NAME = "KEYCLOAK_ADMIN_PASSWORD"
ISSUER_HOST = "hookferry.localhost"
_ONE_TIME_PASSWORD = re.compile(r"^One-time password[^:]*: (\S+)$", re.MULTILINE)

# Through the edge, every path but the hookferry realm and the static resources is refused (Keycloak's reverse-proxy
# guide): the admin console and API, the master realm, health, metrics and the rest of /auth.
REFUSED_PATHS = ("/auth", "/auth/", "/auth/admin/", "/auth/admin/master/console/", "/auth/admin/realms/hookferry",
                 "/auth/realms/master/.well-known/openid-configuration", "/auth/realms/master/protocol/openid-connect/token",
                 "/auth/health", "/auth/health/ready", "/auth/metrics", "/auth/js/keycloak.js", "/AUTH/realms/hookferry/",
                 "/auth/realms/hookferry", "/auth/resources", "/Auth/admin/")


def one_time_password(output: str) -> Optional[str]:
    """The password install.sh printed, or None when it printed none or more than one."""
    found = _ONE_TIME_PASSWORD.findall(output)
    return found[0] if len(found) == 1 else None


def expected_issuer(port: int) -> str:
    return f"http://{ISSUER_HOST}:{port}/auth/realms/hookferry"


def token_error(response: Response) -> str:
    """What the token endpoint said: its error description, or the status when it said nothing in JSON."""
    return response.json().get("error_description") or f"status {response.status}"


def install(ctx: Context) -> Completed:
    """Runs install.sh. A one-time password it printed is registered at once, whichever phase ran it: from then on it is
    redacted, refused in any argument, scanned for in the logs, and masked in a GitHub Actions log."""
    result = ctx.docker.script(str(ctx.repo_root / INSTALL_SCRIPT), ctx.stack.compose_command(), timeout_seconds=900)
    password = one_time_password(result.stdout)
    if password:
        ctx.redactor.secrets[ADMIN_PASSWORD_NAME] = password
        if os.environ.get("GITHUB_ACTIONS") == "true":
            for form in variants(password):
                print(f"::add-mask::{form}", flush=True)  # the runner hides this line and every later occurrence
    return result


def password_grant(ctx: Context, username: str, password: str) -> Response:
    """A token request on the admin port, as Keycloak's admin-cli client: what the sign-in form checks, without it."""
    body = urlencode({"client_id": "admin-cli", "grant_type": "password", "username": username,
                      "password": password}).encode()
    return request(ctx.settings.port("keycloak_admin"), "POST", "/auth/realms/master/protocol/openid-connect/token",
                   host=f"127.0.0.1:{ctx.settings.port('keycloak_admin')}", body=body,
                   headers=["Content-Type: application/x-www-form-urlencoded"])


def users(ctx: Context) -> list[str]:
    """realm/username of every account, service accounts included."""
    return ctx.stack.psql(KEYCLOAK_DB, "select r.name || '/' || u.username from user_entity u join realm r "
                                       "on r.id = u.realm_id order by 1").splitlines()


def check_install(ctx: Context) -> None:
    result = install(ctx)
    password = one_time_password(result.stdout)
    output = result.stdout + result.stderr
    ctx.report.check("A1", f"install.sh created {ADMIN} and printed its one-time password once, to standard output",
                     result.returncode == 0 and password is not None and output.count(password) == 1,
                     f"exit {result.returncode}")
    ctx.report.check("A1", "install.sh's output holds no generated secret",
                     not ctx.redactor.find(output, SECRET_NAMES))
    accounts = users(ctx)
    ctx.report.check("A1", f"the only accounts: {ADMIN} in master, and the two service accounts in hookferry (the "
                           "temporary bootstrap account is gone)",
                     accounts == ["hookferry/service-account-hookferry-delivery",
                                  "hookferry/service-account-hookferry-ingestion", f"master/{ADMIN}"], accounts)
    actions = ctx.stack.psql(KEYCLOAK_DB, "select a.required_action from user_required_action a join user_entity u "
                                          f"on u.id = a.user_id where u.username = '{ADMIN}'").splitlines()
    ctx.report.check("A1", f"{ADMIN} must change the password at the first sign-in", actions == ["UPDATE_PASSWORD"],
                     actions)
    if password:
        error = token_error(password_grant(ctx, ADMIN, password))
        ctx.report.check("A3", f"{ADMIN}'s one-time password signs in only to the password change",
                         error == "Account is not fully set up", error)
    again = install(ctx)
    ctx.report.check("A1", "install.sh run again changes nothing",
                     again.returncode == 0 and f"{ADMIN} already exists" in again.stdout and users(ctx) == accounts
                     and one_time_password(again.stdout) is None, f"exit {again.returncode}")


def check_no_default_credentials(ctx: Context) -> None:
    attempts = {f"{user}/{password}": token_error(password_grant(ctx, user, password))
                for user, password in (("admin", "admin"), ("admin", "password"), ("keycloak", "keycloak"),
                                       (ADMIN, "admin"), ("temp-admin", "admin"))}
    refused = all(error == "Invalid user credentials" for error in attempts.values())
    ctx.report.check("A3", "no default credentials: admin, keycloak, temp-admin and a guessed password are refused",
                     refused, attempts)


def check_brute_force(ctx: Context) -> None:
    rows = ctx.stack.psql(KEYCLOAK_DB, "select r.name || ' ' || a.name || '=' || a.value from realm_attribute a join "
                                       "realm r on r.id = a.realm_id where a.name in ('bruteForceProtected', "
                                       "'permanentLockout', 'failureFactor') order by 1").splitlines()
    expected = [f"{realm} {setting}" for realm in ("hookferry", "master")
                for setting in ("bruteForceProtected=true", "failureFactor=5", "permanentLockout=false")]
    ctx.report.check("A2", "brute-force detection is on in both realms: a temporary lockout after 5 failures",
                     sorted(rows) == sorted(expected), rows)
    policies = ctx.stack.psql(KEYCLOAK_DB, "select name || ' ' || coalesce(password_policy, '') from realm "
                                           "order by 1").splitlines()
    ctx.report.check("A2", "both realms require passwords of at least 12 characters",
                     len(policies) == 2 and all("length(12)" in policy for policy in policies), policies)


def check_issuer(ctx: Context) -> None:
    expected = expected_issuer(ctx.dashboard)
    discovery = "/auth/realms/hookferry/.well-known/openid-configuration"
    from_host = request(ctx.dashboard, "GET", discovery, host=f"{ISSUER_HOST}:{ctx.dashboard}").json().get("issuer")
    bff = ctx.stack.container("bff-service")
    inside = ctx.docker.run(["exec", bff, "wget", "-qO-", f"http://{ISSUER_HOST}:{ctx.dashboard}{discovery}"],
                            check=False)
    from_bff = Response(200, [], inside.stdout.encode()).json().get("issuer") if inside.returncode == 0 else None
    admin_port = ctx.settings.port("keycloak_admin")
    direct = request(admin_port, "GET", discovery, host=f"127.0.0.1:{admin_port}").json().get("issuer")
    ctx.report.check("A4", f"the discovery document shows the same issuer {expected} through the edge from this "
                           "machine, from inside the BFF's container, and on the admin port",
                     from_host == from_bff == direct == expected, f"{from_host} | {from_bff} | {direct}")


def check_edge_routes(ctx: Context) -> None:
    host = f"{ISSUER_HOST}:{ctx.dashboard}"
    refused = {path: request(ctx.dashboard, "GET", path, host=host).status for path in REFUSED_PATHS}
    ctx.report.check("A5", f"{len(REFUSED_PATHS)} admin, master-realm, health, metrics and other /auth paths get the "
                           "edge's 404", set(refused.values()) == {404}, {p: s for p, s in refused.items() if s != 404})
    keys = request(ctx.dashboard, "GET", "/auth/realms/hookferry/protocol/openid-connect/certs", host=host)
    query = urlencode({"client_id": "hookferry-bff", "response_type": "code", "scope": "openid",
                       "redirect_uri": f"http://{host}/login/oauth2/code/keycloak",
                       "code_challenge": "A" * 43, "code_challenge_method": "S256"})
    sign_in = request(ctx.dashboard, "GET", f"/auth/realms/hookferry/protocol/openid-connect/auth?{query}", host=host)
    resources = sorted(set(re.findall(r'(/auth/resources/[^"\'?\s]+\.css)', sign_in.body.decode("utf-8", "replace"))))
    style = request(ctx.dashboard, "GET", resources[0], host=host) if resources else None
    ctx.report.check("A5", "through the edge: the realm's keys, its sign-in page for the BFF client, and the page's "
                           "stylesheet answer 200",
                     keys.status == 200 and sign_in.status == 200 and style is not None and style.status == 200,
                     f"keys {keys.status}, sign-in {sign_in.status}, style {style.status if style else 'none found'}")
    put = request(ctx.dashboard, "PUT", "/auth/realms/hookferry/", host=host, body=b"")
    ctx.report.check("A5", "another method on the realm route gets 405, naming GET, HEAD and POST",
                     put.status == 405 and put.first("allow") == "GET, HEAD, POST", f"{put.status} {put.first('allow')}")
    for name in ("localhost", "127.0.0.1", ISSUER_HOST):
        page = request(ctx.dashboard, "GET", "/", host=f"{name}:{ctx.dashboard}")
        ctx.report.check("A5", f"the dashboard answers for Host {name}", page.status == 200, page.status)


def check_admin_console(ctx: Context) -> None:
    admin_port = ctx.settings.port("keycloak_admin")
    console = request(admin_port, "GET", "/auth/admin/", host=f"127.0.0.1:{admin_port}")
    location = console.first("location") or ""
    ctx.report.check("A6", f"the admin console answers on 127.0.0.1:{admin_port} only",
                     console.status == 302 and location.startswith(f"http://127.0.0.1:{admin_port}/auth/admin/master/"),
                     f"{console.status} {location}")


def check_install_after_recreation(ctx: Context) -> None:
    """A7, from the persistence phase: after down and up, the administrator is kept and install.sh changes nothing."""
    again = install(ctx)
    ctx.report.check("A7", f"after down and up, {ADMIN} still exists and install.sh changes nothing",
                     again.returncode == 0 and f"{ADMIN} already exists" in again.stdout, f"exit {again.returncode}")


def run_auth_checks(ctx: Context) -> None:
    check_install(ctx)
    check_no_default_credentials(ctx)
    check_brute_force(ctx)
    check_issuer(ctx)
    check_edge_routes(ctx)
    check_admin_console(ctx)
