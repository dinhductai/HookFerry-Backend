package io.github.dinhductai.hookferry.bff;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.test.context.DynamicPropertyRegistry;

/**
 * A stand-in for Keycloak's realm in the BFF's tests (M1-3): the token, keys and logout endpoints of the realm, with ID
 * tokens signed by a key made for the test run. {@link #signIn} goes through the BFF's real sign-in, the redirect to
 * the realm and the callback, and returns the session cookie it ends with.
 */
public final class TestKeycloak {

    public static final String CLIENT_SECRET = "test-only-client-secret";
    public static final String USERNAME = "test-operator";
    public static final String REALM_PATH = "/auth/realms/hookferry";
    public static final String TOKEN_PATH = REALM_PATH + "/protocol/openid-connect/token";
    public static final String LOGOUT_PATH = REALM_PATH + "/protocol/openid-connect/logout";

    /** The access token every sign-in gets; the BFF relays it to Delivery (M1-4). */
    public static final String ACCESS_TOKEN = "test-access-token";

    public static final List<String> ADMIN_ROLES = List.of("hookferry-admin", "default-roles-hookferry");

    private static final WireMockServer SERVER =
            new WireMockServer(wireMockConfig().dynamicPort());
    private static final RSAKey KEY = newKey();
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    static {
        SERVER.start();
        SERVER.stubFor(get(urlPathEqualTo(REALM_PATH + "/protocol/openid-connect/certs"))
                .willReturn(aResponse()
                        .withHeader("Content-Type", "application/json")
                        .withBody(new JWKSet(KEY.toPublicJWK()).toString())));
        SERVER.stubFor(post(urlPathEqualTo(LOGOUT_PATH)).willReturn(aResponse().withStatus(204)));
    }

    private TestKeycloak() {}

    public static WireMockServer server() {
        return SERVER;
    }

    public static String issuer() {
        return "http://127.0.0.1:" + SERVER.port() + REALM_PATH;
    }

    /** Points the BFF at this realm and at the shared Redis. */
    public static void register(DynamicPropertyRegistry registry) {
        registry.add("hookferry.auth.issuer", TestKeycloak::issuer);
        registry.add("hookferry.auth.client-secret", () -> CLIENT_SECRET);
        TestRedis.register(registry);
    }

    /** The BFF's whole sign-in, as a browser does it; returns the {@code Cookie} header value of the new session. */
    public static String signIn(int bffPort) throws IOException, InterruptedException {
        return signIn(bffPort, "/").sessionCookie();
    }

    public record SignedIn(String sessionCookie, String location, HttpResponse<String> login) {}

    /**
     * A signed-in browser: its {@code Cookie} header (the session and the CSRF cookie) and the CSRF token it sends in
     * {@code X-XSRF-TOKEN}.
     */
    public record Browser(String cookies, String csrfToken) {

        public HttpRequest.Builder apply(HttpRequest.Builder request) {
            return request.header("Cookie", cookies).header("X-XSRF-TOKEN", csrfToken);
        }

        /** The request head lines a raw socket request needs, each ending with CRLF. */
        public String headerLines() {
            return "Cookie: " + cookies + "\r\nX-XSRF-TOKEN: " + csrfToken + "\r\n";
        }
    }

    public static Browser browser(int bffPort) throws IOException, InterruptedException {
        return browser(bffPort, 300, ADMIN_ROLES);
    }

    /**
     * A browser signed in with an access token that expires in {@code expiresIn} seconds, and these realm roles in the
     * ID token (M1-4).
     */
    public static Browser browser(int bffPort, int expiresIn, List<String> roles)
            throws IOException, InterruptedException {
        String session = signIn(bffPort, "/", expiresIn, roles).sessionCookie();
        String csrf =
                cookie(send(bffPort, "/api/session", session), "XSRF-TOKEN").orElseThrow();
        return new Browser(session + "; " + csrf, csrf.substring("XSRF-TOKEN=".length()));
    }

