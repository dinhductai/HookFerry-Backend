"""The dashboard's sign-in through the BFF (L1-L10, M1-3): Keycloak's real form, the session in Redis, CSRF, sign-out,
the timeouts, a restart of the BFF, a Redis outage, and the Shell that starts the sign-in.

The dashboard user's one-time password comes from install.sh's output; the run chooses its new password at the first
sign-in. Both are registered with the redactor before use, so neither can reach an argument, a log or the report.
"""

import re
import time
from base64 import b64decode
from pathlib import Path

from . import checks_auth
from .browser import ISSUER_HOST, Browser, SignInError, sign_in
from .checks_auth import DASHBOARD_ONE_TIME_PASSWORD_NAME, DASHBOARD_PASSWORD_NAME, DASHBOARD_USER
from .context import Abort, Context
from .httpraw import request
from .poll import holds_for, wait_until
from .secret_values import generate_password

SESSION_KEYS = "spring:session:sessions:*"
SHORT_IDLE_SECONDS = 20
SHORT_ABSOLUTE_SECONDS = 60


# --------------------------------------------------------------------------------------------------------------------
# Signing in


def _sign_in(ctx: Context, browser: Browser = None):
    """Signs the dashboard user in with the password the run knows, choosing the new one at the first sign-in."""
    secrets = ctx.redactor.secrets
    if DASHBOARD_PASSWORD_NAME not in secrets and DASHBOARD_ONE_TIME_PASSWORD_NAME not in secrets:
        checks_auth.install(ctx)  # a run without the auth phase: the user is created here
    if DASHBOARD_PASSWORD_NAME in secrets:
        return sign_in(ctx.dashboard, DASHBOARD_USER, secrets[DASHBOARD_PASSWORD_NAME], browser=browser)
    if DASHBOARD_ONE_TIME_PASSWORD_NAME not in secrets:
        raise Abort("install.sh printed no password for the dashboard user")
    new_password = generate_password()
    checks_auth.register_secret(ctx, DASHBOARD_PASSWORD_NAME, new_password)
    return sign_in(ctx.dashboard, DASHBOARD_USER, secrets[DASHBOARD_ONE_TIME_PASSWORD_NAME], new_password,
                   browser=browser)


def ensure_signed_in(ctx: Context) -> Browser:
    """A browser with a session the BFF accepts, for the phases that read the API: signs in again when the session is
    gone (a Redis restart, the persistence phase's down and up)."""
    if ctx.browser is not None and ctx.browser.send("GET", "/api/session").status == 200:
        return ctx.browser
    try:
        ctx.browser = _sign_in(ctx).browser
    except SignInError as error:
        raise Abort(f"the dashboard user could not sign in: {error}") from error
    return ctx.browser


# --------------------------------------------------------------------------------------------------------------------
# L1-L5: sign-in, session view, CSRF, sign-out


def _cookie_problems(browser: Browser) -> list[str]:
    problems = []
    session = browser.cookies.get("HOOKFERRY_SESSION")
    csrf = browser.cookies.get("XSRF-TOKEN")
    if session is None:
        return ["no HOOKFERRY_SESSION cookie"]
    attributes = [item.strip().lower() for item in session.attributes.split(";")]
    for expected in ("path=/", "httponly", "samesite=lax"):
        if expected not in attributes:
            problems.append(f"session cookie without {expected}")
    if "secure" in attributes:
        problems.append("session cookie Secure over HTTP")
    if csrf is None:
        problems.append("no XSRF-TOKEN cookie")
    elif "httponly" in csrf.attributes.lower():
        problems.append("XSRF-TOKEN is HttpOnly: the Shell could not read it")
    return problems


def _token_leaks(browser: Browser) -> list[str]:
    """What the BFF showed the browser that looks like a token: a JWT, or a token's name."""
    leaks = []
    for response in browser.bff_responses:
        text = response.body.decode("latin-1") + "\n".join(f"{name}: {value}" for name, value in response.headers)
        leaks += [item for item in ("eyJ", "access_token", "refresh_token", "id_token") if item in text]
    names = set(browser.cookies) - {"HOOKFERRY_SESSION", "XSRF-TOKEN"}
    bff_cookies = [name for name in names if browser.cookies[name].path == "/"]
    return sorted(set(leaks)) + [f"cookie {name}" for name in bff_cookies]


