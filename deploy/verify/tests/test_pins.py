import shutil
import tempfile
import unittest
from pathlib import Path

from stackcheck.pins import check_pins, compose_references, dockerfile_references, frontend_revision_problem

REPO = Path(__file__).resolve().parents[3]
DIGEST_A = "sha256:" + "a" * 64
DIGEST_B = "sha256:" + "b" * 64


class ParsingTest(unittest.TestCase):
    def test_compose_references_leave_out_the_services_own_images(self):
        text = f"""
services:
  postgres:
    image: postgres:18.7-alpine@{DIGEST_A}
  delivery-service:
    image: ${{HOOKFERRY_DELIVERY_IMAGE:-hookferry-delivery:local}}
"""
        self.assertEqual(compose_references(text), [f"postgres:18.7-alpine@{DIGEST_A}"])

    def test_dockerfile_references_leave_out_build_stages(self):
        text = f"FROM eclipse-temurin:21-jdk-alpine@{DIGEST_A} AS build\nFROM build\nFROM nginx:1.30@{DIGEST_B}\n"

        self.assertEqual(dockerfile_references(text), [f"eclipse-temurin:21-jdk-alpine@{DIGEST_A}", f"nginx:1.30@{DIGEST_B}"])


class RepositoryTest(unittest.TestCase):
    def test_this_checkouts_pins_are_consistent(self):
        pins, problems = check_pins(REPO)

        self.assertEqual(problems, [])
        self.assertGreaterEqual(len(pins), 15)
        self.assertIsNone(frontend_revision_problem(REPO))


class ConsistencyTest(unittest.TestCase):
    """On a copy of the checkout: a Dependabot-style update of one file must fail until the others follow."""

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.copy = Path(self.directory.name)
        for pattern in ("deploy/docker-compose*.yml", "*-service/Dockerfile", "deploy/keycloak/Dockerfile",
                        "*/src/test/java/**/Test*.java", "deploy/verify/frontend-revision"):
            for source in REPO.glob(pattern):
                target = self.copy / source.relative_to(REPO)
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(source, target)

    def tearDown(self):
        self.directory.cleanup()

    def replace(self, relative: str, old: str, new: str) -> None:
        path = self.copy / relative
        text = path.read_text(encoding="utf-8")
        self.assertIn(old, text)
        path.write_text(text.replace(old, new), encoding="utf-8")

    def test_a_compose_digest_update_fails_until_testcontainers_follows(self):
        compose = (self.copy / "deploy/docker-compose.yml").read_text(encoding="utf-8")
        old = compose.split("image: rabbitmq:", 1)[1].split("@", 1)[1].split()[0]
        self.replace("deploy/docker-compose.yml", old, DIGEST_B)

        _, problems = check_pins(self.copy)

        self.assertEqual(sorted(p.file for p in problems), [
            "delivery-service/src/test/java/io/github/dinhductai/hookferry/delivery/TestBroker.java",
            "ingestion-service/src/test/java/io/github/dinhductai/hookferry/ingestion/TestBroker.java",
            "management-service/src/test/java/io/github/dinhductai/hookferry/management/TestBroker.java",
        ])

    def test_an_unpinned_image_and_diverging_service_dockerfiles_are_problems(self):
        self.replace("deploy/docker-compose.dev.yml", "image: wiremock/wiremock:3.13.3-1@", "image: wiremock/wiremock:latest #")
        dockerfile = (self.copy / "delivery-service/Dockerfile").read_text(encoding="utf-8")
        jre = dockerfile.split("-jre-alpine@", 1)[1].split()[0]
        self.replace("delivery-service/Dockerfile", jre, DIGEST_A)

        _, problems = check_pins(self.copy)
        messages = " ".join(p.message for p in problems)

        self.assertIn("wiremock/wiremock:latest is not pinned", messages)
        self.assertIn("eclipse-temurin (jre-alpine) differs between the services", messages)

    def test_keycloaks_two_stages_must_use_the_same_pinned_image(self):
        dockerfile = (self.copy / "deploy/keycloak/Dockerfile").read_text(encoding="utf-8")
        first = dockerfile.split("FROM ", 1)[1].split(" AS ", 1)[0]
        self.replace("deploy/keycloak/Dockerfile", first + " AS", first.split("@")[0] + f"@{DIGEST_A} AS")

        _, problems = check_pins(self.copy)

        self.assertEqual([(p.file, p.message) for p in problems], [
            ("deploy/keycloak/Dockerfile", "the build and run stages use different Keycloak images")])

    def test_a_testcontainers_image_without_a_digest_is_a_problem(self):
        broker = "delivery-service/src/test/java/io/github/dinhductai/hookferry/delivery/TestBroker.java"
        text = (self.copy / broker).read_text(encoding="utf-8")
        pinned = text.split('DockerImageName.parse("', 1)[1].split('"', 1)[0]
        self.replace(broker, pinned, "rabbitmq:4.4.1-management-alpine")

        _, problems = check_pins(self.copy)

        self.assertEqual([(p.file, p.message) for p in problems], [
            (broker, 'DockerImageName.parse("rabbitmq:4.4.1-management-alpine") has no name@sha256:<digest>')])

    def test_an_image_named_by_a_string_is_a_problem_in_any_test_source(self):
        source = self.copy / "management-service/src/test/java/io/github/dinhductai/hookferry/management/HookIT.java"
        source.write_text('class HookIT {\n  GenericContainer<?> hook = new GenericContainer<>("wiremock/wiremock:3.13.2");\n'
                          '  PostgreSQLContainer db = new PostgreSQLContainer(\n      "postgres:18");\n}\n', encoding="utf-8")

        _, problems = check_pins(self.copy)

        self.assertEqual(sorted(p.message for p in problems), [
            'the image "postgres:18" is named by a string; use a DockerImageName.parse constant pinned by digest',
            'the image "wiremock/wiremock:3.13.2" is named by a string; use a DockerImageName.parse constant pinned '
            "by digest"])

    def test_no_testcontainers_pin_at_all_is_a_problem(self):
        for path in self.copy.glob("*/src/test/java/**/Test*.java"):
            path.unlink()

        _, problems = check_pins(self.copy)

        self.assertIn("no Testcontainers image pin found", [p.message for p in problems])

    def test_the_frontend_revision_must_be_a_full_sha(self):
        (self.copy / "deploy/verify/frontend-revision").write_text("main\n", encoding="utf-8")

        self.assertIsNotNone(frontend_revision_problem(self.copy))


if __name__ == "__main__":
    unittest.main()
