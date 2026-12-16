import os
import re
import tempfile
import unittest
from pathlib import Path

from stackcheck.docker import (
    CAUSE_LINES, LINE_LENGTH, TAIL_LINES, Completed, Docker, SecretInArgument, clean_environment, failure_lines,
)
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

    def test_redis_and_the_client_secret_get_url_safe_values(self):
        values = generate_secrets()

        for name in ("REDIS_PASSWORD", "HOOKFERRY_BFF_CLIENT_SECRET"):
            self.assertRegex(values[name], r"^[A-Za-z0-9_-]{43,64}$", name)


    def test_the_installation_key_is_32_random_bytes_as_hex(self):
        self.assertRegex(generate_secrets()["HOOKFERRY_INSTALLATION_KEY"], r"^[0-9a-f]{64}$")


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


class FailureDescriptionTest(unittest.TestCase):
    """A failed build reports its cause, which comes long before the last lines, bounded and redacted."""

    CAUSE = "#58 8.063 ./mvnw: exec: line 150: /root/.m2/wrapper/dists/apache-maven-3.9.16/56ba1f9f/bin/mvn: not found"
    LAST = "failed to solve: process \"/bin/sh -c sh ./mvnw ...\" did not complete successfully: exit code: 127"

    def describe(self, output: str, redactor: Redactor = Redactor({})) -> str:
        docker = Docker(redactor.contains_any, redactor.redact)
        return docker.describe_failure(["compose", "-p", "x", "build"], Completed(1, "", output))

    def test_keeps_a_cause_that_comes_before_the_last_lines(self):
        progress = [f"#57 {n}.0 [INFO] Compiling {n} source files" for n in range(200)]
        output = "\n".join([self.CAUSE, "", *progress, "#58 ERROR: process did not complete", self.LAST])

        message = self.describe(output)

        self.assertIn(self.CAUSE, message)
        self.assertTrue(message.endswith(self.LAST))
        self.assertNotIn("Compiling 100 source files", message)
        self.assertLess(message.index(self.CAUSE), message.index(" | ... | "))

    def test_a_short_output_is_kept_whole_without_a_gap(self):
        message = self.describe("first\n\nsecond error\nthird")

        self.assertTrue(message.endswith(": first | second error | third"))

    def test_lines_and_their_length_are_bounded_and_a_long_line_keeps_its_end(self):
        long_line = "error " + "x" * 5000 + " exit code: 1"
        output = "\n".join([f"error {n} {long_line}" for n in range(1000)])

        kept = failure_lines(output)
        message = self.describe(output)

        self.assertEqual(len(kept), CAUSE_LINES + 1 + TAIL_LINES)
        self.assertTrue(all(len(line) <= LINE_LENGTH for line in kept))
        self.assertTrue(kept[0].endswith("exit code: 1"))
        self.assertLess(len(message), (CAUSE_LINES + 1 + TAIL_LINES) * (LINE_LENGTH + 3) + 100)

    def test_repeated_causes_are_kept_once(self):
        output = "\n".join([self.CAUSE] * 50 + [f"line {n}" for n in range(30)])

        self.assertEqual(self.describe(output).count(self.CAUSE), 1)

    def test_a_secret_is_redacted_before_a_line_is_cut(self):
        secret = "hunter2-secret-value"
        redactor = Redactor({"POSTGRES_PASSWORD": secret})
        # The secret straddles the cut, so cutting before redacting would leave its first ten or so characters.
        cause = "error " + "y" * (LINE_LENGTH // 2 - 20) + secret + "z" * LINE_LENGTH
        output = "\n".join([cause, *[f"line {n}" for n in range(30)]])

        message = self.describe(output, redactor)

        self.assertNotIn("hunter2", message)
        self.assertFalse(redactor.contains_any(message))


if __name__ == "__main__":
    unittest.main()
