package io.github.dinhductai.hookferry.delivery.config;

import java.util.UUID;

/** Builds answers of Management's delivery endpoint list, as JSON, for WireMock stubs. */
final class DeliveryAnswers {

    static final String PATH = "/internal/v1/delivery/endpoints";

    /** The test token from src/test/resources/config/application.yaml. */
    static final String INTERNAL_TOKEN = "test-only-internal-token-not-a-secret-0123456789";

    static final UUID PROJECT = UUID.fromString("3f1b8c52-7d0e-4a6f-9b1c-2e8d4f6a0b13");

    /** Every test destination contains this, so a test can check that no log line quotes one. */
    static final String DESTINATION_MARKER = "test-only-destination";

    private DeliveryAnswers() {}

    static String list(String... endpoints) {
        return "{\"endpoints\":[" + String.join(",", endpoints) + "]}";
    }

    static String endpoint(UUID endpointId, long configVersion, String status, String destinationUrl) {
        return endpoint(
                endpointId.toString(),
                PROJECT.toString(),
                "Endpoint " + configVersion,
                configVersion,
                status,
                destinationUrl);
    }

    static String endpoint(
            String endpointId,
            String projectId,
            String name,
            long configVersion,
            String status,
            String destinationUrl) {
        return """
                {"endpointId":"%s","projectId":"%s","name":"%s","configVersion":%d,"status":"%s","destinationUrl":"%s"}""".formatted(endpointId, projectId, name, configVersion, status, destinationUrl);
    }

    /** A destination with credentials in it, as a real one may have. */
    static String destination(String path) {
        return "https://test-only-user:test-only-password@localhost:8099/" + DESTINATION_MARKER + "/" + path;
    }
}
