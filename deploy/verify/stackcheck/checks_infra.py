"""Images, containers and infrastructure: S2's checks (TD-10), the init script on Linux (TD-6), and RabbitMQ on new
and existing volumes (TD-41). The stack's persistence (TD-8) is in checks_persistence."""

import os
import subprocess
import sys
from pathlib import Path

from . import httpraw
from .checks_auth import ADMIN_PASSWORD_NAME, DASHBOARD_ONE_TIME_PASSWORD_NAME, DASHBOARD_PASSWORD_NAME
from .checks_privacy import MARKER_NAMES as PRIVACY_MARKERS
from .context import DELIVERY_DB, INGESTION_DB, KEYCLOAK_DB, MANAGEMENT_DB, Context
from .poll import wait_until
from .run import LABEL
from .secret_values import SECRET_NAMES

SERVICES = ("management-service", "ingestion-service", "delivery-service", "bff-service")
WEB = ("shell", "operations", "management-ui", "edge")
ROLES = {"management_svc": "MANAGEMENT_DB_PASSWORD", "ingestion_svc": "INGESTION_DB_PASSWORD",
         "delivery_svc": "DELIVERY_DB_PASSWORD", "keycloak_svc": "KEYCLOAK_DB_PASSWORD"}
OWNED_DATABASE = {"management_svc": MANAGEMENT_DB, "ingestion_svc": INGESTION_DB, "delivery_svc": DELIVERY_DB,
                  "keycloak_svc": KEYCLOAK_DB}
DATABASES = (MANAGEMENT_DB, INGESTION_DB, DELIVERY_DB, KEYCLOAK_DB, "postgres")
INIT_SCRIPT = "deploy/postgres/init/10-databases.sh"
MIB = 1024 * 1024

