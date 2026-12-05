"""Persistence (I12, TD-8): the whole stack recreated on its existing volumes, compared row by row by identifier.

The phase follows two events of its own. One is delivered before the recreation. The other is accepted while Delivery
is stopped, so at 'down' it exists only in Ingestion's tables and as a persistent message in delivery.events. After
'up', Delivery consumes that message under the same Broker Message ID. Ingestion republishes only PENDING records, and
this one is DISPATCHED, unchanged; so the message can only have come from the broker's volume.
"""

from .checks_infra import OWNED_DATABASE, isolation_matrix
from .checks_outages import accept, delivered, wait_stopped, waiting_message
from .checks_auth import check_install_after_recreation
from .context import DELIVERY_DB, INGESTION_DB, KEYCLOAK_DB, MANAGEMENT_DB, QUEUE, Context
from .poll import wait_until
from .run import LABEL

_SHA256_OF_TEXT = "encode(sha256(convert_to({}, 'UTF8')), 'hex')"

# Every row by its stable identifier (the first column), with the values that must survive a recreation. Bodies are
# compared by the SHA-256 PostgreSQL computes over the stored bytes; a token or a URL only by its SHA-256. Timestamps a
# restart may rewrite (synced_at, updated_at, next_attempt_at, lease_expires_at) are left out.
PERSISTED_ROWS = (
    ("postgres", "database", "select datname, pg_get_userbyid(datdba) from pg_database where datname like 'hookferry_%'"),
    ("postgres", "role", "select rolname, rolsuper, rolcanlogin, rolcreatedb, rolcreaterole from pg_roles "
                         "where rolname like '%_svc'"),
    (MANAGEMENT_DB, "project", "select id, name, created_at from project"),
    (MANAGEMENT_DB, "endpoint", "select id, project_id, status, config_version, created_at, "
                                f"{_SHA256_OF_TEXT.format('ingest_token')}, {_SHA256_OF_TEXT.format('destination_url')} "
                                "from endpoint"),
    (INGESTION_DB, "endpoint_replica", "select endpoint_id, encode(ingest_token_sha256, 'hex'), status, config_version "
                                       "from endpoint_replica"),
    (INGESTION_DB, "intake_event", "select event_id, endpoint_id, correlation_id, received_at, body_size, "
                                   "encode(body_sha256, 'hex'), encode(sha256(body), 'hex') from intake_event"),
    (INGESTION_DB, "outbox_message", "select message_id, event_id, status, publish_attempts, created_at, dispatched_at "
                                     "from outbox_message"),
    (DELIVERY_DB, "endpoint_replica", "select endpoint_id, project_id, status, config_version, "
                                      f"{_SHA256_OF_TEXT.format('destination_url')} from endpoint_replica"),
    (DELIVERY_DB, "event", "select event_id, endpoint_id, correlation_id, received_at, stored_at, body_size, "
                           "encode(body_sha256, 'hex'), encode(sha256(body), 'hex') from event"),
    (DELIVERY_DB, "processed_message", "select message_id, event_id, message_type from processed_message"),
    (DELIVERY_DB, "delivery_run", "select run_id, event_id, kind, status, attempt_count, created_at, finished_at "
                                  "from delivery_run"),
    (DELIVERY_DB, "delivery_attempt", "select attempt_id, run_id, attempt_number, outcome, status_code, started_at, "
                                      "finished_at from delivery_attempt"),
    # Keycloak's own tables (M1-2): its realms, accounts and clients, a client secret only by its SHA-256.
    (KEYCLOAK_DB, "realm", "select name, id, enabled, ssl_required from realm"),
    (KEYCLOAK_DB, "user_entity", "select r.name || '/' || u.username, u.id, u.enabled, u.created_timestamp "
                                 "from user_entity u join realm r on r.id = u.realm_id"),
    (KEYCLOAK_DB, "client", "select r.name || '/' || c.client_id, c.id, c.enabled, "
                            + _SHA256_OF_TEXT.format("coalesce(c.secret, '')") + " from client c "
                            "join realm r on r.id = c.realm_id"),
)


def persisted_state(ctx: Context) -> dict[str, dict[str, str]]:
    """table -> {identifier: the row's other values}, for the databases and the broker. Never printed."""
    state = {}
    for database, table, sql in PERSISTED_ROWS:
        rows = ctx.stack.psql(database, f"{sql} order by 1").splitlines()
        state[f"{database}.{table}"] = dict(row.split("|", 1) if "|" in row else (row, "") for row in rows if row)
    vhost = ctx.values["RABBITMQ_DEFAULT_VHOST"]
    state["rabbitmq.vhost"] = {item["name"]: "" for item in ctx.stack.rabbitmqctl("list_vhosts", "name")}
    state["rabbitmq.user"] = {item["user"]: str(item.get("tags")) for item in ctx.stack.rabbitmqctl("list_users")}
    # delivery.events is followed by its message's identifier instead: Delivery consumes it after 'up'.
    state["rabbitmq.queue"] = {
        item["name"]: f"durable={item['durable']} type={item['type']}"
                      + ("" if item["name"] == QUEUE else f" messages={item['messages']}")
        for item in ctx.stack.rabbitmqctl("list_queues", "-p", vhost, "name", "durable", "type", "messages")
    }
    return state


