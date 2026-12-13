import unittest

from stackcheck.checks_auth import expected_issuer, one_time_password, token_error
from stackcheck.httpraw import Response

INSTALL_OUTPUT = """Starting Keycloak (the first start creates its database and imports the realm; this can take a few minutes)
Creating a temporary bootstrap account (Keycloak is stopped meanwhile)
Updating Keycloak, then removing the temporary account

Keycloak's administrator: hookferry-admin
One-time password of hookferry-admin (shown only now; Keycloak asks for a new one at the first sign-in): 0a1b2c3d4e5f
Sign in on http://127.0.0.1:8180/auth/admin/
The dashboard's user: operator
One-time password of operator (shown only now; asked to change at the first sign-in): 9f8e7d6c5b4a
Updated: the master realm's sign-in address (the admin port); the BFF client's secret, redirect URI, role scope
and ID-token roles; the service accounts' secrets;
the realm's SSO timeouts (1800s idle, 28800s at most) and access-token lifespan (300s).
"""


class OneTimePasswordTest(unittest.TestCase):
    def test_reads_the_password_install_printed_for_each_account(self):
        self.assertEqual(one_time_password(INSTALL_OUTPUT), "0a1b2c3d4e5f")
        self.assertEqual(one_time_password(INSTALL_OUTPUT, "operator"), "9f8e7d6c5b4a")

    def test_finds_none_when_the_account_already_existed(self):
        self.assertIsNone(one_time_password("Keycloak's administrator hookferry-admin already exists: kept.\n"))
        self.assertIsNone(one_time_password(INSTALL_OUTPUT.replace("of operator", "of other"), "operator"))

    def test_finds_none_when_two_were_printed(self):
        self.assertIsNone(one_time_password(INSTALL_OUTPUT + INSTALL_OUTPUT))

    def test_ignores_the_phrase_inside_another_line(self):
        self.assertIsNone(one_time_password("echo One-time password of hookferry-admin (x): y\n"))


class IssuerAndTokenErrorTest(unittest.TestCase):
    def test_the_issuer_is_the_browsers_address_of_the_realm(self):
        self.assertEqual(expected_issuer(8080), "http://hookferry.localhost:8080/auth/realms/hookferry")

    def test_token_error_reads_the_description_or_falls_back_to_the_status(self):
        refused = Response(401, [], b'{"error":"invalid_grant","error_description":"Invalid user credentials"}')
        self.assertEqual(token_error(refused), "Invalid user credentials")
        self.assertEqual(token_error(Response(502, [], b"<html>")), "status 502")


if __name__ == "__main__":
    unittest.main()
