"""The edge's routing, limits, headers and logs (TD-53), ported from S13's acceptance checks.

Requests the edge must refuse carry their own correlation ID, and the check confirms nothing was stored under it.
Query strings and header values carry the run's query marker, which must never reach a log.
"""

import hashlib
import itertools
import json
import os
import re
from concurrent.futures import ThreadPoolExecutor

from . import checks_login
from .context import INGESTION_DB, Context
from .httpraw import Response, exchange, request
from .poll import wait_until

CSP_DASHBOARD = ("default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; font-src 'self'; "
                 "connect-src 'self'; manifest-src 'self'; form-action 'self'; base-uri 'none'; object-src 'none'; "
                 "frame-ancestors 'none'")
CSP_WEBHOOK = "default-src 'none'; frame-ancestors 'none'"
IMMUTABLE = "public, max-age=31536000, immutable"
MIB = 1048576
ROUTES = {"webhook", "api", "auth-login", "session", "operations", "management", "shell", "auth", "auth-resources", "refused"}
PAGE_HOST = "hookferry.localhost"  # pages answer only for this name; localhost and 127.0.0.1 are sent to it (M1-3)
# What the Nginx image's own entrypoint prints on stdout before Nginx starts, such as "/docker-entrypoint.sh: Launching
# /docker-entrypoint.d/30-tune-worker-processes.sh": fixed text, not requests.
ENTRYPOINT_LINE = re.compile(r"^(?:/docker-entrypoint\.sh|\d{2}-[a-z0-9-]+\.(?:sh|envsh)): ")
ANY_EVENT_ID = "0f8fad5b-d9cb-469f-a165-70867728950e"
READINESS = "/actuator/health/readiness"


def security_problems(response: Response, listener: str) -> list[str]:
    if listener == "dashboard":
        expected = {"content-security-policy": CSP_DASHBOARD, "x-content-type-options": "nosniff",
                    "referrer-policy": "no-referrer", "x-frame-options": "DENY",
                    "permissions-policy": "camera=(), microphone=(), geolocation=(), payment=(), usb=()",
                    "cross-origin-opener-policy": "same-origin", "cross-origin-resource-policy": "same-origin"}
        absent = []
    else:
        expected = {"content-security-policy": CSP_WEBHOOK, "x-content-type-options": "nosniff",
                    "referrer-policy": "no-referrer"}
        absent = ["x-frame-options", "permissions-policy", "cross-origin-opener-policy", "cross-origin-resource-policy"]
    problems = [f"{name}={response.all(name)}" for name, value in expected.items() if response.all(name) != [value]]
    problems += [f"{name} present" for name in absent if response.all(name)]
    server = response.first("server")
    if server and re.search(r"\d", server):
        problems.append("server version shown")
    return problems


def resolved_addresses(output: str) -> list[str]:
    """The addresses BusyBox nslookup found for a name: every 'Address:' line but the server's, which follows
    'Server:'. Its exit status cannot tell: a name the upstream DNS answers with no record prints
    "*** Can't find <name>: No answer" and exits 0, while NXDOMAIN exits 1."""
    lines = [line.strip() for line in output.splitlines()]
    return [line.split(":", 1)[1].strip() for index, line in enumerate(lines)
            if line.startswith("Address:") and not (index and lines[index - 1].startswith("Server:"))]


def absolute_name(name: str) -> str:
    """The name nslookup is given: absolute, with a trailing dot. BusyBox nslookup sends a name without a dot only with
    each search domain of /etc/resolv.conf appended, never as it is. Docker copies the host's search domains into the
    container, so on a host that has one, as GitHub's runners have, 'nslookup bff-service' asks only for
    bff-service.<domain> and gets NXDOMAIN, and a name the container can resolve looks unresolvable. 'bff-service.'
    asks for exactly the name, on every host."""
    return name if name.endswith(".") else name + "."


def is_edge_problem(response: Response, status: int, kind: str) -> bool:
    """True for the edge's own Problem Details of this status and type."""
    return (response.status == status and response.first("content-type") == "application/problem+json"
            and response.json().get("type") == "urn:hookferry:problem:" + kind)