# The variables Compose gives each container (names only, TD-17); everything else comes from the image.
# The discovery switch (M1-11) reaches Management, Ingestion and Delivery here, and the BFF below.
_SERVICE_COMMON = {"SERVER_ADDRESS", "SERVER_PORT", "SPRING_DATASOURCE_URL", "HOOKFERRY_DISCOVERY_ENABLED"}
# Since M1-4 the services that call Management ask Keycloak for their service account's token.
# Each service has its own broker user (TD-50): never the administrator's name or password.
_BROKER_USER = {"SPRING_RABBITMQ_HOST", "RABBITMQ_USERNAME", "RABBITMQ_PASSWORD", "RABBITMQ_DEFAULT_VHOST"}
_BROKER_CLIENT = _BROKER_USER | {"HOOKFERRY_MANAGEMENT_URL", "HOOKFERRY_TOKEN_URI"}
EXPECTED_VARIABLES = {
    "management-service": _SERVICE_COMMON | {"MANAGEMENT_DB_PASSWORD", "HOOKFERRY_INSTALLATION_KEY",
                                             "HOOKFERRY_DEV_SEED_ENABLED",
                                             "HOOKFERRY_DEV_SEED_TOKEN", "HOOKFERRY_DEV_SEED_DESTINATION",
                                             "HOOKFERRY_ISSUER_URI", "HOOKFERRY_JWK_SET_URI",
                                             "HOOKFERRY_DELIVERY_ALLOWED_HOSTS",
                                             "HOOKFERRY_ALLOW_PRIVATE_DESTINATIONS"} | _BROKER_USER,
    "ingestion-service": _SERVICE_COMMON | _BROKER_CLIENT | {"INGESTION_DB_PASSWORD",
                                                             "SERVER_TOMCAT_REMOTEIP_INTERNAL_PROXIES",
                                                             "HOOKFERRY_INGESTION_CLIENT_SECRET",
                                                             # The status API's token checks (M1-9).
                                                             "HOOKFERRY_ISSUER_URI", "HOOKFERRY_JWK_SET_URI"},
    "delivery-service": _SERVICE_COMMON | _BROKER_CLIENT | {"DELIVERY_DB_PASSWORD", "HOOKFERRY_INSTALLATION_KEY",
                                                            "HOOKFERRY_DELIVERY_ALLOWED_HOSTS",
                                                            "HOOKFERRY_ALLOW_PRIVATE_DESTINATIONS",
                                                            "HOOKFERRY_MASKED_HEADERS",
                                                            "HOOKFERRY_DELIVERY_RETRY_DELAYS",
                                                            "HOOKFERRY_DELIVERY_CLIENT_SECRET", "HOOKFERRY_ISSUER_URI",
                                                            "HOOKFERRY_JWK_SET_URI"},
    # No database or broker: where Delivery is, and since M1-3 its sign-in through Keycloak and its sessions in Redis.
    "bff-service": {"SERVER_ADDRESS", "SERVER_PORT", "HOOKFERRY_DISCOVERY_ENABLED", "HOOKFERRY_DELIVERY_URL", "HOOKFERRY_MANAGEMENT_URL", "HOOKFERRY_ISSUER_URI",
                    "HOOKFERRY_INGESTION_URL",
                    "HOOKFERRY_DASHBOARD_URL", "HOOKFERRY_BFF_CLIENT_SECRET", "HOOKFERRY_REDIS_HOST", "REDIS_PASSWORD",
                    "HOOKFERRY_SESSION_IDLE_TIMEOUT", "HOOKFERRY_SESSION_ABSOLUTE_TIMEOUT", "HOOKFERRY_COOKIE_SECURE"},
    # Redis (M1-3): its password only, under the name redis-cli reads.
    "redis": {"REDISCLI_AUTH"},
    # Keycloak (M1-2): its database, its two addresses, the edge as the only proxy, and the BFF's redirect address.
    "keycloak": {"KC_DB_URL", "KC_DB_USERNAME", "KC_DB_PASSWORD", "KC_HOSTNAME", "KC_HOSTNAME_ADMIN", "KC_HTTP_ENABLED",
                 "KC_PROXY_HEADERS", "KC_PROXY_TRUSTED_ADDRESSES", "KC_LOG_CONSOLE_OUTPUT",
                 "KC_SPI_STICKY_SESSION_ENCODER__INFINISPAN__SHOULD_ATTACH_ROUTE", "HOOKFERRY_DASHBOARD_URL"},
    "keycloak-database": {"PGPASSWORD", "KEYCLOAK_DB_PASSWORD"},
    "shell": set(), "operations": set(), "management-ui": set(),
    # Only the dashboard's port, for its listen lines (M1-2), and the Nginx image's settings that write them.
    "edge": {"HOOKFERRY_DASHBOARD_PORT", "NGINX_ENVSUBST_TEMPLATE_DIR", "NGINX_ENVSUBST_OUTPUT_DIR",
             "NGINX_ENVSUBST_FILTER"},
}
HARDENING = {  # user, memory limit
    "management-service": ("10001:10001", 512 * MIB), "ingestion-service": ("10001:10001", 512 * MIB),
    "delivery-service": ("10001:10001", 512 * MIB), "bff-service": ("10001:10001", 512 * MIB),
    "shell": ("101:101", 64 * MIB),
    "operations": ("101:101", 64 * MIB), "management-ui": ("101:101", 64 * MIB), "edge": ("101:101", 128 * MIB),
    "keycloak": ("1000", 768 * MIB),
    "redis": ("999:1000", 64 * MIB),
}
# Containers that run once and exit: they must have exited with 0, not be running.
ONE_SHOT = ("keycloak-database",)
# Published ports besides the edge's: Keycloak's admin console (M1-2), and Redis for a BFF run from the IDE (M1-3, the
# development file only), on 127.0.0.1 only.
ADMIN_PORTS = {"keycloak": "8080/tcp", "redis": "6379/tcp"}


# --------------------------------------------------------------------------------------------------------------------
# Images and containers (B2, B3, B4, I7, I13)


def check_images(ctx: Context, built: dict[str, str]) -> None:
    pinned_services = {"postgres": "postgres", "rabbitmq": "rabbitmq", "edge": "nginx",
                       "test-destination": "wiremock/wiremock", "redis": "redis"}
    for service, name in pinned_services.items():
        image_id = ctx.stack.inspect(service)["Image"]
        digests = ctx.docker.json("image", "inspect", "--format", "{{json .RepoDigests}}", image_id) or []
        expected = f"{name}@{ctx.compose_digests[name]}"
        ctx.report.check("B2", f"{service} runs the pinned {name} digest", expected in digests,
                         f"image digests: {digests}")

    leaks = []
    for ref in built.values():
        config = ctx.docker.text("image", "inspect", "--format", "{{json .Config.Env}} {{json .Config.Labels}}", ref)
        history = ctx.docker.text("history", "--no-trunc", "--format", "{{.CreatedBy}}", ref)
        found = ctx.redactor.find(config + "\n" + history, SECRET_NAMES)
        if found:
            leaks.append(f"{ref}: {found}")
    ctx.report.check("B4", "no generated secret in any built image's environment, labels or history", not leaks, leaks)