    public static SignedIn signIn(int bffPort, String returnTo) throws IOException, InterruptedException {
        return signIn(bffPort, returnTo, 300, ADMIN_ROLES);
    }

    private static SignedIn signIn(int bffPort, String returnTo, int expiresIn, List<String> roles)
            throws IOException, InterruptedException {
        HttpResponse<String> login = send(bffPort, "/api/auth/login?returnTo=" + returnTo, null);
        String anonymous = cookie(login, "HOOKFERRY_SESSION").orElseThrow();
        Map<String, String> query =
                query(URI.create(login.headers().firstValue("Location").orElseThrow()));
        stubTokens(query.get("nonce"), "test-refresh-token", expiresIn, roles);
        HttpResponse<String> callback =
                send(bffPort, "/api/auth/callback?code=test-code&state=" + encode(query.get("state")), anonymous);
        String session = cookie(callback, "HOOKFERRY_SESSION").orElseThrow();
        return new SignedIn(session, callback.headers().firstValue("Location").orElseThrow(), login);
    }

    /** The token endpoint's next answer: an ID token for {@value #USERNAME} with the given nonce. */
    public static void stubTokens(String nonce, String refreshToken) {
        stubTokens(nonce, refreshToken, 300, ADMIN_ROLES);
    }

    private static void stubTokens(String nonce, String refreshToken, int expiresIn, List<String> roles) {
        Map<String, Object> tokens = new LinkedHashMap<>();
        tokens.put("access_token", ACCESS_TOKEN);
        tokens.put("token_type", "Bearer");
        tokens.put("expires_in", expiresIn);
        tokens.put("refresh_token", refreshToken);
        tokens.put("id_token", idToken(nonce, roles));
        tokens.put("scope", "openid profile");
        StringBuilder json = new StringBuilder("{");
        tokens.forEach((name, value) -> json.append('"')
                .append(name)
                .append("\":")
                .append(value instanceof String text ? '"' + text + '"' : value)
                .append(','));
        json.setCharAt(json.length() - 1, '}');
        SERVER.stubFor(post(urlPathEqualTo(TOKEN_PATH))
                .willReturn(aResponse()
                        .withHeader("Content-Type", "application/json")
                        .withBody(json.toString())));
    }

    private static String idToken(String nonce, List<String> roles) {
        Instant now = Instant.now();
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer(issuer())
                .subject("test-subject")
                .audience("hookferry-bff")
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(300)))
                .claim("nonce", nonce)
                .claim("azp", "hookferry-bff")
                .claim("preferred_username", USERNAME)
                .claim("realm_access", Map.of("roles", roles))
                .build();
        SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(KEY.getKeyID()).build(), claims);
        try {
            jwt.sign(new RSASSASigner(KEY));
        } catch (JOSEException failure) {
            throw new IllegalStateException(failure);
        }
        return jwt.serialize();
    }

    public static HttpResponse<String> send(int port, String target, String cookie)
            throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + target))
                .timeout(Duration.ofSeconds(10));
        if (cookie != null) {
            request.header("Cookie", cookie);
        }
        return CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** {@code NAME=value} of a cookie the response sets, without its attributes. */
    public static Optional<String> cookie(HttpResponse<?> response, String name) {
        return response.headers().allValues("Set-Cookie").stream()
                .filter(header -> header.startsWith(name + "="))
                .map(header -> header.split(";", 2)[0])
                .findFirst();
    }

    public static Map<String, String> query(URI uri) {
        Map<String, String> values = new LinkedHashMap<>();
        for (String pair : uri.getRawQuery().split("&")) {
            String[] parts = pair.split("=", 2);
            values.put(
                    URLDecoder.decode(parts[0], StandardCharsets.UTF_8),
                    parts.length == 2 ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8) : "");
        }
        return values;
    }

    private static String encode(String value) {
        return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static RSAKey newKey() {
        try {
            return new RSAKeyGenerator(2048).keyID("test-key").generate();
        } catch (JOSEException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