class EdgeChecks:
    def __init__(self, ctx: Context):
        self.ctx = ctx
        self.report = ctx.report
        self.token = ctx.token
        self.marker = ctx.query_marker
        self.hook = ctx.webhook_port
        self.dash = ctx.dashboard
        self._sequence = itertools.count(1)

    def cid(self, check_id: str) -> str:
        return self.ctx.correlation_id(f"{check_id}-{next(self._sequence)}")

    def leaks(self, body: bytes) -> list[str]:
        text = body.decode("latin-1")
        suspicious = (self.token, self.marker, "ingestion-service", "delivery-service", "bff-service", "shell:8080",
                      "operations:8080", "172.", "/hooks", "nginx")
        return [item for item in suspicious if item in text]

    def problem(self, response: Response, status: int, kind: str, listener: str, allow=None, head=False) -> list[str]:
        """What differs from the edge's own Problem Details for this status."""
        problems = []
        if response.status != status:
            problems.append(f"status {response.status}")
        if (response.first("content-type") or "") != "application/problem+json":
            problems.append(f"content-type {response.first('content-type')}")
        if response.all("cache-control") != ["no-store"]:
            problems.append(f"cache-control {response.all('cache-control')}")
        if allow is not None and response.all("allow") != [allow]:
            problems.append(f"allow {response.all('allow')}")
        if allow is None and response.all("allow"):
            problems.append("unexpected allow")
        if head:
            if response.body:
                problems.append("HEAD has a body")
        else:
            document = response.json()
            if document != {"type": "urn:hookferry:problem:" + kind, "title": document.get("title"), "status": status}:
                problems.append("body " + response.body.decode("latin-1")[:80])
            if self.leaks(response.body):
                problems.append("leak in body")
        return problems + security_problems(response, listener)

    def bff_problem(self, response: Response, status: int, kind: str) -> list[str]:
        """What differs from the BFF's own Problem Details for this status, passed on by the edge with the dashboard's
        security headers. Unlike the edge's, they carry the request's correlation ID and a fixed instance."""
        problems = []
        if response.status != status:
            problems.append(f"status {response.status}")
        if (response.first("content-type") or "") != "application/problem+json":
            problems.append(f"content-type {response.first('content-type')}")
        if response.all("cache-control") != ["no-store"]:
            problems.append(f"cache-control {response.all('cache-control')}")
        document = response.json()
        if document.get("type") != "urn:hookferry:problem:" + kind or document.get("status") != status:
            problems.append("body " + response.body.decode("latin-1")[:80])
        if not document.get("correlationId") or document.get("correlationId") != response.first("x-correlation-id"):
            problems.append("no correlation ID: not the BFF's")
        if document.get("instance") not in ("/", "/api/delivery/events"):
            problems.append(f"instance {document.get('instance')}")
        if self.leaks(response.body):
            problems.append("leak in body")
        return problems + security_problems(response, "dashboard")

    def expect_problem(self, check_id, name, response, status, kind, listener, allow=None, head=False) -> bool:
        problems = self.problem(response, status, kind, listener, allow, head)
        return self.report.check(check_id, name, not problems, "; ".join(problems))

    def stored(self, correlation_id: str) -> int:
        return self.ctx.stored(correlation_id)

    # ----------------------------------------------------------------------------------------------------------------

    def webhook_listener(self) -> None:
        token = self.token
        cid = self.cid("E1")
        response = request(self.hook, "POST", f"/hooks/{token}", body=b'{"a":1}', correlation_id=cid,
                           headers=["Content-Type: application/json"])
        self.report.check("E1", "a valid webhook is accepted and stored", response.status == 200 and self.stored(cid) == 1,
                          response.status)
        self.report.check("E1", "webhook security headers only, Cache-Control no-store, correlation ID echoed",
                          not security_problems(response, "webhook") and response.all("cache-control") == ["no-store"]
                          and response.first("x-correlation-id") == cid, security_problems(response, "webhook"))

        for method in ("GET", "PUT", "DELETE", "PATCH", "OPTIONS"):
            response = request(self.hook, method, f"/hooks/{token}", correlation_id=self.cid("E2"),
                               body=b"x" if method in ("PUT", "PATCH") else None)
            self.expect_problem("E2", f"{method} on the webhook route: 405, Allow: POST", response, 405,
                                "method-not-allowed", "webhook", allow="POST")
        response = request(self.hook, "HEAD", f"/hooks/{token}", correlation_id=self.cid("E2"))
        self.expect_problem("E2", "HEAD on the webhook route: 405, no body", response, 405, "method-not-allowed",
                            "webhook", allow="POST", head=True)

        not_found = {
            "root": "/", "/hooks": "/hooks", "/hooks/": "/hooks/", "token too short (42)": f"/hooks/{token[:42]}",
            "token too long (65)": f"/hooks/{(token * 2)[:65]}", "token with a dot": f"/hooks/{token[:-1]}.",
            "token with a plus": f"/hooks/{token[:-1]}+", "trailing slash": f"/hooks/{token}/",
            "extra segment": f"/hooks/{token}/x", "upper-case root": f"/HOOKS/{token}",
            "internal API": "/internal/config/endpoints", "actuator": "/actuator/health", "OpenAPI": "/v3/api-docs",
            "dashboard API": "/api/delivery/events", "error path": "/error", "Shell page": "/operations/events",
        }
        bad = []
        for name, target in not_found.items():
            cid = self.cid("E2")
            response = request(self.hook, "POST", f"{target}?{self.marker}=1", body=b"{}", correlation_id=cid)
            problems = self.problem(response, 404, "not-found", "webhook") + (["stored"] if self.stored(cid) else [])
            if problems:
                bad.append(f"{name}: {'; '.join(problems)}")
        self.report.check("E2", f"{len(not_found)} other paths on the webhook listener: 404, nothing stored", not bad, bad)

        noncanonical = {
            "double slash before token": f"/hooks//{token}", "leading double slash": f"//hooks/{token}",
            "dot segment": f"/hooks/./{token}", "leading dot segment": f"/./hooks/{token}",
            "dot-dot segment": f"/hooks/../hooks/{token}", "trailing dot-dot": f"/hooks/{token}/..",
            "trailing dot": f"/hooks/{token}/.", "percent-encoded token character": f"/hooks/%{ord(token[0]):02X}{token[1:]}",
            "encoded slash": f"/hooks%2F{token}", "encoded dot segment": f"/hooks/%2e%2e/hooks/{token}",
            "semicolon parameter": f"/hooks/{token};jsessionid=1", "semicolon in root": f"/hooks;x/{token}",
            "backslash": f"/hooks\\{token}",
        }
        bad = []
        for name, target in noncanonical.items():
            cid = self.cid("E2")
            response = request(self.hook, "POST", f"{target}?{self.marker}=1", body=b"{}", correlation_id=cid)
            problems = self.problem(response, 404, "not-found", "webhook") + (["stored"] if self.stored(cid) else [])
            if problems:
                bad.append(f"{name}: {'; '.join(problems)}")
        self.report.check("E2", f"{len(noncanonical)} non-canonical webhook targets: 404, nothing stored", not bad, bad)

        cid = self.cid("E2")
        response = request(self.hook, "POST", f"/hooks/{token}#{self.marker}", body=b"{}", correlation_id=cid)
        self.report.check("E2", "a fragment in the target is refused, nothing stored",
                          response.status in (400, 404) and self.stored(cid) == 0, response.status)
        cid = self.cid("E2")
        response = request(self.hook, None, None, correlation_id=cid, body=b"{}",
                           request_line=f"POST http://localhost:{self.hook}/hooks/{token}?{self.marker}=1 HTTP/1.1")
        self.expect_problem("E2", "absolute-form target: 400", response, 400, "bad-request", "webhook")
        self.report.check("E2", "absolute-form target: nothing stored", self.stored(cid) == 0)
        response = request(self.hook, None, None, request_line="OPTIONS * HTTP/1.1")
        self.report.check("E2", "asterisk-form target: 400 Problem Details",
                          response.status == 400 and response.first("content-type") == "application/problem+json",
                          response.status)
        cid = self.cid("E2")
        response = request(self.hook, "POST", "/hooks/" + "A" * 43, body=b"{}", correlation_id=cid)
        document = response.json()
        self.report.check("E2", "an unknown token: Ingestion's own 404 passes through, with the webhook headers",
                          response.status == 404 and "correlationId" in document
                          and str(document.get("type", "")).startswith("urn:hookferry:problem:")
                          and not security_problems(response, "webhook") and self.stored(cid) == 0,
                          f"{response.status} {document.get('type')}")

        query = f"a=1&b=%2F%3F%23&c=&c=x&d=..%2F..&e=//x/./y&f=%25&g=+plus%20&h=%C3%A9&{self.marker}=1"
        for name, target, expected in (("encoded and unusual characters", f"/hooks/{token}?{query}", query),
                                       ("an empty query", f"/hooks/{token}?", ""), ("no query", f"/hooks/{token}", None)):
            cid = self.cid("E1")
            response = request(self.hook, "POST", target, body=b"{}", correlation_id=cid)
            stored = self.ctx.stack.psql(INGESTION_DB, "select coalesce(query_string, '<null>') from intake_event "
                                                       f"where correlation_id = '{cid}'")
            self.report.check("E1", f"the query string reaches Ingestion exactly as sent: {name}",
                              response.status == 200 and stored == ("<null>" if expected is None else expected),
                              response.status)

    def bodies_and_framing(self) -> None:
        token = self.token
        for name, size, chunked, status in (("exactly 1 MiB, Content-Length", MIB, False, 200),
                                            ("exactly 1 MiB, chunked", MIB, True, 200),
                                            ("1 MiB + 1 byte, Content-Length", MIB + 1, False, 413),
                                            ("1 MiB + 1 byte, chunked", MIB + 1, True, 413),
                                            ("3 MiB, Content-Length", 3 * MIB, False, 413),
                                            ("3 MiB, chunked", 3 * MIB, True, 413)):
            data = os.urandom(size)
            cid = self.cid("E3")
            framing = {"chunks": [data[i:i + 65536] for i in range(0, size, 65536)]} if chunked else {"body": data}
            response = request(self.hook, "POST", f"/hooks/{token}?{self.marker}=1", correlation_id=cid,
                               headers=["Content-Type: application/octet-stream"], **framing)
            if status == 200:
                row = self.ctx.stack.psql(INGESTION_DB, "select body_size || ' ' || encode(body_sha256, 'hex') || ' ' || "
                                                        "encode(sha256(body), 'hex') from intake_event "
                                                        f"where correlation_id = '{cid}'").split()
                digest = hashlib.sha256(data).hexdigest()
                self.report.check("E3", f"{name}: 200, stored intact", response.status == 200 and row == [str(size), digest, digest],
                                  response.status)
            else:
                self.expect_problem("E3", f"{name}: 413 from the edge", response, 413, "payload-too-large", "webhook")
                self.report.check("E3", f"{name}: nothing stored", self.stored(cid) == 0)

        def raw(check_id, name, lines, body, status):
            cid = self.cid(check_id)
            head = "\r\n".join([lines[0], "Host: localhost", f"X-Correlation-ID: {cid}", *lines[1:], "Connection: close"])
            response = exchange(self.hook, (head + "\r\n\r\n").encode("utf-8"), body)
            self.report.check(check_id, f"{name}: {status}, nothing stored",
                              response.status == status and self.stored(cid) == 0
                              and response.first("content-type") == "application/problem+json",
                              f"{response.status} {response.first('content-type')}")

        raw("E4", "Content-Length with Transfer-Encoding",
            [f"POST /hooks/{token} HTTP/1.1", "Content-Length: 5", "Transfer-Encoding: chunked"],
            b"5\r\nhello\r\n0\r\n\r\n", 400)
        raw("E4", "an unknown Transfer-Encoding", [f"POST /hooks/{token} HTTP/1.1", "Transfer-Encoding: gzip, chunked"],
            b"5\r\nhello\r\n0\r\n\r\n", 501)
        raw("E4", "two Host headers", [f"POST /hooks/{token} HTTP/1.1", "Host: evil.example", "Content-Length: 2"],
            b"{}", 400)
        cid = self.cid("E4")
        response = exchange(self.hook, (f"POST /hooks/{token}?{self.marker}=1 HTTP/1.1\r\nX-Correlation-ID: {cid}\r\n"
                                        "Content-Length: 2\r\nConnection: close\r\n\r\n").encode(), b"{}")
        self.report.check("E4", "HTTP/1.1 without Host: 400, nothing stored", response.status == 400 and self.stored(cid) == 0,
                          response.status)

        cid = self.cid("E4")
        response = request(self.hook, "POST", f"/hooks/{token}", correlation_id=cid, body=b"{}",
                           headers=[f"X-Big: {self.marker}" + "x" * 9000])
        self.expect_problem("E4", "a header line over 8 KiB: 431", response, 431, "request-header-too-large", "webhook")
        cid2 = self.cid("E4")
        response = request(self.hook, "POST", f"/hooks/{token}?{self.marker}=" + "z" * 9000, correlation_id=cid2, body=b"{}")
        self.expect_problem("E4", "a request line over 8 KiB: 414", response, 414, "uri-too-long", "webhook")
        self.report.check("E4", "oversized header and request line: nothing stored",
                          self.stored(cid) == 0 and self.stored(cid2) == 0)
        for name, line in (("a space in the name", f"Bad Header{self.marker}: 1"), ("a space before the colon", "X-Sp : 1"),
                           ("a leading space", " X-Lead: 1")):
            cid = self.cid("E4")
            response = exchange(self.hook, (f"POST /hooks/{token}?{self.marker}=1 HTTP/1.1\r\nHost: localhost\r\n"
                                            f"X-Correlation-ID: {cid}\r\n{line}\r\nContent-Length: 2\r\n"
                                            "Connection: close\r\n\r\n").encode(), b"{}")
            problems = self.problem(response, 400, "bad-request", "webhook") + (["stored"] if self.stored(cid) else [])
            self.report.check("E4", f"a header name with {name}: 400 from the edge, nothing stored", not problems, problems)
        response = exchange(self.hook, f"POST /hooks/{token} HTTP/2.0\r\nHost: localhost\r\nContent-Length: 2\r\n\r\n"
                            .encode(), b"{}")
        self.expect_problem("E4", "an HTTP/2.0 request line in clear text: 505", response, 505,
                            "http-version-not-supported", "webhook")
        for line in ("X.Dot: 1", "X+Plus: 1", "X_Under: 1"):
            cid = self.cid("E4")
            response = exchange(self.hook, (f"POST /hooks/{token} HTTP/1.1\r\nHost: localhost\r\nX-Correlation-ID: {cid}\r\n"
                                            f"{line}\r\nContent-Length: 2\r\nConnection: close\r\n\r\n").encode(), b"{}")
            stored = self.ctx.stack.psql(INGESTION_DB, f"select headers::text from intake_event where correlation_id = '{cid}'")
            names = [header[0] for header in json.loads(stored)] if stored else []
            self.report.check("E4", f"header name {line.split(':')[0]} reaches Ingestion as sent",
                              response.status == 200 and line.split(":")[0] in names, response.status)
        files = self.ctx.docker.text("exec", self.ctx.stack.container("edge"), "find", "/tmp", "-type", "f").split()
        self.report.check("E3", "no request body or response was written to a file in the edge", files == ["/tmp/nginx.pid"],
                          files)

    def forwarding(self) -> None:
        cid = self.cid("E7")
        response = request(self.hook, "POST", f"/hooks/{self.token}", correlation_id=cid, body=b"{}", headers=[
            "X-Forwarded-For: 203.0.113.7", "X-Forwarded-Host: evil.example", "X-Forwarded-Port: 444",
            "X-Forwarded-Proto: https", "Forwarded: for=198.51.100.1;proto=https", "X-Real-IP: 198.51.100.2"])
        row = self.ctx.stack.psql(INGESTION_DB, "select host(source_ip) || '|' || headers::text from intake_event "
                                                f"where correlation_id = '{cid}'")
        source, _, stored = row.partition("|")
        by_name: dict[str, list[str]] = {}
        for name, value in json.loads(stored) if stored else []:
            by_name.setdefault(name.lower(), []).append(value)
        self.report.check("E7", "spoofed forwarding headers: accepted, the stored source is the peer the edge saw",
                          response.status == 200 and source and not source.startswith(("203.0.113.", "198.51.100.")),
                          f"source {source}")
        self.report.check("E7", "X-Forwarded-For consumed, X-Forwarded-Proto set by the edge, Host and Port removed",
                          "x-forwarded-for" not in by_name and by_name.get("x-forwarded-proto") == ["http"]
                          and "x-forwarded-host" not in by_name and "x-forwarded-port" not in by_name, sorted(by_name))
        self.report.check("E7", "Forwarded and X-Real-IP are stored as sent, never trusted",
                          by_name.get("forwarded") == ["for=198.51.100.1;proto=https"]
                          and by_name.get("x-real-ip") == ["198.51.100.2"])

        shell = self.ctx.stack.container("shell")
        shell_address = self.ctx.docker.text("inspect", "--format",
                                             "{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}", shell)
        cid = self.cid("E7")
        direct = (f"POST /hooks/{self.token} HTTP/1.1\r\nHost: ingestion-service:8080\r\nX-Correlation-ID: {cid}\r\n"
                  "X-Forwarded-For: 203.0.113.9\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}")
        result = self.ctx.docker.run(["exec", "-i", shell, "nc", "-w", "5", "ingestion-service", "8080"],
                                     input_bytes=direct.encode(), check=False)
        source = self.ctx.stack.psql(INGESTION_DB, f"select host(source_ip) from intake_event where correlation_id = '{cid}'")
        self.report.check("E7", "another container on the edge network is not trusted: its own address is stored",
                          result.stdout.startswith("HTTP/1.1 200") and source == shell_address,
                          f"source {source}, container {shell_address}")
        for name in ("postgres", "rabbitmq", "management-service", "delivery-service"):
            self.expect_resolved("the Shell's container", shell, name, False)
        # M1-1: the edge reaches Delivery's query API only through the BFF.
        edge = self.ctx.stack.container("edge")
        self.expect_resolved("the edge", edge, "bff-service", True)
        self.expect_resolved("the edge", edge, "delivery-service", False)
        # Not the name alone: Delivery's address on the default network, tried directly over TCP from the edge
        # network, gets no connection, while the BFF, on both networks, gets an answer from the same address.
        address = self.ctx.address(self.ctx.stack.container("delivery-service"))
        line, exit_code = self.ctx.tcp_get(self.ctx.stack.container("bff-service"), address, READINESS)
        self.report.check("E7", "the BFF reaches Delivery's address over TCP (the control for the next two checks)",
                          line.startswith("HTTP/1.1 200"), f"{line or 'no answer'}, exit {exit_code}")
        for who, container in (("the edge", edge), ("the Shell's container", shell)):
            line, exit_code = self.ctx.tcp_get(container, address, READINESS)
            self.report.check("E7", f"{who} gets no TCP connection to Delivery's address (separate network)",
                              bool(address) and not line and exit_code == 1, f"{line or 'no answer'}, exit {exit_code}")

    def expect_resolved(self, who: str, container: str, name: str, resolvable: bool) -> bool:
        lookup = self.ctx.docker.run(["exec", container, "nslookup", absolute_name(name)], check=False)
        output = lookup.stdout + lookup.stderr
        addresses = resolved_addresses(output)
        return self.report.check("E7", f"{who} {'resolves' if resolvable else 'cannot resolve'} {name}"
                                       f"{'' if resolvable else ' (separate network)'}",
                                 "Server:" in output and bool(addresses) == resolvable,
                                 f"exit {lookup.returncode}, {'addresses ' + str(addresses) if addresses else 'no address'}"
                                 + ("" if "Server:" in output else ", nslookup did not run"))

    def page(self, target: str):
        return request(self.dash, "GET", target, host=f"{PAGE_HOST}:{self.dash}")

    def dashboard(self) -> None:
        response = self.page("/")
        html = response.body.decode("utf-8", "replace")
        self.report.check("E6", "GET /: the Shell's page, dashboard security headers, Cache-Control no-cache",
                          response.status == 200 and (response.first("content-type") or "").startswith("text/html")
                          and not security_problems(response, "dashboard") and response.all("cache-control") == ["no-cache"],
                          security_problems(response, "dashboard"))
        self.report.check("E6", "the page has no inline script or style",
                          not re.search(r"<script(?![^>]*\bsrc=)[^>]*>", html) and "<style" not in html and " style=" not in html)
        assets = re.findall(r'(?:src|href)="(/assets/[^"]+)"', html)
        bad = [f"{asset} {r.status} {r.all('cache-control')}" for asset in assets[:3]
               if (r := self.page(asset)).status != 200 or r.all("cache-control") != [IMMUTABLE]]
        self.report.check("E6", "the Shell's hashed assets: 200, immutable", assets and not bad, bad or len(assets))
        for path in ("/operations/events", f"/operations/events/{ANY_EVENT_ID}", "/management",
                     f"/management/projects/{ANY_EVENT_ID}"):
            response = self.page(path)
            self.report.check("E6", f"deep link {path.split('/')[2] if path.count('/') > 2 else path}: the Shell's page",
                              response.status == 200 and response.body.decode("utf-8", "replace") == html)
        for remote, owner in (("operations", "Operations'"), ("management", "Management's")):
            chunks_response = self.page(f"/apps/{remote}/remoteEntry.js")
            chunks = sorted(set(re.findall(r"assets/[A-Za-z0-9_.-]+\.(?:js|css)",
                                           chunks_response.body.decode("utf-8", "replace"))))
            bad = [f"{chunk} {r.status}" for chunk in chunks[:3]
                   if (r := self.page(f"/apps/{remote}/" + chunk)).status != 200
                   or r.all("cache-control") != [IMMUTABLE]]
            self.report.check("E6", f"{owner} lazy chunks: 200, immutable", chunks and not bad, bad or len(chunks))
            response = self.page(f"/apps/{remote}/assets/missing-0000.js")
            self.report.check("E6", f"a missing {remote} chunk: 404, not cached",
                              response.status == 404 and response.all("cache-control") == ["no-store"], response.status)

        bad = []
        api_targets = ("/api/delivery/events", f"/api/delivery/events/{ANY_EVENT_ID}")
        for method in ("POST", "PUT", "DELETE", "PATCH", "OPTIONS"):
            for target in (*api_targets, "/", "/apps/operations/remoteEntry.js", "/apps/management/remoteEntry.js",
                           "/operations/events", "/management"):
                response = request(self.dash, method, target, body=b"{}" if method != "OPTIONS" else None)
                if target in api_targets and method in ("POST", "PATCH", "DELETE"):
                    # These reach the BFF (sign-out, M1-3; Management's changes, M1-5), whose CSRF protection refuses
                    # them without the token.
                    problems = self.bff_problem(response, 403, "csrf-token-invalid")
                else:
                    allow = "GET, HEAD, POST, PATCH, DELETE" if target in api_targets else "GET, HEAD"
                    problems = self.problem(response, 405, "method-not-allowed", "dashboard", allow=allow)
                if problems:
                    bad.append(f"{method} {target}: {'; '.join(problems)}")
        self.report.check("E5", "other methods on every dashboard route: 405, Allow: GET, HEAD (and POST, PATCH, DELETE "
                                "for /api/); POST, PATCH and DELETE on /api/ refused by the BFF's CSRF protection",
                          not bad, bad)

        reserved = ["/api", "/internal", "/internal/config/endpoints", "/actuator",
                    "/actuator/health", "/v3/api-docs", f"/hooks/{self.token}", "/error", "/apps", "/apps/x",
                    "/apps/operations", "/apps/management", "/API/delivery/events", "/Internal/x",
                    "/ACTUATOR/health", "/Apps/operations/remoteEntry.js", "/Apps/management/remoteEntry.js"]
        bad = []
        for target in reserved:
            for method in ("GET", "POST"):
                response = request(self.dash, method, f"{target}?{self.marker}=1", body=b"{}" if method == "POST" else None)
                problems = self.problem(response, 404, "not-found", "dashboard")
                if problems:
                    bad.append(f"{method} {target}: {'; '.join(problems)}")
        self.report.check("E5", f"{len(reserved)} reserved roots, any letter case, GET and POST: 404 Problem Details",
                          not bad, bad)
        # Every /api/ path goes to the BFF (M1-1), which knows its routes and answers the rest with its own 404 once
        # signed in, and with 401 before (M1-3). POST reaches it too, and its CSRF protection refuses it.
        unknown_api = ["/api/", "/api/x", "/api/delivery", "/api/delivery/events/", "/api/delivery/events/a/b",
                       "/api/management/endpoints", "/api/internal/config/endpoints", "/api/actuator/health"]
        browser = checks_login.ensure_signed_in(self.ctx)
        bad = []
        for target in unknown_api:
            response = browser.send("GET", f"{target}?{self.marker}=1", correlation_id=self.cid("E5"))
            problems = self.bff_problem(response, 404, "not-found")
            if target.encode() in response.body:
                problems.append("path in body")
            response = request(self.dash, "GET", f"{target}?{self.marker}=1", correlation_id=self.cid("E5"))
            problems += self.bff_problem(response, 401, "unauthenticated")
            response = request(self.dash, "POST", f"{target}?{self.marker}=1", body=b"{}", correlation_id=self.cid("E5"))
            problems += self.bff_problem(response, 403, "csrf-token-invalid")
            if problems:
                bad.append(f"{target}: {'; '.join(problems)}")
        self.report.check("E5", f"{len(unknown_api)} other /api/ paths: the BFF's 404 for GET with a session, 401 "
                                "without, 403 for POST without the CSRF token", not bad, bad)
        noncanonical = ["//", "/operations//events", "/./", "/operations/../operations/events",
                        "/apps/operations/%72emoteEntry.js", "/apps/operations/..%2f..%2fapi/delivery/events",
                        "/api/delivery/events/%2e%2e", "/api/delivery/events;x=1", "/a\\b"]
        bad = [f"{target}: {'; '.join(p)}" for target in noncanonical
               if (p := self.problem(request(self.dash, "GET", f"{target}?{self.marker}=1"), 404, "not-found", "dashboard"))]
        self.report.check("E5", f"{len(noncanonical)} non-canonical dashboard targets: 404", not bad, bad)

        self.report.check("E5", f"Host {PAGE_HOST}:{self.dash}: 200", self.page("/").status == 200)
        for host in (f"localhost:{self.dash}", f"127.0.0.1:{self.dash}", "localhost", "127.0.0.1"):
            response = request(self.dash, "GET", "/operations/events", host=host)
            location = response.first("location")
            self.report.check("E5", f"Host {host}: a page is sent to {PAGE_HOST} (302), the API still answers",
                              response.status == 302 and location == f"http://{PAGE_HOST}:{self.dash}/operations/events"
                              and request(self.dash, "GET", "/api/session", host=host).status == 401,
                              f"{response.status} {location}")
        bad = []
        for host in ("evil.example", f"localhost.evil.example:{self.dash}", f"LOCALHOST:{self.dash}",
                     f"[::1]:{self.dash}", f"127.0.0.2:{self.dash}", f"{self.marker}.example"):
            for target in ("/", "/api/delivery/events"):
                problems = self.problem(request(self.dash, "GET", target, host=host), 404, "not-found", "dashboard")
                if problems:
                    bad.append(f"{host} {target}: {'; '.join(problems)}")
        self.report.check("E5", "unknown Host values: 404 Problem Details (DNS rebinding)", not bad, bad)
        response = request(self.dash, "GET", f"/hooks/{self.token}?{self.marker}=1")
        self.expect_problem("E5", "the webhook route on the dashboard listener: 404", response, 404, "not-found",
                            "dashboard")

    def logs(self) -> None:
        stdout, stderr = self.ctx.stack.logs("edge")
        lines = [line for line in stdout.splitlines() if line.strip()]
        startup = [line for line in lines if ENTRYPOINT_LINE.match(line)]
        access = [line for line in lines if not ENTRYPOINT_LINE.match(line)]
        parsed, not_json = [], 0
        for line in access:
            try:
                parsed.append(json.loads(line))
            except ValueError:
                not_json += 1
        routes = {entry.get("route") for entry in parsed}
        self.report.check("E8", f"every access-log line is JSON with a fixed route label ({len(parsed)} lines; "
                                f"{len(startup)} lines of the image's entrypoint before Nginx started)",
                          parsed and not not_json and routes <= ROUTES, f"not JSON {not_json}, routes {sorted(map(str, routes))}")
        access_text, startup_text = "\n".join(access), "\n".join(startup)
        holds = [item for item in ("/hooks", "?", self.marker, self.token) if item in access_text]
        self.report.check("E8", "the entrypoint's lines hold no request data",
                          not any(item in startup_text for item in ("/hooks", self.marker, self.token)))
        self.report.check("E8", "no access-log line holds a path, a query, the token or a marker",
                          not holds, f"{len(holds)} kinds of value found")
        request_messages = [line for line in stderr.splitlines() if "client:" in line]
        self.report.check("E8", "the error log has no request-time message (kept at crit)", not request_messages,
                          f"{len(request_messages)} lines")
        webhook = [entry for entry in parsed if entry.get("route") == "webhook"]
        self.report.check("E8", "accepted webhooks are logged with route webhook and the service's correlation ID",
                          any(str(entry.get("correlation_id", "")).startswith(f"s14-{self.ctx.run_id}") for entry in webhook),
                          f"{len(webhook)} webhook lines")


    def rate_limit(self) -> None:
        """E9 (TD-54): a burst from one client past 50 requests a second (bursts of 100) is answered 429 by the edge."""
        target = "/hooks/" + "x" * 43  # a well-formed token nobody holds: Ingestion answers it without storing
        with ThreadPoolExecutor(max_workers=10) as pool:
            responses = list(pool.map(lambda _: request(self.hook, "POST", target, body=b"{}"), range(200)))
        limited = [response for response in responses if response.status == 429]
        problems = self.problem(limited[0], 429, "too-many-requests", "webhook") if limited else ["no 429"]
        self.report.check("E9", "a burst of 200 webhooks from one client: some are refused 429 by the edge",
                          not problems and limited[0].first("retry-after") == "1",
                          f"{len(limited)} of 200 refused; " + "; ".join(problems))
        after = wait_until("the edge to let the client through again",
                           lambda: request(self.hook, "POST", target, body=b"{}").status, 10,
                           until=lambda status: status != 429)
        self.report.check("E9", "within seconds the same client is answered by Ingestion again", after != 429, after)


def run_edge_checks(ctx: Context) -> None:
    checks = EdgeChecks(ctx)
    checks.webhook_listener()
    checks.bodies_and_framing()
    checks.forwarding()
    checks.rate_limit()
    checks.dashboard()
    checks.logs()
