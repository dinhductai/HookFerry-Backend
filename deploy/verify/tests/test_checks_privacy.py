import unittest
from types import SimpleNamespace

from stackcheck.checks_privacy import (MARKER_NAMES, WEBHOOK_VALUES, answered_detail, delivery_audit_lines,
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
    def test_markers_are_found_by_name_and_only_webhook_values_may_be_stored(self):
        redactor = Redactor({}, {name: generate_marker("p") for name in MARKER_NAMES})
        text = " ".join(redactor.markers[name] for name in ("P_AUTH_MARKER", "P_REPLY_MARKER"))

        self.assertEqual(redactor.find(text, MARKER_NAMES), {"P_AUTH_MARKER": 1, "P_REPLY_MARKER": 1})
        # A dump may hold only what webhooks carried: never a token, the destination's marker or a secret.
        self.assertIn("P_AUTH_MARKER", WEBHOOK_VALUES)
        self.assertIn("BODY_MARKER", WEBHOOK_VALUES)
        for name in ("P_DESTINATION_MARKER", "HOOKFERRY_DEV_SEED_TOKEN", "M_INGEST_TOKEN_1",
                     "HOOKFERRY_INSTALLATION_KEY", "POSTGRES_PASSWORD"):
            self.assertNotIn(name, WEBHOOK_VALUES)


if __name__ == "__main__":
    unittest.main()