def check_sign_in(ctx: Context) -> Browser:
    try:
        first = _sign_in(ctx)
    except SignInError as error:
        ctx.report.check("L1", f"{DASHBOARD_USER} signs in through the BFF and Keycloak's form", False, str(error))
        raise Abort("the dashboard user could not sign in") from error
    browser = first.browser
    ctx.report.check("L1", f"{DASHBOARD_USER} signs in through the BFF and Keycloak's form, chooses a new password at "
                           "the first sign-in, and comes back to the dashboard",
                     first.asked_new_password and first.callback.first("location") == f"{browser.origin}/")
    ctx.report.check("L1", "the session cookie: HttpOnly, SameSite=Lax, Path=/ (not Secure over HTTP); the CSRF cookie "
                           "readable by the Shell", not _cookie_problems(browser), _cookie_problems(browser))
    view = browser.send("GET", "/api/session")
    document = view.json() if view.status == 200 else {}
    ctx.report.check("L2", "/api/session names the user and the realm role, and nothing else",
                     view.status == 200 and document.get("username") == DASHBOARD_USER
                     and "hookferry-admin" in (document.get("roles") or []) and set(document) == {"username", "roles"},
                     f"{view.status} {sorted(document)}")
    events = browser.send("GET", "/api/delivery/events?limit=1")
    ctx.report.check("L2", "with the session, the API answers", events.status == 200, events.status)
    ctx.report.check("L2", "no token reaches the browser: no JWT or token name in any BFF answer, no other BFF cookie",
                     not _token_leaks(browser), _token_leaks(browser))
    return browser


def check_csrf_and_sign_out(ctx: Context, browser: Browser) -> None:
    refused = browser.send("POST", "/api/auth/logout", body=b"")
    document = refused.json() if refused.status == 403 else {}
    ctx.report.check("L3", "sign-out without the X-XSRF-TOKEN header: 403 csrf-token-invalid, the session kept",
                     refused.status == 403 and document.get("type") == "urn:hookferry:problem:csrf-token-invalid"
                     and browser.send("GET", "/api/session").status == 200, refused.status)
    session_cookie = browser.cookie_header("/api/session")
    signed_out = browser.send("POST", "/api/auth/logout", body=b"", csrf=True)
    ctx.report.check("L4", "sign-out with the header: 200, Keycloak's session ended too, the session cookie deleted",
                     signed_out.status == 200 and signed_out.json().get("providerSignedOut") is True
                     and "HOOKFERRY_SESSION" not in browser.cookies, f"{signed_out.status}")
    old = Browser(ctx.dashboard)
    stale = old.send("GET", "/api/session", headers=(f"Cookie: {session_cookie}",))
    ctx.report.check("L4", "the old session cookie: 401", stale.status == 401, stale.status)
    login = browser.send("GET", "/api/auth/login?returnTo=/")
    page = browser.send("GET", browser.target_of(login.first("location")))
    ctx.report.check("L4", "signing in again shows Keycloak's form: its session ended with the BFF's",
                     page.status == 200 and b"password" in page.body, page.status)
    try:
        again = _sign_in(ctx, browser=Browser(ctx.dashboard))
        ctx.browser = again.browser
        ctx.report.check("L5", "the new password signs in, without another password change", not again.asked_new_password)
    except SignInError as error:
        ctx.report.check("L5", "the new password signs in, without another password change", False, str(error))
        raise Abort("the dashboard user could not sign in again") from error


def check_unauthenticated(ctx: Context) -> None:
    anonymous = Browser(ctx.dashboard)
    bad = []
    for target in ("/api/session", "/api/delivery/events", "/api/x"):
        response = anonymous.send("GET", target)
        if response.status != 401 or response.json().get("type") != "urn:hookferry:problem:unauthenticated":
            bad.append(f"{target} {response.status}")
        if any(header.startswith("HOOKFERRY_SESSION=") for header in response.all("set-cookie")):
            bad.append(f"{target} created a session")
    ctx.report.check("L2", "without a session: 401 Problem Details, no redirect, no session created (the session "
                           "view may set the CSRF cookie)", not bad, bad)