def check_containers(ctx: Context) -> None:
    for service, (user, memory) in HARDENING.items():
        info = ctx.stack.inspect(service)
        host = info["HostConfig"]
        problems = []
        if info["Config"].get("User") != user:
            problems.append(f"user {info['Config'].get('User')!r}")
        if not host.get("ReadonlyRootfs"):
            problems.append("root file system writable")
        if host.get("CapDrop") != ["ALL"]:
            problems.append(f"cap_drop {host.get('CapDrop')}")
        if "no-new-privileges:true" not in (host.get("SecurityOpt") or []):
            problems.append("no-new-privileges missing")
        if host.get("Memory") != memory:
            problems.append(f"memory {host.get('Memory')}")
        ctx.report.check("B3", f"{service}: user {user}, read-only root, no capabilities, no-new-privileges, "
                               f"{memory // MIB} MiB", not problems, problems)
    for service, user in (("rabbitmq", "100:101"), ("test-destination", "65534:65534")):
        actual = ctx.stack.inspect(service)["Config"].get("User")
        ctx.report.check("B3", f"{service} runs as {user}", actual == user, actual)
    info = ctx.stack.inspect("keycloak-database")
    host = info["HostConfig"]
    hardened = (info["Config"].get("User") == "70:70" and host.get("ReadonlyRootfs") and host.get("CapDrop") == ["ALL"]
                and "no-new-privileges:true" in (host.get("SecurityOpt") or []))
    ctx.report.check("B3", "keycloak-database: user 70:70, read-only root, no capabilities, no-new-privileges", hardened)

    published, wrong = [], []
    for service in ctx.stack.services():
        ports = ctx.stack.inspect(service)["NetworkSettings"].get("Ports") or {}
        bindings = [(port, b.get("HostIp"), b.get("HostPort")) for port, items in ports.items() for b in (items or [])]
        if service in ADMIN_PORTS:
            extra = [binding for binding in bindings if binding[0] != ADMIN_PORTS[service]]
            if extra or len(bindings) != 1:
                published.append(f"{service} publishes {bindings}")
        elif bindings and service in HARDENING and service != "edge":
            published.append(f"{service} publishes {bindings}")
        wrong += [f"{service} {port} on {ip}:{host_port}" for port, ip, host_port in bindings if ip != "127.0.0.1"]
    ctx.report.check("I7", "every published port is on 127.0.0.1; no service or UI port is published; "
                           "Keycloak publishes its admin console's port only, Redis its own",
                     not published and not wrong, published + wrong)

    for service, expected in EXPECTED_VARIABLES.items():
        info = ctx.stack.inspect(service)
        image_names = {item.split("=", 1)[0] for item in
                       ctx.docker.json("image", "inspect", "--format", "{{json .Config.Env}}", info["Image"]) or []}
        names = {item.split("=", 1)[0] for item in info["Config"].get("Env") or []} - image_names
        ctx.report.check("I13", f"{service} gets only its own variables (names: {len(names)})", names == expected,
                         f"extra {sorted(names - expected)}, missing {sorted(expected - names)}")


# --------------------------------------------------------------------------------------------------------------------
# PostgreSQL (I1-I4)


def check_init_script(ctx: Context) -> None:
    index = subprocess.run(["git", "-C", str(ctx.repo_root), "ls-files", "-s", INIT_SCRIPT], capture_output=True,
                           text=True).stdout.split()
    ctx.report.check("I1", f"{INIT_SCRIPT} is mode 100755 in the Git index", index[:1] == ["100755"], index[:1])
    if os.name == "posix":
        ctx.report.check("I1", "the init script is executable in this checkout",
                         os.access(ctx.repo_root / INIT_SCRIPT, os.X_OK))
    else:
        ctx.report.skip("I1", "the init script is executable in this checkout", "no POSIX file modes on this platform")
    log = "".join(ctx.stack.logs("postgres"))
    running = "running /docker-entrypoint-initdb.d/10-databases.sh" in log
    sourcing = "sourcing /docker-entrypoint-initdb.d/10-databases.sh" in log
    ctx.report.check("I1", "PostgreSQL ran the init script as a program, not sourced",
                     running and not sourcing, f"running={running} sourcing={sourcing}")


