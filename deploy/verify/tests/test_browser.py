import unittest

from stackcheck.browser import Browser, SignInError, form_action
from stackcheck.httpraw import Response


def response(status=200, headers=(), body=b""):
    return Response(status, [(name.lower(), value) for name, value in headers], body)


class CookieTest(unittest.TestCase):
    def test_keeps_cookies_by_path_and_forgets_deleted_ones(self):
        browser = Browser(32100)
        browser._store(response(headers=[("Set-Cookie", "HOOKFERRY_SESSION=abc; Path=/; HttpOnly; SameSite=Lax"),
                                         ("Set-Cookie", "KEYCLOAK_IDENTITY=k; Path=/auth/realms/hookferry/")]))

        self.assertEqual(browser.cookie_header("/api/session"), "HOOKFERRY_SESSION=abc")
        self.assertEqual(browser.cookie_header("/auth/realms/hookferry/x?y=1"),
                         "HOOKFERRY_SESSION=abc; KEYCLOAK_IDENTITY=k")
        self.assertEqual(browser.cookies["HOOKFERRY_SESSION"].attributes, "Path=/; HttpOnly; SameSite=Lax")

        browser._store(response(headers=[("Set-Cookie", "HOOKFERRY_SESSION=; Max-Age=0; Path=/")]))
        self.assertNotIn("HOOKFERRY_SESSION", browser.cookies)


class RedirectTest(unittest.TestCase):
    def test_follows_only_the_dashboards_own_address(self):
        browser = Browser(32100)

        self.assertEqual(browser.target_of("http://hookferry.localhost:32100/auth/x?a=1"), "/auth/x?a=1")
        self.assertEqual(browser.target_of("/login?error=x"), "/login?error=x")
        for location in ("http://evil.example/auth/x", "http://hookferry.localhost:32101/", "https://hookferry.localhost:32100/"):
            with self.subTest(location=location), self.assertRaises(SignInError):
                browser.target_of(location)

    def test_on_the_admin_port_follows_only_127_0_0_1(self):
        browser = Browser(32180, host_name="127.0.0.1")

        self.assertEqual(browser.host, "127.0.0.1:32180")
        self.assertEqual(browser.target_of("http://127.0.0.1:32180/auth/admin/master/console/?code=x"),
                         "/auth/admin/master/console/?code=x")
        for location in ("http://hookferry.localhost:32180/auth/x", "http://localhost:32180/auth/x"):
            with self.subTest(location=location), self.assertRaises(SignInError):
                browser.target_of(location)

    def test_reads_keycloaks_form_action_unescaped(self):
        page = response(body=b'<form id="kc-form-login" action="http://hookferry.localhost:32100/auth/realms/'
                             b'hookferry/login-actions/authenticate?session_code=a&amp;tab_id=b" method="post">')

        self.assertEqual(form_action(Browser(32100), page),
                         "/auth/realms/hookferry/login-actions/authenticate?session_code=a&tab_id=b")
        with self.assertRaises(SignInError):
            form_action(Browser(32100), response(status=400))


if __name__ == "__main__":
    unittest.main()
