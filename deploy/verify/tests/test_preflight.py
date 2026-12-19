import ipaddress
import socket
import unittest
from unittest import mock

from stackcheck.docker import Completed, Docker
from stackcheck.preflight import (
    compose_problem, endpoint_problem, network_collisions, parse_routes, port_problem, require_local_endpoint,
    resolve_endpoint, route_collisions, run_preflight, version_problem,
)
from stackcheck.report import Report
from stackcheck.settings import Settings, SettingsError

SUBNET = ipaddress.IPv4Network("172.31.252.0/28")
ROUTES = """\
default via 10.1.0.1 dev eth0 proto dhcp src 10.1.0.4 metric 100
10.1.0.0/16 dev eth0 proto kernel scope link src 10.1.0.4 metric 100
172.17.0.0/16 dev docker0 proto kernel scope link src 172.17.0.1 linkdown
172.31.0.0/16 via 10.8.0.1 dev tun0
local 10.1.0.4 dev eth0 table local proto kernel scope host src 10.1.0.4
broadcast 10.1.255.255 dev eth0 table local proto kernel scope link src 10.1.0.4
"""


class SettingsTest(unittest.TestCase):
    def test_derives_nine_ports_and_the_edge_address_outside_the_range(self):
        settings = Settings.parse(32100, "172.31.252.0/28")

        self.assertEqual(list(settings.ports.values()), [32100, 32101, 32102, 32103, 32104, 32105, 32106, 32107, 32108])
        self.assertEqual(str(settings.edge_address), "172.31.252.2")
        self.assertEqual(str(settings.edge_ip_range), "172.31.252.8/29")
        self.assertNotIn(settings.edge_address, settings.edge_ip_range)

    def test_refuses_a_subnet_that_is_not_a_28_and_ports_out_of_range(self):
        for port_base, subnet in ((32100, "172.31.252.0/24"), (32100, "172.31.252.1/28"), (80, "172.31.252.0/28"),
                                  (65531, "172.31.252.0/28"), (32100, "not-a-network")):
            with self.subTest(port_base=port_base, subnet=subnet), self.assertRaises(SettingsError):
                Settings.parse(port_base, subnet)


class CollisionTest(unittest.TestCase):
    def test_finds_a_docker_network_that_overlaps_and_ignores_ipv6(self):
        networks = [{"name": "bridge", "subnets": ["172.17.0.0/16"]},
                    {"name": "sentinel", "subnets": ["172.31.252.0/28", "fd00::/64"]},
                    {"name": "wide", "subnets": ["172.31.0.0/16"]}]

        self.assertEqual(network_collisions(SUBNET, networks),
                         ["Docker network sentinel (172.31.252.0/28)", "Docker network wide (172.31.0.0/16)"])

    def test_parses_routes_of_every_table_without_the_default_route(self):
        destinations = [str(destination) for destination, _ in parse_routes(ROUTES)]

        self.assertEqual(destinations, ["10.1.0.0/16", "172.17.0.0/16", "172.31.0.0/16", "10.1.0.4/32", "10.1.255.255/32"])

    def test_finds_a_host_route_that_overlaps_such_as_a_vpn(self):
        self.assertEqual(route_collisions(SUBNET, parse_routes(ROUTES)), ["host route '172.31.0.0/16 via 10.8.0.1 dev tun0'"])


class VersionTest(unittest.TestCase):
    def test_requires_engine_25_and_28_on_linux(self):
        self.assertIsNone(version_problem("28.3.0", linux_host=True))
        self.assertIsNone(version_problem("25.0.1", linux_host=False))
        self.assertIsNotNone(version_problem("27.5.1", linux_host=True))
        self.assertIsNotNone(version_problem("24.0.9", linux_host=False))
        self.assertIsNotNone(version_problem("", linux_host=False))

    def test_requires_compose_2_23_1_for_inline_config_content(self):
        for accepted in ("2.23.1", "v2.29.7", "2.38.1-desktop.1", "5.0.0"):
            with self.subTest(accepted=accepted):
                self.assertIsNone(compose_problem(accepted))
        for refused in ("2.23.0", "2.20.2", "2.20", "v2.0.0", "1.29.2", "", "unknown"):
            with self.subTest(refused=refused):
                self.assertIsNotNone(compose_problem(refused))