def check_databases(ctx: Context) -> None:
    owners = ctx.stack.psql("postgres", "select datname || ' ' || pg_get_userbyid(datdba) from pg_database "
                                        "where datname like 'hookferry_%' order by 1").splitlines()
    expected = sorted(f"{database} {role}" for role, database in OWNED_DATABASE.items())
    ctx.report.check("I2", f"{len(expected)} databases, each owned by its service's role (Keycloak's included)",
                     owners == expected, owners)
    roles = ctx.stack.psql("postgres", "select format('%s super=%s createdb=%s createrole=%s login=%s', rolname, "
                                       "rolsuper::text, rolcreatedb::text, rolcreaterole::text, rolcanlogin::text) "
                                       "from pg_roles where rolname like '%\\_svc' order by rolname").splitlines()
    expected_roles = [f"{role} super=false createdb=false createrole=false login=true" for role in sorted(ROLES)]
    ctx.report.check("I2", "the service roles can log in and are not superuser, createdb or createrole",
                     roles == expected_roles, roles)


_ISOLATION_SCRIPT = r"""
try() { out=$(PGPASSWORD="$4" psql -X -h postgres -U "$2" -d "$3" -tAc 'select 1' 2>&1); rc=$?
        printf '%s %s %s %s %s\n' "$1" "$2" "$3" "$rc" "$(printf '%s' "$out" | tr '\n' ' ' | cut -c1-200)"; }
for db in hookferry_management hookferry_ingestion hookferry_delivery hookferry_keycloak postgres; do
  try own management_svc "$db" "$MANAGEMENT_DB_PASSWORD"
  try own ingestion_svc "$db" "$INGESTION_DB_PASSWORD"
  try own delivery_svc "$db" "$DELIVERY_DB_PASSWORD"
  try own keycloak_svc "$db" "$KEYCLOAK_DB_PASSWORD"
done
for role in management_svc ingestion_svc delivery_svc keycloak_svc; do try wrong "$role" postgres not-the-password; done
try superuser postgres postgres "$POSTGRES_PASSWORD"
"""


def classify(exit_code: str, output: str) -> str:
    """A connection attempt's result: allowed, or the SQLSTATE its message stands for."""
    if exit_code == "0" and output.strip() == "1":
        return "allowed"
    if "permission denied for database" in output:
        return "42501"
    if "password authentication failed" in output:
        return "28P01"
    return f"other (exit {exit_code})"


def isolation_matrix(ctx: Context) -> list[tuple[str, str, str, str]]:
    """(attempt kind, role, database, result) for every role and database, from a helper container on the project
    network. The passwords reach it as variables of the docker CLI's environment, never as arguments."""
    names = (*ROLES.values(), "POSTGRES_PASSWORD")
    args = ["run", "--rm", "--name", ctx.probe_name(), "--label", f"{LABEL}={ctx.run_id}",
            "--network", f"{ctx.stack.project}_default", "--entrypoint", "sh"]
    for name in names:
        args += ["-e", name]
    args += [ctx.compose_image("postgres"), "-c", _ISOLATION_SCRIPT]
    result = ctx.docker.run(args, pass_values={name: ctx.values[name] for name in names})
    output = result.stdout
    ctx.report.check("X2", "the isolation helper's output and error output hold no password",
                     not ctx.redactor.find(result.stdout + result.stderr, SECRET_NAMES))
    rows = []
    for line in output.splitlines():
        kind, role, database, exit_code, *message = line.split(" ", 4)
        rows.append((kind, role, database, classify(exit_code, message[0] if message else "")))
    return rows


