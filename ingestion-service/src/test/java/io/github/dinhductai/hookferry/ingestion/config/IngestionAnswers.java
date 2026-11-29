package io.github.dinhductai.hookferry.ingestion.config;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

/** Builds answers of Management's ingestion endpoint list, as JSON, for WireMock stubs. */
final class IngestionAnswers {

    static final String PATH = "/internal/v1/ingestion/endpoints";

    /** The test token from src/test/resources/config/application.yaml. */
    static final String INTERNAL_TOKEN = "test-only-internal-token-not-a-secret-0123456789";

    private IngestionAnswers() {}

    static String list(String... endpoints) {
        return "{\"endpoints\":[" + String.join(",", endpoints) + "]}";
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
