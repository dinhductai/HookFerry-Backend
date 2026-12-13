"""A browser for the dashboard, as small as the checks need (M1-3): it keeps cookies, follows the sign-in through the
edge to Keycloak's form and back to the BFF, and records every response the BFF sent it.

It speaks only to the dashboard listener on 127.0.0.1, with Host hookferry.localhost, the name the browser and Keycloak's
issuer share. Every redirect it follows must stay on that address. The checks of M1-4 also use it on Keycloak's admin
port, as 127.0.0.1, for the administrator's first sign-in.
"""

import html
import re
from dataclasses import dataclass, field
from typing import Optional
from urllib.parse import urlencode, urlsplit

from .httpraw import Response, request

ISSUER_HOST = "hookferry.localhost"
MAX_STEPS = 8
_FORM_ACTION = re.compile(r'<form[^>]*\baction="([^"]+)"', re.IGNORECASE)


class SignInError(Exception):
    """The sign-in did not take the expected path; the message names the step, never a value."""


@dataclass
class Cookie:
    value: str
    path: str
    attributes: str  # the Set-Cookie header's attributes, as sent


@dataclass
class Browser:
    port: int
    host_name: str = ISSUER_HOST
    cookies: dict[str, Cookie] = field(default_factory=dict)
    bff_responses: list[Response] = field(default_factory=list)  # every /api/ answer, for the token scan

    @property
    def host(self) -> str:
        return f"{self.host_name}:{self.port}"

    @property
    def origin(self) -> str:
        return f"http://{self.host}"

    def cookie_header(self, target: str) -> Optional[str]:
        path = target.split("?", 1)[0]
        pairs = [f"{name}={cookie.value}" for name, cookie in self.cookies.items() if path.startswith(cookie.path)]
        return "; ".join(pairs) or None

    @property
    def csrf_token(self) -> Optional[str]:
        cookie = self.cookies.get("XSRF-TOKEN")
        return cookie.value if cookie else None

    def send(self, method: str, target: str, body: Optional[bytes] = None, headers: tuple = (), csrf: bool = False,
             correlation_id: Optional[str] = None) -> Response:
        lines = list(headers)
        cookie = self.cookie_header(target)
        if cookie:
            lines.append(f"Cookie: {cookie}")
        if csrf and self.csrf_token:
            lines.append(f"X-XSRF-TOKEN: {self.csrf_token}")
        response = request(self.port, method, target, host=self.host, headers=lines, body=body,
                           correlation_id=correlation_id)
        self._store(response)
        if target.startswith("/api/"):
            self.bff_responses.append(response)
        return response

    def form(self, target: str, values: dict[str, str]) -> Response:
        return self.send("POST", target, urlencode(values).encode(),
                         headers=("Content-Type: application/x-www-form-urlencoded",))

    def _store(self, response: Response) -> None:
        for header in response.all("set-cookie"):
            pair, _, attributes = header.partition(";")
            name, _, value = pair.strip().partition("=")
            path = "/"
            for attribute in attributes.split(";"):
                key, _, attribute_value = attribute.strip().partition("=")
                if key.lower() == "path" and attribute_value:
                    path = attribute_value
            expired = re.search(r"max-age=0\b", attributes, re.IGNORECASE) or not value
            if expired:
                self.cookies.pop(name, None)
            else:
                self.cookies[name] = Cookie(value, path, attributes.strip())

    def target_of(self, location: Optional[str]) -> str:
        """The path and query of a redirect, which must point at this dashboard's own address."""
        if not location:
            raise SignInError("a redirect had no Location")
        parts = urlsplit(location)
        if parts.scheme or parts.netloc:
            if f"{parts.scheme}://{parts.netloc}" != self.origin:
                raise SignInError("a redirect left the dashboard's address")
        return parts.path + (f"?{parts.query}" if parts.query else "")


def page_summary(page: Response) -> str:
    """The page's title and Keycloak's message on it: fixed texts of Keycloak's theme, never a value sent."""
    text = page.body.decode("utf-8", "replace")
    found = [html.unescape(re.sub(r"<[^>]+>", "", part).strip())
             for groups in re.findall(r"<title>(.*?)</title>|class=\"[^\"]*(?:kc-feedback-text|instruction|alert)[^\"]*\"[^>]*>(.*?)</",
                                 text, re.DOTALL | re.IGNORECASE) for part in groups if part]
    return " | ".join(item for item in found if item)[:200] or f"{len(text)} characters, no title"


def form_action(browser: Browser, page: Response) -> str:
    match = _FORM_ACTION.search(page.body.decode("utf-8", "replace"))
    if page.status != 200 or not match:
        raise SignInError(f"expected Keycloak's form, got {page.status}")
    return browser.target_of(html.unescape(match.group(1)))


@dataclass
class SignedIn:
    browser: Browser
    callback: Response  # the BFF's answer to Keycloak's redirect back
    asked_new_password: bool


def sign_in(port: int, username: str, password: str, new_password: Optional[str] = None,
            browser: Optional[Browser] = None, return_to: str = "/") -> SignedIn:
    """The whole sign-in, as a browser does it: the BFF's login, Keycloak's form, its password change when it asks for
    one (with new_password), the callback, and the session view, which sets the CSRF cookie."""
    browser = browser or Browser(port)
    login = browser.send("GET", f"/api/auth/login?returnTo={return_to}")
    if login.status != 302:
        raise SignInError(f"the BFF's login answered {login.status}")
    target, asked = through_keycloak(browser, browser.target_of(login.first("location")), username, password,
                                     new_password, back_to="/api/")
    if not target.startswith("/api/auth/callback?"):
        # The path only: a query could hold a code or an error text.
        raise SignInError(f"Keycloak sent the browser to {target.split('?', 1)[0]}, not to the BFF's callback")
    callback = browser.send("GET", target)
    if callback.status != 302 or "HOOKFERRY_SESSION" not in browser.cookies:
        raise SignInError(f"the callback answered {callback.status}")
    browser.send("GET", "/api/session")
    return SignedIn(browser, callback, asked)


def through_keycloak(browser: Browser, start: str, username: str, password: str, new_password: Optional[str],
                     back_to: str) -> tuple[str, bool]:
    """Keycloak's forms from its authorization endpoint on: the sign-in, and the password change when it asks for one
    (with new_password). Returns the target of Keycloak's redirect back to a path under back_to, unfollowed, and
    whether it asked for a new password."""
    response = browser.send("GET", start)
    asked = False
    for _ in range(MAX_STEPS):
        if response.status == 302:  # within Keycloak (a required action), or back to the client
            target = browser.target_of(response.first("location"))
            if target.startswith(back_to):
                return target, asked
            response = browser.send("GET", target)
        elif response.status == 200 and b"password-new" in response.body:
            if new_password is None:
                raise SignInError("Keycloak asked for a new password")
            asked = True
            response = browser.form(form_action(browser, response), {"password-new": new_password,
                                                                     "password-confirm": new_password})
        elif response.status == 200 and b'name="username"' in response.body:
            response = browser.form(form_action(browser, response), {"username": username, "password": password,
                                                                     "credentialId": ""})
        else:
            raise SignInError(f"Keycloak answered {response.status} without a form the run knows: {page_summary(response)}")
    raise SignInError(f"the sign-in took more than {MAX_STEPS} steps")
