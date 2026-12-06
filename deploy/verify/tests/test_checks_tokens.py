import base64
import json
import unittest

from stackcheck.checks_tokens import UNAUTHENTICATED, answer_of, claims_of


class AnswerOfTest(unittest.TestCase):
    def test_reads_the_status_and_the_problem_type(self):
        raw = ("HTTP/1.1 401 \r\nWWW-Authenticate: Bearer\r\nContent-Type: application/problem+json\r\n\r\n"
               f'{{"type":"{UNAUTHENTICATED}","title":"Unauthorized","status":401}}')
        self.assertEqual(answer_of(raw), (401, UNAUTHENTICATED))

    def test_a_body_without_a_problem_has_no_type(self):
        self.assertEqual(answer_of('HTTP/1.1 200 \r\nContent-Type: application/json\r\n\r\n[{"id":"x"}]'), (200, None))

    def test_a_type_in_a_header_is_not_the_problems(self):
        self.assertEqual(answer_of('HTTP/1.1 200 \r\nX-Note: "type":"urn:x"\r\n\r\n{}'), (200, None))

    def test_no_answer_has_neither(self):
        self.assertEqual(answer_of(""), (None, None))


class ClaimsOfTest(unittest.TestCase):
    def test_reads_an_unpadded_url_safe_payload(self):
        claims = {"iss": "http://hookferry.localhost:8080/auth/realms/hookferry", "scope": "config.read", "n": "~~?"}
        payload = base64.urlsafe_b64encode(json.dumps(claims).encode()).decode().rstrip("=")
        self.assertEqual(claims_of(f"e30.{payload}.c2ln"), claims)


if __name__ == "__main__":
    unittest.main()
