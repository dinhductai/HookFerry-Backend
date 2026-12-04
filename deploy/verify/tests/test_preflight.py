import ipaddress
import socket
import unittest

from stackcheck.preflight import network_collisions, parse_routes, port_problem, route_collisions, version_problem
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
    def test_derives_six_ports_and_the_edge_address_outside_the_range(self):
        settings = Settings.parse(32100, "172.31.252.0/28")

        self.assertEqual(list(settings.ports.values()), [32100, 32101, 32102, 32103, 32104, 32105])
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
