package io.github.dinhductai.hookferry.ingestion.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class IngestionViewValidatorTest {

    private static final String ID = "5a2c9e71-4b3d-4f8e-a6c1-0d9e8f7a6b51";
    private static final String OTHER_ID = "9e4f1a3b-6c2d-4e5f-8a7b-1c0d2e3f4a92";
    private static final String HASH = IngestionAnswers.sha256Hex("test-only-ingest-token");
    private static final String OTHER_HASH = IngestionAnswers.sha256Hex("test-only-other-token");

    @Test
    void mapsEveryFieldAndDecodesTheHashToItsThirtyTwoBytes() {
        var answer = new IngestionEndpointList(
                null,
                List.of(
                        new IngestionEndpointView(ID, 3L, "DELETED", "GENERIC", HASH, null),
                        new IngestionEndpointView(OTHER_ID, 1L, "ACTIVE", "GENERIC", OTHER_HASH, null)));

        List<ReplicatedEndpoint> endpoints = IngestionViewValidator.validate(answer);

        assertThat(endpoints).hasSize(2);
        ReplicatedEndpoint first = endpoints.getFirst();
        assertThat(first.endpointId()).isEqualTo(UUID.fromString(ID));
        assertThat(first.configVersion()).isEqualTo(3);
        assertThat(first.status()).isEqualTo(EndpointStatus.DELETED);
        assertThat(first.sourceType()).isEqualTo(SourceType.GENERIC);
        assertThat(first.ingestTokenSha256())
                .hasSize(32)
                .isEqualTo(HexFormat.of().parseHex(HASH));
        assertThat(first.toString()).doesNotContain(HASH);
    }

    @Test
    void acceptsAnEmptyList() {
        assertThat(IngestionViewValidator.validate(new IngestionEndpointList(null, List.of())))
                .isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidEndpoints")
    void rejectsTheWholeAnswerWithoutQuotingTheValue(
            String expectedMessage, IngestionEndpointView invalid, String offendingValue) {
        var answer = new IngestionEndpointList(
                null, List.of(new IngestionEndpointView(OTHER_ID, 1L, "ACTIVE", "GENERIC", OTHER_HASH, null), invalid));

        assertThatThrownBy(() -> IngestionViewValidator.validate(answer))
                .isInstanceOf(InvalidConfigurationException.class)
                .hasMessage(expectedMessage)
                .message()
                .doesNotContain(offendingValue);
    }

    static Stream<Arguments> invalidEndpoints() {
        return Stream.of(
                invalid("endpoints[1].endpointId is missing", view(null, 1L, "ACTIVE", "GENERIC", HASH), "null"),
                invalid(
                        "endpoints[1].endpointId is not a UUID",
                        view("not-a-uuid", 1L, "ACTIVE", "GENERIC", HASH),
                        "not-a-uuid"),
                invalid(
                        "endpoints[1].endpointId is not a UUID",
                        view("1-2-3-4-5", 1L, "ACTIVE", "GENERIC", HASH),
                        "1-2-3-4-5"),
                invalid("endpoints[1].configVersion is missing", view(ID, null, "ACTIVE", "GENERIC", HASH), "null"),
                invalid("endpoints[1].configVersion is not positive", view(ID, 0L, "ACTIVE", "GENERIC", HASH), "0"),
                invalid("endpoints[1].configVersion is not positive", view(ID, -4L, "ACTIVE", "GENERIC", HASH), "-4"),
                invalid("endpoints[1].status is missing", view(ID, 1L, null, "GENERIC", HASH), "null"),
                invalid(
                        "endpoints[1].status is not a supported value",
                        view(ID, 1L, "PAUSED", "GENERIC", HASH),
                        "PAUSED"),
                invalid(
                        "endpoints[1].status is not a supported value",
                        view(ID, 1L, "active", "GENERIC", HASH),
                        "active"),
                invalid("endpoints[1].sourceType is missing", view(ID, 1L, "ACTIVE", null, HASH), "null"),
                invalid(
                        "endpoints[1].sourceType is not a supported value",
                        view(ID, 1L, "ACTIVE", "GITHUB", HASH),
                        "GITHUB"),
                invalid("endpoints[1].ingestTokenSha256 is missing", view(ID, 1L, "ACTIVE", "GENERIC", null), "null"),
                invalid(
                        "endpoints[1].ingestTokenSha256 is not 64 lowercase hexadecimal characters",
                        view(ID, 1L, "ACTIVE", "GENERIC", HASH.substring(2)),
                        HASH.substring(2)),
                invalid(
                        "endpoints[1].ingestTokenSha256 is not 64 lowercase hexadecimal characters",
                        view(ID, 1L, "ACTIVE", "GENERIC", HASH + "00"),
                        HASH),
                invalid(
                        "endpoints[1].ingestTokenSha256 is not 64 lowercase hexadecimal characters",
                        view(ID, 1L, "ACTIVE", "GENERIC", HASH.toUpperCase()),
                        HASH.toUpperCase()),
                invalid(
                        "endpoints[1].ingestTokenSha256 is not 64 lowercase hexadecimal characters",
                        view(ID, 1L, "ACTIVE", "GENERIC", "z".repeat(64)),
                        "z".repeat(64)),
                invalid(
                        "endpoints[1].endpointId repeats an earlier endpoint",
                        view(OTHER_ID, 2L, "ACTIVE", "GENERIC", HASH),
                        HASH),
                invalid(
                        "endpoints[1].ingestTokenSha256 repeats an earlier endpoint",
                        view(ID, 1L, "ACTIVE", "GENERIC", OTHER_HASH),
                        OTHER_HASH));
    }

    @Test
    void rejectsANullEndpoint() {
        var answer = new IngestionEndpointList(null, Arrays.asList(view(ID, 1L, "ACTIVE", "GENERIC", HASH), null));

        assertThatThrownBy(() -> IngestionViewValidator.validate(answer))
                .isInstanceOf(InvalidConfigurationException.class)
                .hasMessage("endpoints[1] is null");
    }

    @Test
    void rejectsAnAnswerWithoutAList() {
        assertThatThrownBy(() -> IngestionViewValidator.validate(new IngestionEndpointList(null, null)))
                .isInstanceOf(InvalidConfigurationException.class)
                .hasMessage("the answer has no endpoints list");
        assertThatThrownBy(() -> IngestionViewValidator.validate(null))
                .isInstanceOf(InvalidConfigurationException.class)
                .hasMessage("the answer has no body");
    }

    private static Arguments invalid(String message, IngestionEndpointView view, String offendingValue) {
        return Arguments.of(message, view, offendingValue);
    }

    private static IngestionEndpointView view(
            String endpointId, Long configVersion, String status, String sourceType, String ingestTokenSha256) {
        return new IngestionEndpointView(endpointId, configVersion, status, sourceType, ingestTokenSha256, null);
    }
}
