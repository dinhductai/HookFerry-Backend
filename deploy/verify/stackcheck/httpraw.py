"""A raw-socket HTTP/1.1 client (from S13's acceptance checks): every request target, header and framing reaches the
edge exactly as written, malformed ones included."""

import json
import socket
import urllib.request
from base64 import b64encode
from dataclasses import dataclass
from typing import Iterable, Optional

DEFAULT_TIMEOUT_SECONDS = 75  # longer than the edge's 60 s upstream read timeout


@dataclass
class Response:
    status: Optional[int]  # None: no response at all; -1: not HTTP
    headers: list[tuple[str, str]]
    body: bytes

    def all(self, name: str) -> list[str]:
        return [value for header, value in self.headers if header == name.lower()]

    def first(self, name: str) -> Optional[str]:
        values = self.all(name)
        return values[0] if values else None

    def json(self) -> dict:
        try:
            value = json.loads(self.body)
        except ValueError:
            return {}
        return value if isinstance(value, dict) else {}


def dechunk(body: bytes) -> bytes:
    out, index = b"", 0
    while True:
        end = body.find(b"\r\n", index)
        if end < 0:
            return out
        size = int(body[index:end].split(b";")[0], 16)
        if size == 0:
            return out
        out += body[end + 2:end + 2 + size]
        index = end + 2 + size + 2


def parse(raw: bytes) -> Response:
    if not raw:
        return Response(None, [], b"")
    head, _, body = raw.partition(b"\r\n\r\n")
    lines = head.decode("latin-1").split("\r\n")
    parts = lines[0].split(" ", 2)
    try:
        status = int(parts[1])
    except (IndexError, ValueError):
        return Response(-1, [], raw)
    headers = []
    for line in lines[1:]:
        name, _, value = line.partition(":")
        headers.append((name.strip().lower(), value.strip()))
    response = Response(status, headers, body)
    encoding = response.first("transfer-encoding")
    if encoding and "chunked" in encoding.lower():
        response.body = dechunk(body)
    return response


def exchange(port: int, head: bytes, body: bytes = b"", timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS) -> Response:
    """Sends the bytes to 127.0.0.1:port and reads until the server closes the connection."""
    received = b""
    with socket.create_connection(("127.0.0.1", port), timeout=timeout_seconds) as connection:
        connection.sendall(head)
        if body:
            try:
                connection.sendall(body)
            except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
                pass  # the server may answer and close before reading a body it refuses
        while True:
            try:
                chunk = connection.recv(65536)
            except (ConnectionResetError, ConnectionAbortedError):
                break
            if not chunk:
                break
            received += chunk
    return parse(received)


def request(
    port: int,
    method: Optional[str],
    target: Optional[str],
    host: Optional[str] = None,
    headers: Iterable[str] = (),
    body: Optional[bytes] = None,
    chunks: Optional[list[bytes]] = None,
    version: str = "HTTP/1.1",
    no_host: bool = False,
    correlation_id: Optional[str] = None,
    request_line: Optional[str] = None,
    timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS,
) -> Response:
    lines = [request_line if request_line is not None else f"{method} {target} {version}"]
    if not no_host:
        lines.append(f"Host: {host if host is not None else f'localhost:{port}'}")
    if correlation_id:
        lines.append(f"X-Correlation-ID: {correlation_id}")
    lines += list(headers)
    payload = b""
    if chunks is not None:
        lines.append("Transfer-Encoding: chunked")
        payload = b"".join(b"%x\r\n" % len(chunk) + chunk + b"\r\n" for chunk in chunks) + b"0\r\n\r\n"
    elif body is not None:
        lines.append(f"Content-Length: {len(body)}")
        payload = body
    lines.append("Connection: close")
    head = ("\r\n".join(lines) + "\r\n\r\n").encode("utf-8")
    return exchange(port, head, payload, timeout_seconds)


def get_json(url: str, credentials: Optional[tuple[str, str]] = None, method: str = "GET",
             payload: Optional[dict] = None, timeout_seconds: float = 10):
    """A JSON request to a loopback admin API (RabbitMQ management, WireMock), never through a proxy.

    Credentials go in the Authorization header of this process's request only.
    """
    data = json.dumps(payload).encode() if payload is not None else None
    req = urllib.request.Request(url, data=data, method=method, headers={"Content-Type": "application/json"})
    if credentials:
        req.add_header("Authorization", "Basic " + b64encode(f"{credentials[0]}:{credentials[1]}".encode()).decode())
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    with opener.open(req, timeout=timeout_seconds) as response:
        return json.loads(response.read() or b"null")
