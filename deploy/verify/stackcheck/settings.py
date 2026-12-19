"""Where one run listens: nine loopback ports from a base, and the edge network's /28."""

import ipaddress
from dataclasses import dataclass

DEFAULT_PORT_BASE = 32100  # below Linux's ephemeral range (32768-60999)
DEFAULT_EDGE_SUBNET = "172.31.252.0/28"
PORT_NAMES = ("dashboard", "webhook", "postgres", "amqp", "rabbitmq_ui", "destination", "keycloak_admin", "redis",
              "grafana")


class SettingsError(ValueError):
    pass


@dataclass(frozen=True)
class Settings:
    port_base: int
    edge_subnet: ipaddress.IPv4Network

    @staticmethod
    def parse(port_base: int = DEFAULT_PORT_BASE, edge_subnet: str = DEFAULT_EDGE_SUBNET) -> "Settings":
        if not 1024 < port_base <= 65535 - len(PORT_NAMES):
            raise SettingsError(f"--port-base must leave {len(PORT_NAMES)} ports between 1025 and 65535, not {port_base}")
        try:
            subnet = ipaddress.IPv4Network(edge_subnet, strict=True)
        except ValueError as error:
            raise SettingsError(f"--edge-subnet is not an IPv4 network: {error}") from error
        if subnet.prefixlen != 28:
            raise SettingsError(f"--edge-subnet must be a /28, as the Compose file's default is, not /{subnet.prefixlen}")
        return Settings(port_base, subnet)

    def port(self, name: str) -> int:
        return self.port_base + PORT_NAMES.index(name)

    @property
    def ports(self) -> dict[str, int]:
        return {name: self.port(name) for name in PORT_NAMES}

    @property
    def edge_address(self) -> ipaddress.IPv4Address:
        """The edge's fixed address, .2: inside the subnet, outside the range Docker assigns from."""
        return self.edge_subnet.network_address + 2

    @property
    def edge_ip_range(self) -> ipaddress.IPv4Network:
        """The upper half of the /28, as in the Compose file's default (.8/29)."""
        return list(self.edge_subnet.subnets(new_prefix=29))[1]

    def compose_variables(self) -> dict[str, str]:
        return {
            "HOOKFERRY_DASHBOARD_PORT": str(self.port("dashboard")),
            "HOOKFERRY_WEBHOOK_PORT": str(self.port("webhook")),
            "HOOKFERRY_POSTGRES_PORT": str(self.port("postgres")),
            "HOOKFERRY_RABBITMQ_PORT": str(self.port("amqp")),
            "HOOKFERRY_RABBITMQ_UI_PORT": str(self.port("rabbitmq_ui")),
            "HOOKFERRY_TEST_DESTINATION_PORT": str(self.port("destination")),
            "HOOKFERRY_KEYCLOAK_ADMIN_PORT": str(self.port("keycloak_admin")),
            "HOOKFERRY_REDIS_PORT": str(self.port("redis")),
            "HOOKFERRY_GRAFANA_PORT": str(self.port("grafana")),
            "HOOKFERRY_EDGE_SUBNET": str(self.edge_subnet),
            "HOOKFERRY_EDGE_IP_RANGE": str(self.edge_ip_range),
            "HOOKFERRY_EDGE_ADDRESS": str(self.edge_address),
        }
