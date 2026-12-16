import unittest
from types import SimpleNamespace

from stackcheck.checks_privacy import (INFRASTRUCTURE_SECRETS, MARKER_NAMES, answered_detail, delivery_audit_lines,
                                       header_values)
from stackcheck.secret_values import Redactor, generate_marker


class HeaderValuesTest(unittest.TestCase):
    def test_finds_every_line_of_a_header_whatever_its_case(self):
        lines = [{"name": "Set-Cookie", "value": "***"}, {"name": "set-cookie", "value": "a"},
                 {"name": "X-Other", "value": "b"}]

        self.assertEqual(header_values(lines, "SET-COOKIE"), ["***", "a"])
        self.assertEqual(header_values(None, "Cookie"), [])


class AnsweredDetailTest(unittest.TestCase):
    def ctx(self, detail):
        return SimpleNamespace(event_detail=lambda event_id: detail)

    def test_waits_until_the_first_attempt_of_the_initial_run_has_a_response(self):
        in_flight = {"runs": [{"attempts": [{"responseHeaders": None}]}]}
        answered = {"runs": [{"attempts": [{"responseHeaders": []}]}]}

        self.assertIsNone(answered_detail(self.ctx(None), "e"))
        self.assertIsNone(answered_detail(self.ctx({"runs": []}), "e"))
        self.assertIsNone(answered_detail(self.ctx(in_flight), "e"))
        self.assertIs(answered_detail(self.ctx(answered), "e"), answered)


class AuditLinesTest(unittest.TestCase):
    def test_keeps_only_reveal_lines_of_the_correlation_id(self):
        log = "\n".join([
            '{"message":"Masked values revealed","correlationId":"c-1","eventId":"e"}',
            '{"message":"Masked values revealed","correlationId":"c-2","eventId":"e"}',
            '{"message":"Event stored","correlationId":"c-1"}',
            "not json",
        ])
        ctx = SimpleNamespace(stack=SimpleNamespace(logs=lambda service: (log, "")))

        self.assertEqual(delivery_audit_lines(ctx, "c-1"),
                         [{"message": "Masked values revealed", "correlationId": "c-1", "eventId": "e"}])


class NamesTest(unittest.TestCase):
    def test_markers_are_found_by_name_and_the_seed_token_is_not_an_infrastructure_secret(self):
        redactor = Redactor({}, {name: generate_marker("p") for name in MARKER_NAMES})
        text = " ".join(redactor.markers[name] for name in ("P_AUTH_MARKER", "P_REPLY_MARKER"))

        self.assertEqual(redactor.find(text, MARKER_NAMES), {"P_AUTH_MARKER": 1, "P_REPLY_MARKER": 1})
        self.assertNotIn("HOOKFERRY_DEV_SEED_TOKEN", INFRASTRUCTURE_SECRETS)
        self.assertIn("POSTGRES_PASSWORD", INFRASTRUCTURE_SECRETS)
        self.assertIn("HOOKFERRY_BFF_CLIENT_SECRET", INFRASTRUCTURE_SECRETS)


if __name__ == "__main__":
    unittest.main()
