"""Keycloak (A1-A7, M1-2): the first administrator, the dashboard user (M1-3), the issuer, brute-force detection, and
what the edge exposes.

These checks read Keycloak itself: its database as the PostgreSQL superuser, its token endpoint on the admin port, and
its discovery document through the edge and from inside the BFF's container. The sign-in through the BFF is checked in
checks_login. The one-time passwords are read from install.sh's output, kept only in the redactor and never printed.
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
DASHBOARD_USER = "operator"  # install.sh's default: the run sets no HOOKFERRY_DASHBOARD_USERNAME
DASHBOARD_ONE_TIME_PASSWORD_NAME = "DASHBOARD_ONE_TIME_PASSWORD"
DASHBOARD_PASSWORD_NAME = "DASHBOARD_PASSWORD"  # the one the run chooses at the first sign-in
ISSUER_HOST = "hookferry.localhost"
_ONE_TIME_PASSWORD = re.compile(r"^One-time password of (\S+) [^:]*: (\S+)$", re.MULTILINE)
_PASSWORD_NAMES = {ADMIN: ADMIN_PASSWORD_NAME, DASHBOARD_USER: DASHBOARD_ONE_TIME_PASSWORD_NAME}

# Through the edge, every path but the hookferry realm and the static resources is refused (Keycloak's reverse-proxy
# guide): the admin console and API, the master realm, health, metrics and the rest of /auth.
REFUSED_PATHS = ("/auth", "/auth/", "/auth/admin/", "/auth/admin/master/console/", "/auth/admin/realms/hookferry",
                 "/auth/realms/master/.well-known/openid-configuration", "/auth/realms/master/protocol/openid-connect/token",
                 "/auth/health", "/auth/health/ready", "/auth/metrics", "/auth/js/keycloak.js", "/AUTH/realms/hookferry/",
                 "/auth/realms/hookferry", "/auth/resources", "/Auth/admin/")


def one_time_password(output: str, account: str = ADMIN) -> Optional[str]:
    """The password install.sh printed for the account, or None when it printed none or more than one."""
    found = [password for name, password in _ONE_TIME_PASSWORD.findall(output) if name == account]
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
    for account, name in _PASSWORD_NAMES.items():
        password = one_time_password(result.stdout, account)
        if password:
            register_secret(ctx, name, password)
    return result


def register_secret(ctx: Context, name: str, value: str) -> None:
    """From now on redacted, refused in any argument, scanned for in the logs, and masked in a GitHub Actions log."""
    ctx.redactor.secrets[name] = value
    if os.environ.get("GITHUB_ACTIONS") == "true":
        for form in variants(value):
            print(f"::add-mask::{form}", flush=True)  # the runner hides this line and every later occurrence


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
    dashboard_password = one_time_password(result.stdout, DASHBOARD_USER)
    ctx.report.check("A1", f"install.sh created the dashboard user {DASHBOARD_USER} and printed its one-time password "
                           "once, to standard output (M1-3)",
                     dashboard_password is not None and output.count(dashboard_password) == 1)
    ctx.report.check("A1", "install.sh's output holds no generated secret",
                     not ctx.redactor.find(output, SECRET_NAMES))
    accounts = users(ctx)
    ctx.report.check("A1", f"the only accounts: {ADMIN} in master, the dashboard user and the two service accounts in "
                           "hookferry (the temporary bootstrap account is gone)",
                     accounts == [f"hookferry/{DASHBOARD_USER}", "hookferry/service-account-hookferry-delivery",
                                  "hookferry/service-account-hookferry-ingestion", f"master/{ADMIN}"], accounts)
    for account in (ADMIN, DASHBOARD_USER):
        actions = ctx.stack.psql(KEYCLOAK_DB, "select a.required_action from user_required_action a join user_entity u "
                                              f"on u.id = a.user_id where u.username = '{account}'").splitlines()
        ctx.report.check("A1", f"{account} must change the password at the first sign-in",
                         actions == ["UPDATE_PASSWORD"], actions)
    roles = ctx.stack.psql(KEYCLOAK_DB, "select k.name from user_role_mapping m join user_entity u on u.id = m.user_id "
                                        "join keycloak_role k on k.id = m.role_id join realm r on r.id = u.realm_id "
                                        f"where r.name = 'hookferry' and u.username = '{DASHBOARD_USER}' "
                                        "and k.name = 'hookferry-admin'").splitlines()
    ctx.report.check("A1", f"{DASHBOARD_USER} has the realm role hookferry-admin", roles == ["hookferry-admin"], roles)
    check_client_settings(ctx)
    if password:
        error = token_error(password_grant(ctx, ADMIN, password))
        ctx.report.check("A3", f"{ADMIN}'s one-time password signs in only to the password change",
                         error == "Account is not fully set up", error)
    again = install(ctx)
    ctx.report.check("A1", "install.sh run again keeps every account and prints no password",
                     again.returncode == 0 and f"{ADMIN} already exists" in again.stdout
                     and f"{DASHBOARD_USER} already exists" in again.stdout and users(ctx) == accounts
                     and not _ONE_TIME_PASSWORD.search(again.stdout), f"exit {again.returncode}")
    check_client_settings(ctx)


def check_client_settings(ctx: Context) -> None:
    """What install.sh sets at every run (M1-3, M1-4), read from Keycloak's database."""
    client = "select c.id from client c join realm r on r.id = c.realm_id where r.name = 'hookferry' and " \
             "c.client_id = 'hookferry-bff'"
    redirects = ctx.stack.psql(KEYCLOAK_DB, f"select value from redirect_uris where client_id = ({client})").splitlines()
    expected = f"http://{ISSUER_HOST}:{ctx.dashboard}/api/auth/callback"
    ctx.report.check("A8", "the BFF client's only redirect URI is the BFF's callback", redirects == [expected], redirects)
    secret = ctx.stack.psql(KEYCLOAK_DB, f"select secret from client where id = ({client})")
    ctx.report.check("A8", "the BFF client's secret is HOOKFERRY_BFF_CLIENT_SECRET",
                     secret == ctx.values["HOOKFERRY_BFF_CLIENT_SECRET"])
    mapper = ctx.stack.psql(KEYCLOAK_DB, "select count(*) from protocol_mapper where client_id = "
                                         f"({client}) and name = 'realm roles in ID token'")
    scope = ctx.stack.psql(KEYCLOAK_DB, "select k.name from scope_mapping s join keycloak_role k on k.id = s.role_id "
                                        f"where s.client_id = ({client})").splitlines()
    ctx.report.check("A8", "its ID tokens carry the realm roles, and its scope is the role hookferry-admin only",
                     mapper == "1" and scope == ["hookferry-admin"], f"mappers {mapper}, scope {scope}")
    timeouts = ctx.stack.psql(KEYCLOAK_DB, "select sso_idle_timeout || ' ' || sso_max_lifespan from realm "
                                           "where name = 'hookferry'")
    ctx.report.check("A8", "the realm's SSO timeouts are the BFF's: 30 minutes idle, 8 hours at most",
                     timeouts == "1800 28800", timeouts)
    lifespan = ctx.stack.psql(KEYCLOAK_DB, "select access_token_lifespan from realm where name = 'hookferry'")
    ctx.report.check("R2", "the realm's access tokens last 5 minutes", lifespan == "300", lifespan)
    secrets = {account: ctx.stack.psql(KEYCLOAK_DB, "select c.secret from client c join realm r on r.id = c.realm_id "
                                                    f"where r.name = 'hookferry' and c.client_id = 'hookferry-{account}'")
               for account in ("ingestion", "delivery")}
    ctx.report.check("R2", "each service account's secret is its HOOKFERRY_<SERVICE>_CLIENT_SECRET, and they differ",
                     all(secret == ctx.values[f"HOOKFERRY_{account.upper()}_CLIENT_SECRET"]
                         for account, secret in secrets.items())
                     and len(set(secrets.values()) | {ctx.values["HOOKFERRY_BFF_CLIENT_SECRET"]}) == 3)
    profile = ctx.stack.psql(KEYCLOAK_DB, "select a.enabled from required_action_provider a join realm r on "
                                          "r.id = a.realm_id where r.name = 'hookferry' and a.alias = 'VERIFY_PROFILE'")
    ctx.report.check("A8", "the realm asks for no email address or name at sign-in (VERIFY_PROFILE off)",
                     profile == "f", profile)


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
                       "redirect_uri": f"http://{host}/api/auth/callback",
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
    page = request(ctx.dashboard, "GET", "/", host=host)
    ctx.report.check("A5", f"the dashboard answers for Host {ISSUER_HOST}", page.status == 200, page.status)
    for name in ("localhost", "127.0.0.1"):
        page = request(ctx.dashboard, "GET", "/operations/events?x=1", host=f"{name}:{ctx.dashboard}")
        location = page.first("location")
        ctx.report.check("A5", f"a page opened as {name} is sent to {ISSUER_HOST}, path and query kept (M1-3)",
                         page.status == 302 and location == f"http://{host}/operations/events?x=1",
                         f"{page.status} {location}")