# --------------------------------------------------------------------------------------------------------------------
# L6-L8: the BFF restarted, Redis's settings, the timeouts


def _wait_healthy(ctx: Context, service: str) -> None:
    wait_until(f"{service} to be healthy", lambda: ctx.stack.health(service), 180,
               until=lambda state: state == "running healthy")


def check_restart(ctx: Context) -> None:
    browser = ensure_signed_in(ctx)
    ctx.stack.compose("restart", "bff-service", timeout_seconds=180)
    _wait_healthy(ctx, "bff-service")
    view = browser.send("GET", "/api/session")
    ctx.report.check("L6", "the session outlives a restart of the BFF: it lives in Redis",
                     view.status == 200 and view.json().get("username") == DASHBOARD_USER, view.status)


def redis_cli(ctx: Context, *args: str, authenticated: bool = True) -> str:
    """redis-cli inside Redis's container. Authenticated through the container's own REDISCLI_AUTH, which the docker
    CLI never sees; unauthenticated with that variable emptied."""
    exec_args = ["exec"] + ([] if authenticated else ["-e", "REDISCLI_AUTH="])
    result = ctx.docker.run([*exec_args, ctx.stack.container("redis"), "redis-cli", "--no-auth-warning", *args],
                            check=False)
    return (result.stdout + result.stderr).strip()


def check_redis(ctx: Context) -> None:
    ensure_signed_in(ctx)
    ping = redis_cli(ctx, "ping", authenticated=False)
    ctx.report.check("L7", "Redis refuses a client without the password", "NOAUTH" in ping, ping[:60])
    # CONFIG GET answers the name, then the value on the next line: none for an empty value such as save's.
    settings = {name: (redis_cli(ctx, "config", "get", name).splitlines() + [""])[1:2]
                for name in ("maxmemory-policy", "maxmemory", "save", "appendonly")}
    ctx.report.check("L7", "Redis: noeviction, 48 MiB, no snapshot and no append-only file",
                     settings == {"maxmemory-policy": ["noeviction"], "maxmemory": ["50331648"], "save": [""],
                                  "appendonly": ["no"]}, settings)
    keys = redis_cli(ctx, "--scan", "--pattern", SESSION_KEYS).split()
    ttls = [int(redis_cli(ctx, "ttl", key) or "-3") for key in keys]
    ctx.report.check("L7", f"every session key expires within the idle timeout ({len(keys)} keys)",
                     keys and all(0 < ttl <= 1800 for ttl in ttls), ttls)
    files = ctx.docker.run(["exec", ctx.stack.container("redis"), "ls", "-A", "/data"], check=False).stdout.split()
    ctx.report.check("L7", "Redis writes nothing to its data directory", not files, files)


def check_timeouts(ctx: Context, state_dir: Path) -> None:
    """The BFF recreated with short timeouts, then with the run's own again."""
    short = state_dir / "short-timeouts.env"
    short.write_text(f"HOOKFERRY_SESSION_IDLE_TIMEOUT={SHORT_IDLE_SECONDS}s\n"
                     f"HOOKFERRY_SESSION_ABSOLUTE_TIMEOUT={SHORT_ABSOLUTE_SECONDS}s\n", encoding="utf-8")
    try:
        ctx.stack.compose("up", "-d", "--no-deps", "--wait", "bff-service", extra_env_file=short, timeout_seconds=300)
        idle = _sign_in(ctx, browser=Browser(ctx.dashboard)).browser
        # Waiting on Redis, not on the BFF: asking the BFF would use the session and keep it alive.
        key = "spring:session:sessions:" + b64decode(idle.cookies["HOOKFERRY_SESSION"].value).decode()
        wait_until("the unused session's key to expire", lambda: redis_cli(ctx, "exists", key),
                   SHORT_IDLE_SECONDS + 20, until=lambda count: count == "0", interval_seconds=2)
        status = idle.send("GET", "/api/session").status
        ctx.report.check("L8", f"a session unused for longer than the idle timeout ({SHORT_IDLE_SECONDS} s) ends",
                         status == 401, status)
        started = time.monotonic()
        active = _sign_in(ctx, browser=Browser(ctx.dashboard)).browser
        used = lambda: active.send("GET", "/api/session").status  # noqa: E731
        kept = holds_for("the active session to last", used, SHORT_ABSOLUTE_SECONDS - 15, lambda value: value == 200,
                         interval_seconds=5)
        wait_until("the active session to end", used, 40, until=lambda value: value == 401, interval_seconds=5)
        lasted = time.monotonic() - started
        ctx.report.check("L8", f"an active session ends at the absolute timeout ({SHORT_ABSOLUTE_SECONDS} s)",
                         SHORT_ABSOLUTE_SECONDS - 15 <= lasted <= SHORT_ABSOLUTE_SECONDS + 40,
                         f"kept for {kept} uses, ended after {lasted:.0f} s")
    finally:
        ctx.stack.compose("up", "-d", "--no-deps", "--wait", "bff-service", timeout_seconds=300)
        short.unlink(missing_ok=True)
    ctx.browser = None
    ensure_signed_in(ctx)


