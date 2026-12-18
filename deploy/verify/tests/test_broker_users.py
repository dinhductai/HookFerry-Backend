import json
import re
import unittest
from pathlib import Path

from stackcheck.checks_infra import BROKER_PERMISSIONS, broker_permission_problems

COMPOSE_FILE = Path(__file__).resolve().parents[2] / "docker-compose.yml"


def compose_definitions() -> dict:
    """The broker definitions in docker-compose.yml, as RabbitMQ reads them: every variable replaced by its name."""
    lines = COMPOSE_FILE.read_text(encoding="utf-8").splitlines()
    start = lines.index("  rabbitmq-definitions:") + 2  # past "content: |"
    block = []
    for line in lines[start:]:
        if line and not line.startswith("      "):
            break
        block.append(line)
    text = re.sub(r"\$\{([A-Z_]+)[^}]*\}", r"\1", "\n".join(block)).replace("$$", "$")
    return json.loads(text)


class BrokerUsersTest(unittest.TestCase):
    def test_the_compose_definitions_grant_what_the_check_expects(self):
        definitions = compose_definitions()
        permissions = {row["user"]: (row["configure"], row["write"], row["read"])
                       for row in definitions["permissions"]}
        self.assertEqual(permissions, {**BROKER_PERMISSIONS, "RABBITMQ_DEFAULT_USER": (".*", ".*", ".*")})
        self.assertEqual({user["name"]: user["tags"] for user in definitions["users"]},
                         {"RABBITMQ_DEFAULT_USER": ["administrator"], "management_svc": [], "ingestion_svc": [],
                          "delivery_svc": []})
        self.assertEqual(definitions["vhosts"], [{"name": "RABBITMQ_DEFAULT_VHOST"}])

    def test_each_pattern_allows_only_its_services_names(self):
        def allowed(user, kind):
            pattern = BROKER_PERMISSIONS[user][("configure", "write", "read").index(kind)]
            return {name for name in NAMES if re.fullmatch(pattern, name)}

        self.assertEqual(allowed("management_svc", "write"), {"hookferry.config"})
        self.assertEqual(allowed("management_svc", "read"), set())
        self.assertEqual(allowed("ingestion_svc", "write"), {"hookferry.events", "ingestion.config"})
        self.assertEqual(allowed("ingestion_svc", "read"), {"hookferry.config", "ingestion.config"})
        self.assertEqual(allowed("delivery_svc", "read"),
                         {"hookferry.events", "hookferry.dlx", "hookferry.config", "delivery.events", "delivery.config"})
        self.assertNotIn("delivery.events", allowed("ingestion_svc", "read") | allowed("management_svc", "read"))
        self.assertNotIn("hookferry.events", allowed("delivery_svc", "write"), "only Ingestion publishes events")

    def test_reports_a_changed_or_unexpected_permission(self):
        rows = [{"user": user, "configure": c, "write": w, "read": r}
                for user, (c, w, r) in BROKER_PERMISSIONS.items()]
        rows.append({"user": "admin", "configure": ".*", "write": ".*", "read": ".*"})
        self.assertEqual(broker_permission_problems(rows, "admin"), [])
        rows[0] = {**rows[0], "read": ".*"}
        rows.append({"user": "guest", "configure": ".*", "write": ".*", "read": ".*"})
        problems = broker_permission_problems(rows, "admin")
        self.assertEqual(len(problems), 2)
        self.assertIn("unexpected user guest", problems)


NAMES = ("hookferry.events", "hookferry.dlx", "hookferry.config", "delivery.events", "delivery.events.dlq",
         "delivery.config", "ingestion.config", "amq.default", "hookferry.configx")

if __name__ == "__main__":
    unittest.main()