def rows_of_event(state: dict, event_id: str, message_id: str) -> dict[str, set[str]]:
    """Delivery's rows for one event: the event, its processed message, its runs and their attempts."""
    runs = {key for key, values in state.get(f"{DELIVERY_DB}.delivery_run", {}).items()
            if values.split("|", 1)[0] == event_id}
    attempts = {key for key, values in state.get(f"{DELIVERY_DB}.delivery_attempt", {}).items()
                if values.split("|", 1)[0] in runs}
    return {f"{DELIVERY_DB}.event": {event_id}, f"{DELIVERY_DB}.processed_message": {message_id},
            f"{DELIVERY_DB}.delivery_run": runs, f"{DELIVERY_DB}.delivery_attempt": attempts}


def missing_identifiers(state: dict, expected: dict[str, set[str]]) -> list[str]:
    """The expected identifiers a state does not hold, so a comparison can never pass on an empty or partial read."""
    problems = [f"{table} {key}: not found" for table, keys in sorted(expected.items())
                for key in sorted(keys) if key not in state.get(table, {})]
    return problems + [f"{table}: no row expected for the event" for table, keys in sorted(expected.items()) if not keys]


def row_differences(before: dict, after: dict, allowed_new: dict[str, set[str]]) -> list[str]:
    """Every identifier before must be there after, with the same values; a new identifier must be in allowed_new.
    Reported by table and identifier only, never with the values."""
    problems = []
    for table in sorted(before.keys() | after.keys()):
        old, new = before.get(table, {}), after.get(table, {})
        problems += [f"{table} {key}: gone" for key in sorted(old.keys() - new.keys())]
        problems += [f"{table} {key}: changed" for key in sorted(old.keys() & new.keys()) if old[key] != new[key]]
        problems += [f"{table} {key}: added" for key in sorted(new.keys() - old.keys())
                     if key not in allowed_new.get(table, set())]
    return problems


def _dispatched(ctx: Context, event_id: str) -> str:
    found = wait_until("the outbox record to be dispatched", lambda: ctx.outbox(event_id), 30,
                       until=lambda rows: [status for _, status in rows] == ["DISPATCHED"])
    return found[0][0]


def check_persistence(ctx: Context) -> None:
    first = accept(ctx, "I12", "a webhook to deliver before the recreation is accepted", "I12-delivered")
    first_message = _dispatched(ctx, first.event_id)
    delivered(ctx, "I12", "it is delivered: its run SUCCEEDED, the destination received it", first, first_message)

    ctx.docker.run(["stop", ctx.stack.container("delivery-service")])
    wait_stopped(ctx, "delivery-service")
    queued = accept(ctx, "I12", "Delivery stopped: a webhook to leave in the queue is accepted", "I12-queued")
    queued_message = _dispatched(ctx, queued.event_id)
    ctx.report.check("I12", "its message waits in delivery.events by its Broker Message ID, persistent",
                     waiting_message(ctx, queued_message) is not None)

    before = persisted_state(ctx)
    expected = {f"{INGESTION_DB}.intake_event": {first.event_id, queued.event_id},
                f"{INGESTION_DB}.outbox_message": {first_message, queued_message},
                **rows_of_event(before, first.event_id, first_message)}
    missing = missing_identifiers(before, expected)
    ctx.report.check("I12", "before: the rows hold both events, their messages, and the delivered event's Delivery "
                            "event, processed message, run and attempt, by identifier", not missing, missing)

    ctx.collect_logs()  # down removes the containers and their logs
    ctx.stack.compose("down", "--timeout", "70", timeout_seconds=300)
    volumes = ctx.docker.text("volume", "ls", "-q", "--filter", f"label={LABEL}={ctx.run_id}").split()
    ctx.report.check("I12", "down without -v keeps both volumes", len(volumes) == 2, len(volumes))
    ctx.stack.compose("up", "-d", "--no-build", "--wait", "--wait-timeout", "240", timeout_seconds=300)

    delivered(ctx, "I12", "after up, Delivery consumed the message that waited across down and up: the same Broker "
                          "Message ID, its run SUCCEEDED, the destination received the same body", queued, queued_message)
    after = persisted_state(ctx)
    differences = row_differences(before, after, rows_of_event(after, queued.event_id, queued_message))
    ctx.report.check("I12", f"after up: all {sum(len(rows) for rows in before.values())} rows and broker objects are "
                            "kept by identifier with the same values (databases, roles, the endpoint, events with "
                            "their body hashes, outbox records, processed messages, runs, attempts, vhosts, users, "
                            "queues); the only new rows are the queued event's in Delivery", not differences, differences)
    stored = ctx.stored_body_sha256(DELIVERY_DB, "event", queued.event_id)
    ctx.report.check("I12", "Delivery stored the queued event's body with the hash of the body sent",
                     stored == queued.body_sha256)
    rows = isolation_matrix(ctx)
    own = sorted(f"{role}->{db}" for kind, role, db, result in rows
                 if kind == "own" and OWNED_DATABASE.get(role) == db and result == "allowed")
    ctx.report.check("I12", "each role's password still opens its own database", len(own) == len(OWNED_DATABASE), own)
    check_install_after_recreation(ctx)
