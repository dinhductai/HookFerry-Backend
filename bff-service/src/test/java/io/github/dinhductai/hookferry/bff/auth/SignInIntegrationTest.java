package io.github.dinhductai.hookferry.bff.auth;

import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static io.github.dinhductai.hookferry.bff.TestKeycloak.cookie;
import static io.github.dinhductai.hookferry.bff.TestKeycloak.send;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.jayway.jsonpath.JsonPath;
import io.github.dinhductai.hookferry.bff.TestKeycloak;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The BFF's sign-in, session view and sign-out against a stand-in for Keycloak, with sessions in a real Redis (M1-3).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SignInIntegrationTest {

    private static final String DASHBOARD = "http://hookferry.localhost:8080";
    private static final HttpClient CLIENT =
            HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

    @DynamicPropertySource
    static void keycloak(DynamicPropertyRegistry registry) {
        TestKeycloak.register(registry);
    }

    @LocalServerPort
    int port;

    @Test
    void withoutASessionTheApiAnswers401AndNoSessionIsCreated() throws Exception {
        for (String path : List.of("/api/session", "/api/delivery/events", "/api/anything")) {
            HttpResponse<String> response = send(port, path, null);

            assertThat(response.statusCode()).as(path).isEqualTo(401);
            assertThat(response.headers().firstValue("Content-Type")).hasValue("application/problem+json");
            assertThat(JsonPath.<String>read(response.body(), "$.type"))
                    .isEqualTo("urn:hookferry:problem:unauthenticated");
            assertThat(cookie(response, "HOOKFERRY_SESSION")).as(path).isEmpty();
            assertThat(response.headers().allValues("Location")).isEmpty();
        }
    }

    @Test
    void theLoginRedirectsToTheRealmWithPkceStateAndNonce() throws Exception {
        HttpResponse<String> login = send(port, "/api/auth/login?returnTo=/operations/events", null);

        assertThat(login.statusCode()).isEqualTo(302);
        URI location = URI.create(login.headers().firstValue("Location").orElseThrow());
        assertThat(location.toString()).startsWith(TestKeycloak.issuer() + "/protocol/openid-connect/auth?");
        Map<String, String> query = TestKeycloak.query(location);
        assertThat(query)
                .containsEntry("response_type", "code")
                .containsEntry("client_id", "hookferry-bff")
                .containsEntry("redirect_uri", DASHBOARD + "/api/auth/callback")
                .containsEntry("scope", "openid profile")
                .containsEntry("code_challenge_method", "S256")
                .containsKeys("state", "nonce", "code_challenge");
        assertThat(query.get("code_challenge")).matches("[A-Za-z0-9_-]{43}");
        String sessionCookie = login.headers().allValues("Set-Cookie").stream()
                .filter(header -> header.startsWith("HOOKFERRY_SESSION="))
                .findFirst()
                .orElseThrow();
        assertThat(sessionCookie).contains("; Path=/").contains("; HttpOnly").contains("; SameSite=Lax");
        assertThat(sessionCookie)
                .doesNotContain("Secure")
                .doesNotContain("Max-Age")
                .doesNotContain("Expires");
    }

    @Test
    void signingInReturnsToThePathAndChangesTheSessionId() throws Exception {
        TestKeycloak.SignedIn signedIn = TestKeycloak.signIn(port, "/operations/events?status=FAILED");

        assertThat(signedIn.location()).isEqualTo(DASHBOARD + "/operations/events?status=FAILED");
        assertThat(signedIn.sessionCookie())
                .isNotEqualTo(cookie(signedIn.login(), "HOOKFERRY_SESSION").orElseThrow());
        HttpResponse<String> session = send(port, "/api/session", signedIn.sessionCookie());
        assertThat(session.statusCode()).isEqualTo(200);
        assertThat(JsonPath.<String>read(session.body(), "$.username")).isEqualTo(TestKeycloak.USERNAME);
        assertThat(JsonPath.<List<String>>read(session.body(), "$.roles"))
                .containsExactly("default-roles-hookferry", "hookferry-admin");
        assertThat(session.body()).doesNotContainIgnoringCase("token").doesNotContain("eyJ");
        assertThat(session.headers().firstValue("Cache-Control")).hasValue("no-store");
        assertThat(cookie(session, "XSRF-TOKEN")).isPresent();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "https://evil.example/",
                "//evil.example/",
                "/\\evil.example",
                "/\\\\evil.example",
                "/ops page",
                "/api/delivery/events",
                "/auth/realms/master/",
                "operations"
            })
    void anUnsafeReturnToGoesToTheDashboardsStartPage(String returnTo) throws Exception {
        TestKeycloak.SignedIn signedIn = TestKeycloak.signIn(
                port, java.net.URLEncoder.encode(returnTo, java.nio.charset.StandardCharsets.UTF_8));

        assertThat(signedIn.location()).isEqualTo(DASHBOARD + "/");
    }

    @Test
    void aCallbackWithAnotherStateFailsWithAFixedCode() throws Exception {
        HttpResponse<String> login = send(port, "/api/auth/login", null);
        String anonymous = cookie(login, "HOOKFERRY_SESSION").orElseThrow();

        HttpResponse<String> callback = send(port, "/api/auth/callback?code=c&state=not-the-state", anonymous);

        assertThat(callback.statusCode()).isEqualTo(302);
        assertThat(callback.headers().firstValue("Location")).hasValue(DASHBOARD + "/login?error=sign-in-failed");
        assertThat(send(port, "/api/session", anonymous).statusCode()).isEqualTo(401);
    }

    @Test
    void signOutNeedsTheCsrfHeaderAndEndsBothSessions() throws Exception {
        String session = TestKeycloak.signIn(port);
        String csrf = cookie(send(port, "/api/session", session), "XSRF-TOKEN").orElseThrow();

        HttpResponse<String> withoutHeader = post("/api/auth/logout", session + "; " + csrf, null);
        assertThat(withoutHeader.statusCode()).isEqualTo(403);
        assertThat(JsonPath.<String>read(withoutHeader.body(), "$.type"))
                .isEqualTo("urn:hookferry:problem:csrf-token-invalid");
        assertThat(send(port, "/api/session", session).statusCode()).isEqualTo(200);

        TestKeycloak.server().resetRequests();
        HttpResponse<String> signedOut =
                post("/api/auth/logout", session + "; " + csrf, csrf.substring("XSRF-TOKEN=".length()));

        assertThat(signedOut.statusCode()).isEqualTo(200);
        assertThat(signedOut.body()).isEqualTo("{\"providerSignedOut\":true}");
        List<LoggedRequest> logouts =
                TestKeycloak.server().findAll(postRequestedFor(urlPathEqualTo(TestKeycloak.LOGOUT_PATH)));
        assertThat(logouts).hasSize(1);
        assertThat(logouts.get(0).getBodyAsString())
                .contains("refresh_token=test-refresh-token")
                .contains("client_id=hookferry-bff");
        assertThat(send(port, "/api/session", session).statusCode()).isEqualTo(401);
        assertThat(signedOut.headers().allValues("Set-Cookie"))
                .anySatisfy(header -> assertThat(header).startsWith("HOOKFERRY_SESSION=;"));
    }

    private HttpResponse<String> post(String path, String cookies, String csrfHeader) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10))
                .header("Cookie", cookies)
                .POST(HttpRequest.BodyPublishers.noBody());
        if (csrfHeader != null) {
            request.header("X-XSRF-TOKEN", csrfHeader);
        }
        return CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