def check_isolation(ctx: Context) -> None:
    rows = isolation_matrix(ctx)
    own = {(role, db): result for kind, role, db, result in rows if kind == "own"}
    allowed = sorted(f"{role}->{db}" for (role, db), result in own.items() if result == "allowed")
    refused = [f"{role}->{db}" for (role, db), result in own.items() if result == "42501"]
    expected = sorted(f"{role}->{db}" for role, db in OWNED_DATABASE.items())
    attempts = len(ROLES) * len(DATABASES)
    ctx.report.check("I3", f"each role opens its own database only: {len(expected)} allowed, "
                           f"{attempts - len(expected)} refused with 42501 (passwords with special characters)",
                     allowed == expected and len(refused) == attempts - len(expected) and len(own) == attempts,
                     f"allowed {allowed}, refused {len(refused)} of {len(own) - len(allowed)}")
    wrong = {role: result for kind, role, _, result in rows if kind == "wrong"}
    ctx.report.check("I3", "each role with a wrong password is refused with 28P01",
                     sorted(wrong) == sorted(ROLES) and set(wrong.values()) == {"28P01"}, wrong)
    superuser = [result for kind, _, _, result in rows if kind == "superuser"]
    ctx.report.check("I3", "the superuser password works over the network", superuser == ["allowed"], superuser)


def check_connections(ctx: Context) -> None:
    rows = ctx.stack.psql("postgres", "select datname || ' ' || usename from pg_stat_activity where datname like "
                                      "'hookferry_%' and usename is not null group by 1 order by 1").splitlines()
    owner_of = {database: role for role, database in OWNED_DATABASE.items()}
    pairs = [row.split(" ", 1) for row in rows]
    unexpected = [row for row, (database, user) in zip(rows, pairs) if owner_of.get(database) != user]
    ctx.report.check("I4", "each service database has connections from its own role only",
                     {database for database, _ in pairs} == set(owner_of) and not unexpected, rows)


# --------------------------------------------------------------------------------------------------------------------
# RabbitMQ (I5, I6, I10, I11, I14) and the test destination (I8)


def cookie_owner(ctx: Context, container: str) -> str:
    return ctx.docker.text("exec", container, "stat", "-c", "%u:%g %a", "/var/lib/rabbitmq/.erlang.cookie")


def check_rabbitmq(ctx: Context) -> None:
    container = ctx.stack.container("rabbitmq")
    log = "".join(ctx.stack.logs("rabbitmq"))
    ctx.report.check("I5", "RabbitMQ is healthy on a new volume, with no eacces in its log",
                     ctx.stack.health("rabbitmq") == "running healthy" and "eacces" not in log)
    owner = cookie_owner(ctx, container)
    ctx.report.check("I5", ".erlang.cookie belongs to 100:101 with mode 400", owner == "100:101 400", owner)

    vhost = ctx.values["RABBITMQ_DEFAULT_VHOST"]
    vhosts = [item["name"] for item in ctx.stack.rabbitmqctl("list_vhosts", "name")]
    ctx.report.check("I6", f"virtual host {vhost} exists", vhost in vhosts, vhosts)
    queues = wait_until("Delivery to declare its queues",
                        lambda: {q["name"]: q for q in ctx.stack.rabbitmqctl("list_queues", "-p", vhost, "name",
                                                                              "durable", "arguments")},
                        120, until=lambda found: {"delivery.events", "delivery.events.dlq"} <= set(found))
    main = queues["delivery.events"]
    arguments = str(main.get("arguments"))
    ctx.report.check("I6", "delivery.events is durable and classic, with dead-letter arguments",
                     main.get("durable") is True and "classic" in arguments and "hookferry.dlx" in arguments, arguments)
    ctx.report.check("I6", "delivery.events.dlq is durable", queues["delivery.events.dlq"].get("durable") is True)
    exchanges = {e["name"]: e for e in ctx.stack.rabbitmqctl("list_exchanges", "-p", vhost, "name", "type", "durable")}
    ctx.report.check("I6", "exchanges hookferry.events (topic) and hookferry.dlx (direct) are durable",
                     exchanges.get("hookferry.events", {}).get("type") == "topic"
                     and exchanges.get("hookferry.dlx", {}).get("type") == "direct"
                     and all(exchanges.get(name, {}).get("durable") is True for name in ("hookferry.events", "hookferry.dlx")),
                     sorted(exchanges))


