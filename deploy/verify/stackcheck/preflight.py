"""Checks made before a run creates anything: a local Docker endpoint, Docker's and Compose's versions, free ports, a
free subnet and an unused namespace.

Preflight reads only. A refusal names the port, network or route in the way.
"""

import ipaddress
import os
import re
import shutil
import socket
import subprocess
import sys
from dataclasses import dataclass, field
from typing import Optional

from .docker import Docker, DockerError
from .report import Report
from .run import describe, held_locks, list_resources, lock_paths, owned_resources
from .settings import Settings

MINIMUM_ENGINE = (25, 0, 0)  # health checks use start_interval
MINIMUM_ENGINE_LINUX = (28, 0, 0)  # earlier engines let other hosts reach ports published on 127.0.0.1
MINIMUM_COMPOSE = (2, 23, 1)  # a config's inline content, RabbitMQ's definitions (TD-50); start_interval since 2.20.2
LOCAL_ENDPOINTS = ("unix://", "npipe://")  # this machine's daemon: a Unix socket or a Windows named pipe
ROUTE_TYPES = {"unicast", "local", "broadcast", "multicast", "throw", "unreachable", "prohibit", "blackhole", "nat",
               "anycast"}


@dataclass
class Outcome:
    environment_ok: bool = True  # False: exit 3, Docker is missing or too old
    refusals: list[str] = field(default_factory=list)  # non-empty: exit 2

    @property
    def ok(self) -> bool:
        return self.environment_ok and not self.refusals


def parse_version(text: str) -> tuple[int, int, int]:
    """(major, minor, patch) of '28.3.0', 'v2.38.1-desktop.1' or '2.20'; (0, 0, 0) when there is no version."""
    match = re.match(r"v?(\d+)\.(\d+)(?:\.(\d+))?", text.strip())
    if not match:
        return (0, 0, 0)
    return int(match.group(1)), int(match.group(2)), int(match.group(3) or 0)


def _dotted(version: tuple[int, ...]) -> str:
    return ".".join(str(part) for part in version)


def version_problem(engine: str, linux_host: bool) -> Optional[str]:
    minimum = MINIMUM_ENGINE_LINUX if linux_host else MINIMUM_ENGINE
    if parse_version(engine) < minimum:
        return f"Docker Engine {engine or '(unknown)'} is older than {_dotted(minimum)}" + (" (Linux)" if linux_host else "")
    return None


def compose_problem(compose: str) -> Optional[str]:
    if parse_version(compose) < MINIMUM_COMPOSE:
        return f"Docker Compose {compose or '(unknown)'} is older than {_dotted(MINIMUM_COMPOSE)}"
    return None


def endpoint_problem(host: str) -> Optional[str]:
    """Why a Docker endpoint is not this machine's daemon, or None. Only the scheme is named: a remote URL may hold a
    user name."""
    if host.startswith(LOCAL_ENDPOINTS):
        return None
    kind = f"a {host.split('://', 1)[0]}:// endpoint" if "://" in host else "empty or unknown"
    return (f"the Docker endpoint ({kind}) is not this machine's socket or named pipe: the run publishes its ports on "
            "127.0.0.1 and checks them here, and it must never remove resources on another daemon")


@dataclass(frozen=True)
class Endpoint:
    source: str  # "DOCKER_HOST" or "context <name>"
    host: str
    variables: dict  # what pins it for every later command

    @property
    def problem(self) -> Optional[str]:
        return endpoint_problem(self.host)


def resolve_endpoint(docker: Docker, environment: Optional[dict] = None) -> Endpoint:
    """The daemon the docker CLI would use, as it decides: DOCKER_HOST first, then the current context (DOCKER_CONTEXT
    or the configured one)."""
    environment = os.environ if environment is None else environment
    host = environment.get("DOCKER_HOST", "")
    if host:
        return Endpoint("DOCKER_HOST", host, {"DOCKER_HOST": host})
    name, _, context_host = docker.text("context", "inspect", "--format",
                                       "{{.Name}} {{.Endpoints.docker.Host}}").partition(" ")
    return Endpoint(f"context {name}", context_host.strip(), {"DOCKER_CONTEXT": name})


def require_local_endpoint(report: Report, docker: Docker) -> bool:
    """P0: checks that Docker is this machine's daemon and pins it for the rest of the run."""
    try:
        endpoint = resolve_endpoint(docker)
    except (DockerError, FileNotFoundError) as error:
        report.fail("P0", "the Docker endpoint can be read", str(error))
        return False
    problem = endpoint.problem
    shown = endpoint.host if problem is None else "not shown"
    report.check("P0", f"Docker is this machine's daemon ({endpoint.source}, {shown})", problem is None, problem)
    if problem is None:
        docker.pin_endpoint(endpoint.variables)
    return problem is None