# --------------------------------------------------------------------------------------------------------------------
# L10: the Shell's sign-in page


# What the Shell's code must call (HookFerry-Frontend M1-3), and the placeholder session it must no longer pass.
SHELL_SIGN_IN_CALLS = ("/api/session", "/api/auth/login?returnTo=", "/api/auth/logout", "X-XSRF-TOKEN")
PLACEHOLDER_SESSION = re.compile(r"""username:\s*["'`]spike["'`]""")


def check_shell_sign_in(ctx: Context) -> None:
    """The Shell's /login is its page, as every deep link, and the Shell's scripts start the sign-in at the BFF. What
    the page does in a browser is checked by hand (docs/walking-skeleton.md)."""
    from .checks_edge import security_problems  # checks_edge imports this module

    def page(target: str):
        return request(ctx.dashboard, "GET", target, host=f"{ISSUER_HOST}:{ctx.dashboard}")

    home, login = page("/"), page("/login?returnTo=%2Foperations")
    ctx.report.check("L10", "GET /login without a session: the Shell's page with the dashboard's security headers, "
                            "never a redirect",
                     login.status == 200 and login.body == home.body and not security_problems(login, "dashboard"),
                     f"{login.status} {security_problems(login, 'dashboard')}")
    html = home.body.decode("utf-8", "replace")
    scripts = sorted(set(re.findall(r'(?:src|href)="(/assets/[^"]+\.js)"', html)))
    code = "".join(page(script).body.decode("utf-8", "replace") for script in scripts)
    missing = [call for call in SHELL_SIGN_IN_CALLS if call not in code]
    ctx.report.check("L10", "the Shell's scripts ask the BFF for the session, sign in and out through it, and send the "
                            "CSRF header", scripts and not missing, missing or f"{len(scripts)} scripts")
    ctx.report.check("L10", "the Shell no longer passes the placeholder session", scripts and not PLACEHOLDER_SESSION.search(code))


# --------------------------------------------------------------------------------------------------------------------
# R8: protected data stays within the session (HookFerry-Frontend M1-4)


# The Shell asks the BFF again when the tab is shown, and Operations aborts its requests after a 401 or 403, keeping
# the state it set. Both survive minification: event and method names are strings or properties.
SHELL_RECHECKS_ON_VISIBLE = re.compile(r"""addEventListener\(\s*["'`]visibilitychange["'`]""")
OPERATIONS_CANCELS_ON_REFUSAL = re.compile(r"""cancelQueries\([^)]*revert:\s*(?:!1|false)""")


# A chunk names another as assets/x.js, or ./x.js beside itself.
SCRIPT_NAME = re.compile(r"(?:assets/|\./)([A-Za-z0-9_.-]+\.js)")
MAX_SCRIPTS = 200