# Each service's broker user and what it may touch (TD-50): the definitions in deploy/docker-compose.yml.
BROKER_PERMISSIONS = {
    "management_svc": (r"^hookferry\.config$", r"^hookferry\.config$", r"^$"),
    "ingestion_svc": (r"^(hookferry\.(events|config)|ingestion\.config)$", r"^(hookferry\.events|ingestion\.config)$",
                      r"^(hookferry\.config|ingestion\.config)$"),
    "delivery_svc": (r"^(hookferry\.(events|dlx|config)|delivery\.(events|events\.dlq|config))$",
                     r"^(hookferry\.dlx|delivery\.(events|events\.dlq|config))$",
                     r"^(hookferry\.(events|dlx|config)|delivery\.(events|config))$"),
}
SERVICE_BROKER_USERS = {"management-service": "management_svc", "ingestion-service": "ingestion_svc",
                        "delivery-service": "delivery_svc"}


def broker_permission_problems(rows: list[dict], administrator: str) -> list[str]:
    """How rabbitmqctl's permissions differ from the definitions: every service user only its own names, the
    administrator everything, and nobody else."""
    found = {row["user"]: (row["configure"], row["write"], row["read"]) for row in rows}
    expected = {**BROKER_PERMISSIONS, administrator: (".*", ".*", ".*")}
    return [f"{user}: {found.get(user)} instead of {wanted}" for user, wanted in expected.items()
            if found.get(user) != wanted] + [f"unexpected user {user}" for user in found if user not in expected]


def check_broker_users(ctx: Context) -> None:
    """I14 (TD-50): RabbitMQ's users come from the definitions, and each service connects as its own user."""
    vhost, administrator = ctx.values["RABBITMQ_DEFAULT_VHOST"], ctx.values["RABBITMQ_DEFAULT_USER"]
    users = {item["user"]: item["tags"] for item in ctx.stack.rabbitmqctl("list_users")}
    expected_users = {administrator: ["administrator"], **{user: [] for user in BROKER_PERMISSIONS}}
    ctx.report.check("I14", "the broker's users are the administrator and one untagged user per service, no guest",
                     users == expected_users, sorted(users))
    problems = broker_permission_problems(ctx.stack.rabbitmqctl("list_permissions", "-p", vhost), administrator)
    ctx.report.check("I14", "each service user may configure, write and read only its own exchanges and queues",
                     not problems, problems)
    # The consumers connect at start; Management's relay only once it publishes, checked by the management phase (M2).
    consumers = {SERVICE_BROKER_USERS["ingestion-service"], SERVICE_BROKER_USERS["delivery-service"]}
    connected = wait_until("Ingestion and Delivery to connect to the broker", lambda: broker_connections(ctx), 120,
                           until=lambda found: consumers <= found)
    ctx.report.check("I14", "Ingestion and Delivery connect as their own users; nothing connects as the administrator",
                     consumers <= connected <= set(SERVICE_BROKER_USERS.values()), sorted(connected))


def broker_connections(ctx: Context) -> set[str]:
    """The users of the broker's open connections."""
    return {item["user"] for item in ctx.stack.rabbitmqctl("list_connections", "user")}


def check_new_volume_brokers(ctx: Context, count: int = 3) -> None:
    """More first starts on new volumes, with the Compose service's image, user, hostname and health check (TD-41)."""
    names = ("RABBITMQ_DEFAULT_USER", "RABBITMQ_DEFAULT_PASS", "RABBITMQ_DEFAULT_VHOST")
    started = []
    for _ in range(count):
        name = ctx.probe_name()
        ctx.docker.run(["volume", "create", "--label", f"{LABEL}={ctx.run_id}", name])
        args = ["run", "-d", "--name", name, "--label", f"{LABEL}={ctx.run_id}", "--user", "100:101",
                "--hostname", "rabbitmq", "-v", f"{name}:/var/lib/rabbitmq",
                "--health-cmd", "rabbitmq-diagnostics --quiet check_port_connectivity",
                "--health-interval", "10s", "--health-timeout", "10s", "--health-retries", "12",
                "--health-start-period", "30s", "--health-start-interval", "5s"]
        for variable in names:
            args += ["-e", variable]
        ctx.docker.run([*args, ctx.compose_image("rabbitmq")], pass_values={n: ctx.values[n] for n in names})
        started.append(name)
    try:
        for name in started:
            status = wait_until(f"helper broker {name} to turn healthy",
                                lambda: ctx.docker.text("inspect", "--format", "{{.State.Health.Status}}", name), 120,
                                until=lambda health: health in ("healthy", "unhealthy"))
            log = ctx.docker.run(["logs", name])  # raises when unreadable: X2 then fails with the phase
            text = log.stdout + log.stderr
            ctx.report.check("I10", f"a new-volume start ({name.rsplit('-', 1)[-1]}): healthy, no eacces, cookie 100:101",
                             status == "healthy" and "eacces" not in text and cookie_owner(ctx, name) == "100:101 400",
                             status)
            ctx.report.check("X2", f"helper broker {name.rsplit('-', 1)[-1]}'s log holds no generated secret",
                             not ctx.redactor.find(text, SECRET_NAMES))
    finally:
        for name in started:
            ctx.docker.run(["rm", "-f", "-v", name], check=False)
            ctx.docker.run(["volume", "rm", name], check=False)