def port_problem(port: int) -> Optional[str]:
    """Why the port cannot be used on 127.0.0.1, or None when it is free."""
    try:
        with socket.create_connection(("127.0.0.1", port), timeout=0.5):
            return f"127.0.0.1:{port} accepts connections: something listens on it"
    except OSError:
        pass
    probe = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    try:
        if hasattr(socket, "SO_EXCLUSIVEADDRUSE"):  # Windows: refuse to share a port another socket bound
            probe.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
        probe.bind(("127.0.0.1", port))
    except OSError as error:
        return f"127.0.0.1:{port} cannot be bound: {error.strerror or error}"
    finally:
        probe.close()
    return None


def parse_routes(text: str) -> list[tuple[ipaddress.IPv4Network, str]]:
    """The IPv4 destinations of 'ip -4 route show table all', with their lines; default routes are left out."""
    routes = []
    for line in text.splitlines():
        tokens = line.split()
        if not tokens:
            continue
        destination = tokens[1] if tokens[0] in ROUTE_TYPES and len(tokens) > 1 else tokens[0]
        if destination == "default":
            continue
        try:
            routes.append((ipaddress.IPv4Network(destination, strict=False), line.strip()))
        except ValueError:
            continue
    return routes


def network_collisions(subnet: ipaddress.IPv4Network, networks: list[dict]) -> list[str]:
    collisions = []
    for network in networks:
        for text in network["subnets"]:
            try:
                other = ipaddress.ip_network(text, strict=False)
            except ValueError:
                continue
            if other.version == 4 and other.overlaps(subnet):
                collisions.append(f"Docker network {network['name']} ({other})")
    return collisions


def route_collisions(subnet: ipaddress.IPv4Network, routes: list[tuple[ipaddress.IPv4Network, str]]) -> list[str]:
    return [f"host route '{line}'" for destination, line in routes if destination.overlaps(subnet)]


def host_routes() -> Optional[str]:
    """The host's IPv4 routes on Linux, or None where they cannot be read here."""
    if not sys.platform.startswith("linux") or shutil.which("ip") is None:
        return None
    return subprocess.run(["ip", "-4", "route", "show", "table", "all"], capture_output=True, text=True,
                          check=True).stdout


def run_preflight(report: Report, docker: Docker, settings: Settings, run_id: str) -> Outcome:
    outcome = Outcome()
    linux_host = sys.platform.startswith("linux")

    if not require_local_endpoint(report, docker):
        outcome.environment_ok = False
        return outcome
    try:
        versions = docker.json("version", "--format", "{{json .}}")
        compose = docker.text("compose", "version", "--short")
    except (DockerError, FileNotFoundError, ValueError) as error:
        report.fail("P1", "Docker and Compose answer", str(error))
        outcome.environment_ok = False
        return outcome
    engine = (versions.get("Server") or {}).get("Version", "")
    problems = [p for p in (version_problem(engine, linux_host), compose_problem(compose)) if p]
    report.check("P1", f"Docker Engine {engine}, client {(versions.get('Client') or {}).get('Version')}, Compose "
                 f"{compose}" + (" on Linux" if linux_host else ""), not problems, problems)
    if problems:
        outcome.environment_ok = False
        return outcome

    for lock, holder in held_locks(lock_paths(settings)):
        if holder != run_id:
            outcome.refusals.append(f"{lock.name} is held by run {holder}")
    report.check("P5", "no other run holds these ports or this subnet", not outcome.refusals, outcome.refusals)

    busy = [problem for port in settings.ports.values() if (problem := port_problem(port))]
    outcome.refusals += busy
    report.check("P2", f"ports {settings.port_base}-{settings.port_base + len(settings.ports) - 1} are free on 127.0.0.1", not busy, busy)

    resources = list_resources(docker)
    collisions = network_collisions(settings.edge_subnet, resources["networks"])
    routes = host_routes()
    if routes is not None:
        collisions += route_collisions(settings.edge_subnet, parse_routes(routes))
    outcome.refusals += collisions
    inside = settings.edge_address in settings.edge_subnet and settings.edge_address not in settings.edge_ip_range
    if not inside:
        outcome.refusals.append("the edge address is not in the subnet, or is inside the containers' range")
    report.check("P3", f"edge subnet {settings.edge_subnet} overlaps no Docker network"
                 + (" and no host route" if routes is not None else ""), not collisions and inside,
                 collisions or ("" if inside else "the edge address is not usable"))
    if routes is None:
        report.skip("P3", "host routes", "not readable on this platform; only Docker networks were compared")

    taken = [describe(kind, r) for kind, items in owned_resources(resources, run_id).items() for r in items]
    outcome.refusals += taken
    report.check("P5", f"nothing carries run {run_id}'s label, project name or image tag", not taken, taken)
    return outcome
