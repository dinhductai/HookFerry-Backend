package io.github.dinhductai.hookferry.management;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okForContentType;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import org.springframework.test.context.DynamicPropertyRegistry;

/**
 * Keycloak's side of the service-account tokens, for tests: a signing key made here, its JWKS served by WireMock, and
 * tokens shaped like the ones the realm issues to {@code hookferry-ingestion}.
 */
public final class TestTokens {

    /** The issuer in src/test/resources/config/application.yaml. */
    public static final String ISSUER = "http://issuer.test/auth/realms/hookferry";

    public static final String JWKS_PATH = "/auth/realms/hookferry/protocol/openid-connect/certs";

    /** The realm's key, whose public half the JWKS serves. */
    public static final RSAKey REALM_KEY = newKey("test-realm-key");

    /** A key the realm does not publish. */
    public static final RSAKey OTHER_KEY = newKey("test-other-key");

    private TestTokens() {}

    /** A started WireMock that serves the realm's JWKS; the test registers it with {@link #register}. */
    public static WireMockServer startKeyServer() {
        WireMockServer server = new WireMockServer(options().dynamicPort());
        server.start();
        server.stubFor(get(urlPathEqualTo(JWKS_PATH))
                .willReturn(okForContentType("application/json", new JWKSet(REALM_KEY.toPublicJWK()).toString())));
        return server;
    }

    public static void register(WireMockServer keyServer, DynamicPropertyRegistry registry) {
        registry.add("hookferry.tokens.jwk-set-uri", () -> keyServer.baseUrl() + JWKS_PATH);
    }

    /** Ingestion's service-account token, as the realm issues it: valid for five minutes. */
    public static String serviceAccountToken() {
        return sign(serviceAccountClaims().build());
    }

    /** The claims of Ingestion's service-account token, for a test to change one of them. */
    public static JWTClaimsSet.Builder serviceAccountClaims() {
        Instant now = Instant.now();
        return new JWTClaimsSet.Builder()
                .issuer(ISSUER)
                .audience(List.of("hookferry-management"))
                .subject("00000000-0000-4000-8000-00000000000a")
                .claim("azp", "hookferry-ingestion")
                .claim("typ", "Bearer")
                .claim("scope", "config.read")
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plus(Duration.ofMinutes(5))));
    }

    /** The operator's access token, as the BFF relays it: both services' audiences and the realm role. */
    public static String operatorToken() {
        return sign(operatorClaims().build());
    }

    /** The claims of the operator's access token, for a test to change one of them. */
    public static JWTClaimsSet.Builder operatorClaims() {
        Instant now = Instant.now();
        return new JWTClaimsSet.Builder()
                .issuer(ISSUER)
                .audience(List.of("hookferry-delivery", "hookferry-management"))
                .subject("00000000-0000-4000-8000-00000000000b")
                .claim("azp", "hookferry-bff")
                .claim("typ", "Bearer")
                .claim("scope", "openid")
                .claim("realm_access", Map.of("roles", List.of("default-roles-hookferry", "hookferry-admin")))
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plus(Duration.ofMinutes(5))));
    }

    public static String sign(JWTClaimsSet claims) {
        return sign(claims, REALM_KEY);
    }

    public static String sign(JWTClaimsSet claims, RSAKey key) {
        try {
            return sign(claims, key.getKeyID(), new RSASSASigner(key));
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Signs with any signer, as RS256 unless the signer says otherwise, under this key ID. */
    public static String sign(JWTClaimsSet claims, String keyId, JWSSigner signer) {
        JWSAlgorithm algorithm = signer.supportedJWSAlgorithms().contains(JWSAlgorithm.RS256)
                ? JWSAlgorithm.RS256
                : signer.supportedJWSAlgorithms().iterator().next();
        SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(algorithm)
                        .keyID(keyId)
                        .type(JOSEObjectType.JWT)
                        .build(),
                claims);
        try {
            jwt.sign(signer);
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
        return jwt.serialize();
    }

    private static RSAKey newKey(String keyId) {
        try {
            return new RSAKeyGenerator(2048).keyID(keyId).generate();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }
}