def scripts_of(page, html_or_entry: str, prefix: str) -> str:
    """The code of every script a page or a remote entry reaches under `prefix`, following the scripts each script
    names, since a Mini App's own code sits a chunk or two behind its remote entry. At most 200 scripts."""
    seen: set[str] = set()
    pending = sorted({"assets/" + name for name in SCRIPT_NAME.findall(html_or_entry)})
    code = []
    while pending and len(seen) < MAX_SCRIPTS:
        name = pending.pop()
        if name in seen:
            continue
        seen.add(name)
        script = page(prefix + name).body.decode("utf-8", "replace")
        code.append(script)
        pending.extend(sorted({"assets/" + found for found in SCRIPT_NAME.findall(script)} - seen))
    return "".join(code)


def check_session_scoped_data(ctx: Context) -> None:
    """The pinned frontend's builds hold the M1-4 behaviour; what it does is covered by its Vitest tests."""
    def page(target: str):
        return request(ctx.dashboard, "GET", target, host=f"{ISSUER_HOST}:{ctx.dashboard}")

    shell = scripts_of(page, page("/").body.decode("utf-8", "replace"), "/")
    operations = scripts_of(page, page("/apps/operations/remoteEntry.js").body.decode("utf-8", "replace"),
                            "/apps/operations/")
    ctx.report.check("R8", "the Shell checks the session again when the tab is shown",
                     bool(SHELL_RECHECKS_ON_VISIBLE.search(shell)), f"{len(shell)} characters of script")
    ctx.report.check("R8", "Operations aborts its requests in flight after a 401 or 403",
                     bool(OPERATIONS_CANCELS_ON_REFUSAL.search(operations)), f"{len(operations)} characters of script")


def run_login_checks(ctx: Context, state_dir: Path) -> None:
    check_shell_sign_in(ctx)
    check_session_scoped_data(ctx)
    check_unauthenticated(ctx)
    browser = check_sign_in(ctx)
    check_csrf_and_sign_out(ctx, browser)
    check_restart(ctx)
    check_redis(ctx)
    check_timeouts(ctx, state_dir)


# --------------------------------------------------------------------------------------------------------------------
# L9: Redis down (outages phase)


def check_redis_outage(ctx: Context, accept, delivered) -> None:
    """Redis stopped: the dashboard answers 503 and its sign-in sends the browser to the Shell with a code, while
    webhooks are still accepted and delivered. Redis started again: sessions are gone, as the architecture accepts,
    and signing in works again."""
    browser = ensure_signed_in(ctx)
    ctx.stack.compose("stop", "redis", timeout_seconds=120)
    try:
        view = wait_until("the BFF to notice Redis is gone", lambda: browser.send("GET", "/api/session"), 30,
                          until=lambda response: response.status == 503)
        ctx.report.check("L9", "Redis stopped: /api/session answers 503 session-store-unavailable",
                         view.json().get("type") == "urn:hookferry:problem:session-store-unavailable", view.status)
        login = Browser(ctx.dashboard).send("GET", "/api/auth/login?returnTo=/")
        ctx.report.check("L9", "Redis stopped: sign-in sends the browser to /login?error=session-store-unavailable",
                         login.status == 302 and login.first("location")
                         == f"{browser.origin}/login?error=session-store-unavailable",
                         f"{login.status} {login.first('location')}")
        health = ctx.stack.health("bff-service")
        ctx.report.check("L9", "Redis stopped: the BFF stays up and healthy", health == "running healthy", health)
        accepted = accept(ctx, "L9", "Redis stopped: a webhook is still accepted", "redis-down")
        outbox = wait_until("the event's message to be published", lambda: ctx.outbox(accepted.event_id), 60,
                            until=lambda rows: bool(rows) and rows[0][1] == "DISPATCHED")
        delivered(ctx, "L9", "Redis stopped: the webhook is still delivered", accepted, outbox[0][0])
    finally:
        ctx.stack.compose("start", "redis", timeout_seconds=120)
        _wait_healthy(ctx, "redis")
    after = wait_until("the BFF to reach Redis again", lambda: browser.send("GET", "/api/session"), 60,
                       until=lambda response: response.status != 503)
    ctx.report.check("L9", "Redis back: the old session is gone (nothing persisted)", after.status == 401, after.status)
    ctx.browser = None
    ensure_signed_in(ctx)
    ctx.report.check("L9", "Redis back: the dashboard user signs in again", True)

