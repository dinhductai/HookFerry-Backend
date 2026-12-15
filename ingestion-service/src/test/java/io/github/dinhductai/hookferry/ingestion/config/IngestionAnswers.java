package io.github.dinhductai.hookferry.ingestion.config;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

/** Builds answers of Management's ingestion endpoint list, as JSON, for WireMock stubs. */
final class IngestionAnswers {

    static final String PATH = "/internal/v1/ingestion/endpoints";

    /** Keycloak's token endpoint, which the tests' WireMock also serves. */
    static final String TOKEN_PATH = "/auth/realms/hookferry/protocol/openid-connect/token";

    /** The secret from src/test/resources/config/application.yaml. */
    static final String CLIENT_SECRET = "test-only-client-secret-not-a-secret-0123";

    /** The access token the tests' Keycloak issues. */
    static final String ACCESS_TOKEN = "test-only-access-token-0123456789";

    private IngestionAnswers() {}

    /** Keycloak's answer to the client-credentials grant. */
    static String tokenAnswer(int expiresInSeconds) {
        return """
                {"access_token":"%s","token_type":"Bearer","expires_in":%d,"scope":"config.read"}\
                """.formatted(ACCESS_TOKEN, expiresInSeconds);
    }

    static String list(String... endpoints) {
        return "{\"endpoints\":[" + String.join(",", endpoints) + "]}";
    }

    /** A list with Management's configuration epoch (M1-5, TD-18). */
    static String listInEpoch(UUID epoch, String... endpoints) {
        return "{\"configurationEpoch\":\"" + epoch + "\",\"endpoints\":[" + String.join(",", endpoints) + "]}";
    }

    static String endpoint(UUID endpointId, long configVersion, String status, String ingestTokenSha256) {
        return endpoint(endpointId.toString(), configVersion, status, "GENERIC", ingestTokenSha256);
    }

    static String endpoint(
            String endpointId, long configVersion, String status, String sourceType, String ingestTokenSha256) {
        return """
                {"endpointId":"%s","configVersion":%d,"status":"%s","sourceType":"%s","ingestTokenSha256":"%s"}""".formatted(endpointId, configVersion, status, sourceType, ingestTokenSha256);
    }

    /** SHA-256 of the text's UTF-8 bytes, as 64 lowercase hexadecimal characters: the contract's encoding. */
    static String sha256Hex(String text) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
