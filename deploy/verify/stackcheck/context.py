"""What every check phase gets: the run's stack, its values, and the observations the checks share.

Each observation reads one record by its identifier (event ID, Broker Message ID, correlation ID), so a check finds its
own data and never depends on another check's.
"""

import hashlib
import re
from base64 import b64decode
from dataclasses import dataclass, field
from pathlib import Path
from typing import Optional
from urllib.error import URLError
from urllib.parse import quote

from . import httpraw
from .browser import Browser
from .docker import Docker, DockerError
from .report import Report
from .run import Stack
from .secret_values import Redactor
from .settings import Settings

INGESTION_DB, DELIVERY_DB, MANAGEMENT_DB = "hookferry_ingestion", "hookferry_delivery", "hookferry_management"
KEYCLOAK_DB = "hookferry_keycloak"
UUID = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
QUEUE = "delivery.events"


class Abort(Exception):
    """A failure that leaves later phases nothing to check: they are skipped, cleanup still runs."""


@dataclass
class Accepted:
    event_id: str
    correlation_id: str
    body_sha256: str


@dataclass
class Context:
    report: Report
    docker: Docker
    stack: Stack
    settings: Settings
    run_id: str
    values: dict[str, str]  # the env file's values, secrets included: never printed
    redactor: Redactor
    repo_root: Path
    frontend: Path
    compose_digests: dict[str, str]  # image name -> pinned digest
    probe_count: int = 0
    collected_logs: dict = None  # container ID -> (service, log text)
    unreadable_logs: list = field(default_factory=list)  # containers whose log 'docker logs' could not read
    browser: Optional[Browser] = None  # signed in as the dashboard user (M1-3): checks_login.ensure_signed_in

    # ---- logs

    def collect_logs(self) -> None:
        """Keeps every project container's log, so a log scan still sees containers that were recreated since. A log
        that cannot be read is recorded, and fails X2: an unread log is never counted as a clean one."""
        if self.collected_logs is None:
            self.collected_logs = {}
        rows = self.docker.text("ps", "-a", "--no-trunc", "--filter", f"label=com.docker.compose.project={self.stack.project}",
                                "--format", '{{.ID}} {{.Label "com.docker.compose.service"}}')
        for row in rows.splitlines():
            container_id, _, service = row.partition(" ")
            result = self.docker.run(["logs", container_id], check=False)
            if result.returncode != 0:
                self.unreadable_logs.append(f"{service} {container_id[:12]}: "
                                            f"{self.docker.describe_failure(['logs'], result)}")
                continue
            self.collected_logs[container_id] = (service, result.stdout + result.stderr)

    # ---- identities

    def probe_name(self) -> str:
        """The next helper container's name: <project>-probe-<n>."""
        self.probe_count += 1
        return f"{self.stack.project}-probe-{self.probe_count}"

    def compose_image(self, name: str) -> str:
        """An image of the Compose files by its pinned digest, for helper containers: never anything else."""
        return f"{name}@{self.compose_digests[name]}"

    def correlation_id(self, suffix: str) -> str:
        return f"s14-{self.run_id}-{suffix}"

    @property
    def token(self) -> str:
        return self.values["HOOKFERRY_DEV_SEED_TOKEN"]

    @property
    def query_marker(self) -> str:
        return self.redactor.markers["QUERY_MARKER"]

    @property
    def body_marker(self) -> str:
        return self.redactor.markers["BODY_MARKER"]

    @property
    def dashboard(self) -> int:
        return self.settings.port("dashboard")

    @property
    def webhook_port(self) -> int:
        return self.settings.port("webhook")

    # ---- requests

    def send_webhook(self, suffix: str, payload: Optional[bytes] = None) -> tuple[httpraw.Response, Optional[Accepted]]:
        """POSTs a JSON body holding the body marker through the edge; returns the response and, on 200, the event."""
        correlation_id = self.correlation_id(suffix)
        body = payload or ('{"check":"%s","marker":"%s"}' % (suffix, self.body_marker)).encode()
        response = httpraw.request(self.webhook_port, "POST", f"/hooks/{self.token}", body=body,
                                   correlation_id=correlation_id, headers=["Content-Type: application/json"])
        event_id = response.json().get("eventId") if response.status == 200 else None
        event_id = event_id if is_uuid(event_id) else None  # it goes into the SQL of later observations
        accepted = Accepted(event_id, correlation_id, hashlib.sha256(body).hexdigest()) if event_id else None
        return response, accepted

    def dashboard_get(self, target: str, correlation_id: Optional[str] = None) -> httpraw.Response:
        """A GET through the edge, with the signed-in browser's cookies once a phase has signed in: the BFF answers
        /api/ only with a session (M1-3)."""
        if self.browser is not None:
            return self.browser.send("GET", target, correlation_id=correlation_id)
        return httpraw.request(self.dashboard, "GET", target, correlation_id=correlation_id)

    def event_detail(self, event_id: str) -> Optional[dict]:
        response = self.dashboard_get(f"/api/delivery/events/{event_id}")
        return response.json() if response.status == 200 else None

    # ---- Ingestion

    def stored(self, correlation_id: str) -> int:
        return int(self.stack.psql(INGESTION_DB, f"select count(*) from intake_event where correlation_id = '{correlation_id}'"))

    def intake_rows(self, event_id: str) -> int:
        return int(self.stack.psql(INGESTION_DB, f"select count(*) from intake_event where event_id = '{event_id}'"))

    def outbox(self, event_id: str) -> list[tuple[str, str]]:
        """(Broker Message ID, status) of the event's outbox records."""
        rows = self.stack.psql(INGESTION_DB, f"select message_id || ' ' || status from outbox_message "
                                             f"where event_id = '{event_id}'")
        return [tuple(row.split(" ", 1)) for row in rows.splitlines() if row]

    # ---- Delivery

    def delivery_event_rows(self, event_id: str) -> int:
        return int(self.stack.psql(DELIVERY_DB, f"select count(*) from event where event_id = '{event_id}'"))

    def processed(self, message_id: str) -> list[str]:
        """The event IDs recorded for a Broker Message ID by the idempotent consumer."""
        rows = self.stack.psql(DELIVERY_DB, f"select event_id from processed_message where message_id = '{message_id}'")
        return [row for row in rows.splitlines() if row]

    def runs(self, event_id: str) -> list[tuple[str, str, int]]:
        """(kind, status, attempt count) of every run of the event."""
        rows = self.stack.psql(DELIVERY_DB, f"select kind || ' ' || status || ' ' || attempt_count from delivery_run "
                                            f"where event_id = '{event_id}' order by created_at")
        return [(kind, status, int(count)) for kind, status, count in (row.split(" ") for row in rows.splitlines() if row)]

    def attempts(self, event_id: str) -> list[tuple[str, str]]:
        """(outcome, status code) of every attempt of the event's runs, by number."""
        rows = self.stack.psql(DELIVERY_DB, "select coalesce(a.outcome, '-') || ' ' || coalesce(a.status_code::text, '-') "
                                            "from delivery_attempt a join delivery_run r on r.run_id = a.run_id "
                                            f"where r.event_id = '{event_id}' order by a.attempt_number")
        return [tuple(row.split(" ", 1)) for row in rows.splitlines() if row]

    def run_status(self, event_id: str) -> Optional[str]:
        runs = self.runs(event_id)
        return runs[-1][1] if runs else None

    def stored_body_sha256(self, database: str, table: str, event_id: str) -> str:
        return self.stack.psql(database, f"select encode(sha256(body), 'hex') from {table} where event_id = '{event_id}'")

    # ---- networks

    def address(self, container: str, network: str = "default") -> str:
        """A container's address on one of the project's networks, or "" when it is not on that network."""
        name = f"{self.stack.project}_{network}"
        return self.docker.text("inspect", "--format",
                                '{{with index .NetworkSettings.Networks "%s"}}{{.IPAddress}}{{end}}' % name, container)

    def tcp_get(self, container: str, address: str, target: str, port: int = 8080) -> tuple[str, int]:
        """A GET to address:port, sent with BusyBox nc from inside a container: (the answer's status line or "", nc's
        exit status). Only an answer proves a TCP connection, whatever its status. Without one, nc exits 1 when the
        connection is refused or its 3 s timeout passes; 126 or 127 would mean nc did not run at all."""
        message = f"GET {target} HTTP/1.1\r\nHost: {address}:{port}\r\nConnection: close\r\n\r\n".encode()
        result = self.docker.run(["exec", "-i", container, "nc", "-w", "3", address, str(port)],
                                 input_bytes=message, check=False, timeout_seconds=30)
        return status_line(result.stdout), result.returncode

    # ---- RabbitMQ

    def queue_counts(self, queue: str = QUEUE) -> Optional[tuple[int, int]]:
        """(ready, unacknowledged) messages, read with rabbitmqctl inside the container: no credentials."""
        try:
            queues = self.stack.rabbitmqctl("list_queues", "-p", self.values["RABBITMQ_DEFAULT_VHOST"], "name",
                                            "messages_ready", "messages_unacknowledged")
        except (DockerError, ValueError):  # the broker is starting or stopped: no observation
            return None
        for item in queues:
            if item["name"] == queue:
                return int(item["messages_ready"]), int(item["messages_unacknowledged"])
        return None

    def peek_messages(self, queue: str = QUEUE, count: int = 20) -> list[dict]:
        """The messages waiting in a queue, through the management API, put back unchanged (requeued)."""
        vhost = quote(self.values["RABBITMQ_DEFAULT_VHOST"], safe="")
        url = f"http://127.0.0.1:{self.settings.port('rabbitmq_ui')}/api/queues/{vhost}/{quote(queue, safe='')}/get"
        credentials = (self.values["RABBITMQ_DEFAULT_USER"], self.values["RABBITMQ_DEFAULT_PASS"])
        payload = {"count": count, "ackmode": "ack_requeue_true", "encoding": "auto", "truncate": 1}
        return httpraw.get_json(url, credentials, "POST", payload) or []

    # ---- the test destination

    def destination_requests(self, event_id: str) -> list[dict]:
        """What the test destination received for one event, matched by X-HookFerry-Event-Id."""
        url = f"http://127.0.0.1:{self.settings.port('destination')}/__admin/requests/find"
        criteria = {"method": "POST", "url": "/hook", "headers": {"X-HookFerry-Event-Id": {"equalTo": event_id}}}
        try:
            return httpraw.get_json(url, None, "POST", criteria).get("requests", [])
        except (URLError, OSError, ValueError):
            return []

    @staticmethod
    def request_body_sha256(logged: dict) -> str:
        return hashlib.sha256(b64decode(logged.get("bodyAsBase64") or "")).hexdigest()

    @staticmethod
    def request_header_names(logged: dict) -> list[str]:
        return [name.lower() for name in (logged.get("headers") or {})]


def status_line(answer: str) -> str:
    """The status line an HTTP answer starts with, or "" when the text is not one."""
    first = answer.split("\n", 1)[0].strip()
    return first if re.match(r"HTTP/1\.[01] \d{3}\b", first) else ""


def is_uuid(value: object) -> bool:
    return isinstance(value, str) and bool(UUID.match(value))
