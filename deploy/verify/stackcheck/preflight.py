"""Checks made before a run creates anything: Docker's version, free ports, a free subnet and an unused namespace.

Preflight reads only. A refusal names the port, network or route in the way.
"""

import ipaddress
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

MINIMUM_ENGINE = (25, 0)
MINIMUM_ENGINE_LINUX = (28, 0)  # earlier engines let other hosts reach ports published on 127.0.0.1
ROUTE_TYPES = {"unicast", "local", "broadcast", "multicast", "throw", "unreachable", "prohibit", "blackhole", "nat",
               "anycast"}


@dataclass
class Outcome:
    environment_ok: bool = True  # False: exit 3, Docker is missing or too old
    refusals: list[str] = field(default_factory=list)  # non-empty: exit 2

    @property
    def ok(self) -> bool:
        return self.environment_ok and not self.refusals


def parse_version(text: str) -> tuple[int, ...]:
    match = re.match(r"v?(\d+)\.(\d+)", text.strip())
    return (int(match.group(1)), int(match.group(2))) if match else (0, 0)


def version_problem(engine: str, linux_host: bool) -> Optional[str]:
    minimum = MINIMUM_ENGINE_LINUX if linux_host else MINIMUM_ENGINE
    if parse_version(engine) < minimum:
        return f"Docker Engine {engine} is older than {minimum[0]}.{minimum[1]}" + (" (Linux)" if linux_host else "")
    return None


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

    try:
        versions = docker.json("version", "--format", "{{json .}}")
        compose = docker.text("compose", "version", "--short")
    except (DockerError, FileNotFoundError, ValueError) as error:
        report.fail("P1", "Docker and Compose answer", str(error))
        outcome.environment_ok = False
        return outcome
    engine = versions.get("Server", {}).get("Version", "")
    problem = version_problem(engine, linux_host)
    report.check("P1", f"Docker Engine {engine}, client {versions.get('Client', {}).get('Version')}, Compose {compose}"
                 + (" on Linux" if linux_host else ""), problem is None and parse_version(compose) >= (2, 0), problem)
    if problem:
        outcome.environment_ok = False
        return outcome

    for lock, holder in held_locks(lock_paths(settings)):
        if holder != run_id:
            outcome.refusals.append(f"{lock.name} is held by run {holder}")
    report.check("P5", "no other run holds these ports or this subnet", not outcome.refusals, outcome.refusals)

    busy = [problem for port in settings.ports.values() if (problem := port_problem(port))]
    outcome.refusals += busy
    report.check("P2", f"ports {settings.port_base}-{settings.port_base + 5} are free on 127.0.0.1", not busy, busy)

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