def check_admin_console(ctx: Context) -> None:
    admin_port = ctx.settings.port("keycloak_admin")
    console = request(admin_port, "GET", "/auth/admin/", host=f"127.0.0.1:{admin_port}")
    location = console.first("location") or ""
    ctx.report.check("A6", f"the admin console answers on 127.0.0.1:{admin_port} only",
                     console.status == 302 and location.startswith(f"http://127.0.0.1:{admin_port}/auth/admin/master/"),
                     f"{console.status} {location}")
    # The master realm's sign-in must stay on the admin port: the edge refuses the master realm (M1-4 fix).
    frontend = ctx.stack.psql(KEYCLOAK_DB, "select a.value from realm_attribute a join realm r on r.id = a.realm_id "
                                           "where r.name = 'master' and a.name = 'frontendUrl'")
    ctx.report.check("A6", "the master realm's sign-in pages name the admin port, never the dashboard's address",
                     frontend == f"http://127.0.0.1:{admin_port}/auth", frontend)


def check_install_after_recreation(ctx: Context) -> None:
    """A7, from the persistence phase: after down and up, the administrator is kept and install.sh changes nothing."""
    again = install(ctx)
    ctx.report.check("A7", f"after down and up, {ADMIN} and {DASHBOARD_USER} still exist and install.sh creates nothing",
                     again.returncode == 0 and f"{ADMIN} already exists" in again.stdout
                     and f"{DASHBOARD_USER} already exists" in again.stdout and not _ONE_TIME_PASSWORD.search(again.stdout),
                     f"exit {again.returncode}")


def run_auth_checks(ctx: Context) -> None:
    check_install(ctx)
    check_no_default_credentials(ctx)
    check_brute_force(ctx)
    check_issuer(ctx)
    check_edge_routes(ctx)
    check_admin_console(ctx)
