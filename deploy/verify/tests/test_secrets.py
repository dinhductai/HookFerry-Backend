import os
import re
import tempfile
import unittest
from pathlib import Path

from stackcheck.docker import Docker, SecretInArgument, clean_environment
from stackcheck.secret_values import (
    FORBIDDEN_IN_VALUES, PASSWORD_LENGTH, PASSWORD_SPECIALS, SECRET_NAMES, TOKEN_LENGTH, Redactor, env_file_text,
    generate_password, generate_secrets, generate_token, write_env_file,
)


def parse_env_file(text: str) -> dict[str, str]:
    """How Compose reads a single-quoted value: literally, up to the closing quote."""
    values = {}
    for line in text.splitlines():
        match = re.fullmatch(r"([A-Z_]+)='([^']*)'", line)
        assert match, line
        values[match.group(1)] = match.group(2)
    return values


class GenerationTest(unittest.TestCase):
    def test_passwords_hold_every_special_character_and_nothing_that_breaks_quoting(self):
        for _ in range(200):
            password = generate_password()

            self.assertEqual(len(password), PASSWORD_LENGTH)
            self.assertTrue(set(PASSWORD_SPECIALS) <= set(password))
            self.assertFalse(any(forbidden in password for forbidden in FORBIDDEN_IN_VALUES))
            self.assertTrue(password[0].isalnum() and password[-1].isalnum())

    def test_tokens_are_url_safe_and_within_the_seed_tokens_limits(self):
        token = generate_token()

        self.assertEqual(len(token), TOKEN_LENGTH)
        self.assertRegex(token, r"^[A-Za-z0-9_-]{43,64}$")

    def test_every_secret_is_generated_and_distinct(self):
        values = generate_secrets()

        self.assertEqual(sorted(values), sorted(SECRET_NAMES))
        self.assertEqual(len(set(values.values())), len(SECRET_NAMES))


class EnvFileTest(unittest.TestCase):
    def test_values_round_trip_through_single_quotes(self):
        values = generate_secrets() | {"RABBITMQ_DEFAULT_VHOST": "hookferry"}

        self.assertEqual(parse_env_file(env_file_text(values)), values)

    def test_refuses_a_value_that_cannot_be_single_quoted(self):
        for value in ("it's", "a\nb", "${HOME}"):
            with self.subTest(value=value), self.assertRaises(ValueError):
                env_file_text({"X": value})

    @unittest.skipUnless(os.name == "posix", "file modes are POSIX only")
    def test_the_file_is_private_from_the_start(self):
        with tempfile.TemporaryDirectory() as directory:
            path = write_env_file(Path(directory), {"X": "y"})

            self.assertEqual(path.stat().st_mode & 0o777, 0o600)


class RedactorTest(unittest.TestCase):
    def setUp(self):
        self.password = 'a$"\\#;&|<> `b'
        self.redactor = Redactor({"POSTGRES_PASSWORD": self.password, "HOOKFERRY_DEV_SEED_TOKEN": "tok_123"},
                                 {"QUERY_MARKER": "s14q0011"})

    def test_redacts_raw_json_escaped_and_percent_encoded_forms(self):
        text = f'raw {self.password} json "a$\\"\\\\#;&|<> `b" url a%24%22%5C%23%3B%26%7C%3C%3E%20%60b s14q0011 tok_123'

        redacted = self.redactor.redact(text)

        self.assertFalse(self.redactor.contains_any(redacted))
        self.assertIn("<POSTGRES_PASSWORD>", redacted)
        self.assertIn("<QUERY_MARKER>", redacted)

    def test_finds_counts_by_name_only(self):
        found = self.redactor.find("tok_123 tok_123 s14q0011", ("HOOKFERRY_DEV_SEED_TOKEN",))

        self.assertEqual(found, {"HOOKFERRY_DEV_SEED_TOKEN": 2})


class DockerGuardTest(unittest.TestCase):
    def test_refuses_a_command_whose_argument_holds_a_secret(self):
        redactor = Redactor({"POSTGRES_PASSWORD": "hunter2-secret"})
        docker = Docker(redactor.contains_any, redactor.redact)

        with self.assertRaises(SecretInArgument) as raised:
            docker.run(["run", "-e", "PGPASSWORD=hunter2-secret", "postgres"])

        self.assertNotIn("hunter2-secret", str(raised.exception))

    def test_the_callers_compose_and_service_variables_never_reach_docker(self):
        environment = clean_environment({"PATH": "/bin", "HOOKFERRY_WEBHOOK_PORT": "1", "COMPOSE_FILE": "x.yml",
                                         "POSTGRES_PASSWORD": "p", "INGESTION_DB_PASSWORD": "p", "DOCKER_HOST": "h"})

        self.assertEqual(environment, {"PATH": "/bin", "DOCKER_HOST": "h"})


if __name__ == "__main__":
    unittest.main()