class FakeDocker:
    """Answers preflight's questions from fixed values; records every command."""

    def __init__(self, context="desktop-linux npipe:////./pipe/dockerDesktopLinuxEngine", compose="2.38.1"):
        self.context, self.compose, self.commands, self.pinned = context, compose, [], None

    def text(self, *args, **_):
        self.commands.append(list(args))
        if args[:2] == ("context", "inspect"):
            return self.context
        if args[:2] == ("compose", "version"):
            return self.compose
        raise AssertionError(f"unexpected command {args}")

    def json(self, *args, **_):
        self.commands.append(list(args))
        return {"Server": {"Version": "28.3.0"}, "Client": {"Version": "28.3.0"}}

    def pin_endpoint(self, variables):
        self.pinned = variables


class EndpointTest(unittest.TestCase):
    def test_accepts_only_a_local_socket_or_named_pipe(self):
        for local in ("unix:///var/run/docker.sock", "npipe:////./pipe/dockerDesktopLinuxEngine"):
            with self.subTest(local=local):
                self.assertIsNone(endpoint_problem(local))
        for remote in ("tcp://10.0.0.5:2376", "ssh://deploy@vps.example", "tcp://user:pass@host:2375", ""):
            with self.subTest(remote=remote):
                problem = endpoint_problem(remote)
                self.assertIsNotNone(problem)
                self.assertNotIn("user", problem)
                self.assertNotIn("vps.example", problem)

    def test_docker_host_wins_over_the_context_as_in_the_cli(self):
        docker = FakeDocker()

        endpoint = resolve_endpoint(docker, {"DOCKER_HOST": "ssh://deploy@vps.example"})

        self.assertEqual((endpoint.source, endpoint.variables), ("DOCKER_HOST", {"DOCKER_HOST": "ssh://deploy@vps.example"}))
        self.assertIsNotNone(endpoint.problem)
        self.assertEqual(docker.commands, [])

    def test_a_local_context_is_pinned_by_name(self):
        docker = FakeDocker()

        with mock.patch.dict("os.environ", {}, clear=True):
            self.assertTrue(require_local_endpoint(Report(), docker))

        self.assertEqual(docker.pinned, {"DOCKER_CONTEXT": "desktop-linux"})

    def test_a_remote_context_is_refused_before_any_other_command_and_not_pinned(self):
        docker = FakeDocker(context="build-box ssh://deploy@vps.example")

        with mock.patch.dict("os.environ", {}, clear=True):
            outcome = run_preflight(Report(), docker, Settings.parse(), "20261205t101500-3fa9c2")

        self.assertFalse(outcome.environment_ok)
        self.assertIsNone(docker.pinned)
        self.assertEqual(docker.commands, [["context", "inspect", "--format", "{{.Name}} {{.Endpoints.docker.Host}}"]])

    def test_an_old_compose_stops_preflight_as_an_environment_problem(self):
        docker = FakeDocker(compose="2.17.3")

        with mock.patch.dict("os.environ", {}, clear=True):
            outcome = run_preflight(Report(), docker, Settings.parse(), "20261205t101500-3fa9c2")

        self.assertFalse(outcome.environment_ok)
        self.assertFalse(outcome.ok)

    def test_a_pinned_endpoint_replaces_the_inherited_one_for_every_command(self):
        docker = Docker(lambda _: False, lambda text: text)
        docker.pin_endpoint({"DOCKER_CONTEXT": "desktop-linux"})
        inherited = {"PATH": "/usr/bin", "DOCKER_HOST": "tcp://elsewhere:2375", "DOCKER_CONTEXT": "other"}

        with mock.patch.dict("os.environ", inherited, clear=True):
            with mock.patch("stackcheck.docker.subprocess.run", return_value=Completed(0, b"", b"")) as run:
                docker.run(["ps"])

        environment = run.call_args.kwargs["env"]
        self.assertEqual(environment.get("DOCKER_CONTEXT"), "desktop-linux")
        self.assertNotIn("DOCKER_HOST", environment)


class PortTest(unittest.TestCase):
    def test_reports_a_port_something_listens_on(self):
        with socket.socket() as listener:
            listener.bind(("127.0.0.1", 0))
            listener.listen()
            port = listener.getsockname()[1]

            self.assertIsNotNone(port_problem(port))

    def test_accepts_a_free_port(self):
        with socket.socket() as probe:
            probe.bind(("127.0.0.1", 0))
            port = probe.getsockname()[1]

        self.assertIsNone(port_problem(port))


if __name__ == "__main__":
    unittest.main()