def check_destination(ctx: Context) -> None:
    status = ctx.stack.health("test-destination")
    try:
        answer = httpraw.get_json(f"http://127.0.0.1:{ctx.settings.port('destination')}/hook", None, "POST", {})
    except OSError as error:
        answer = str(error)
    ctx.report.check("I8", "the test destination is healthy and POST /hook answers 200 {received: true}",
                     status == "running healthy" and answer == {"received": True}, f"{status}, {answer}")


def check_ready(ctx: Context) -> None:
    states = {service: ctx.stack.health(service) for service in ctx.stack.services() if service not in ONE_SHOT}
    not_ready = {service: state for service, state in states.items() if state != "running healthy"}
    ctx.report.check("I9", f"all {len(states)} long-running containers are running and healthy", not not_ready, not_ready)
    for service in ONE_SHOT:
        state = ctx.stack.state(service)
        ctx.report.check("I9", f"{service} ran once and exited with 0",
                         state.get("Status") == "exited" and state.get("ExitCode") == 0,
                         f"{state.get('Status')} {state.get('ExitCode')}")


def check_env_file(ctx: Context, env_file: Path) -> None:
    outside = all(not env_file.resolve().is_relative_to(root.resolve()) for root in (ctx.repo_root, ctx.frontend))
    ctx.report.check("X1", "the env file is outside both checkouts", outside)
    if os.name == "posix":
        file_mode = env_file.stat().st_mode & 0o777
        directory_mode = env_file.parent.stat().st_mode & 0o777
        ctx.report.check("X1", "the env file is 0600 in a 0700 directory", file_mode == 0o600 and directory_mode == 0o700,
                         f"{file_mode:o} in {directory_mode:o}")
    else:
        ctx.report.skip("X1", "the env file is 0600 in a 0700 directory", f"no POSIX modes on {sys.platform}")


# --------------------------------------------------------------------------------------------------------------------
# Logs (X2)


def log_coverage_problems(services: list[str], collected: dict, unreadable: list[str]) -> list[str]:
    """Why the scan would not cover the whole stack: a log 'docker logs' could not read, or a service without any
    container whose log was read."""
    seen = {service for service, _ in collected.values()}
    return unreadable + [f"no log read for {service}" for service in services if service not in seen]


def check_logs(ctx: Context) -> None:
    """No generated secret, token or query marker in any container's log; body markers only at the test destination."""
    ctx.collect_logs()
    services = ctx.stack.services()
    missing = log_coverage_problems(services, ctx.collected_logs, ctx.unreadable_logs)
    ctx.report.check("X2", f"the logs of all {len(services)} services were read ({len(ctx.collected_logs)} containers)",
                     not missing, missing)
    problems = []
    for container_id, (service, text) in sorted(ctx.collected_logs.items(), key=lambda item: item[1][0]):
        found = ctx.redactor.find(text, SECRET_NAMES + (ADMIN_PASSWORD_NAME, DASHBOARD_ONE_TIME_PASSWORD_NAME,
                                                        DASHBOARD_PASSWORD_NAME, "QUERY_MARKER"))
        if service != "test-destination":
            # V4 (M1-7): the privacy phase's markers reach no log but the test destination's.
            found.update(ctx.redactor.find(text, ("BODY_MARKER", *PRIVACY_MARKERS)))
        if found:
            problems.append(f"{service} {container_id[:12]}: {found}")
    ctx.report.check("X2", f"no generated secret, token or marker in the logs of {len(ctx.collected_logs)} containers "
                           "(body markers only at the test destination)", not problems, problems)
