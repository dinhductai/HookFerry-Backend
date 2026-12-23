package io.github.dinhductai.hookferry.delivery.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class DeliveryViewValidatorTest {

    private static final String ID = "5a2c9e71-4b3d-4f8e-a6c1-0d9e8f7a6b51";
    private static final String OTHER_ID = "9e4f1a3b-6c2d-4e5f-8a7b-1c0d2e3f4a92";
    private static final String PROJECT = "3f1b8c52-7d0e-4a6f-9b1c-2e8d4f6a0b13";
    private static final String DESTINATION = DeliveryAnswers.destination("a");

    @Test
    void mapsEveryFieldAndNeverPrintsTheDestination() {
        var answer = new DeliveryEndpointList(
                null,
                List.of(
                        new DeliveryEndpointView(ID, PROJECT, "Orders", 3L, "DELETED", DESTINATION, null),
                        new DeliveryEndpointView(OTHER_ID, PROJECT, "", 1L, "ACTIVE", DESTINATION, null)));

        List<ReplicatedEndpoint> endpoints = DeliveryViewValidator.validate(answer);

        assertThat(endpoints)
                .containsExactly(
                        new ReplicatedEndpoint(
                                UUID.fromString(ID),
                                UUID.fromString(PROJECT),
                                "Orders",
                                3,
                                EndpointStatus.DELETED,
                                DESTINATION),
                        new ReplicatedEndpoint(
                                UUID.fromString(OTHER_ID),
                                UUID.fromString(PROJECT),
                                "",
                                1,
                                EndpointStatus.ACTIVE,
                                DESTINATION));
        assertThat(endpoints.getFirst().toString()).doesNotContain(DeliveryAnswers.DESTINATION_MARKER);
        assertThat(answer.toString()).doesNotContain(DeliveryAnswers.DESTINATION_MARKER);
    }

    @Test
    void takesTheDeliverySettingsAndTheDefaultsForThoseMissing() {
        assertThat(DeliveryViewValidator.validateOne(view(20, 30, 16)).delivery())
                .isEqualTo(new DeliverySettings(20, 30, 16));
        assertThat(DeliveryViewValidator.validateOne(view(1, 1, 1)).delivery())
                .isEqualTo(new DeliverySettings(1, 1, 1));
        assertThat(DeliveryViewValidator.validateOne(view(null, 3, null)).delivery())
                .isEqualTo(new DeliverySettings(7, 3, 5));
    }

    private static DeliveryEndpointView view(Integer attempts, Integer timeout, Integer concurrent) {
        return new DeliveryEndpointView(
                ID, PROJECT, "N", 1L, "ACTIVE", DESTINATION, attempts, timeout, concurrent, null);
    }

    @Test
    void acceptsANameOfExactlyOneHundredCharactersCountingCodePoints() {
        String hundredEmoji = "🚀".repeat(100);

        List<ReplicatedEndpoint> endpoints = DeliveryViewValidator.validate(new DeliveryEndpointList(
                null, List.of(new DeliveryEndpointView(ID, PROJECT, hundredEmoji, 1L, "ACTIVE", DESTINATION, null))));

        assertThat(endpoints.getFirst().name()).isEqualTo(hundredEmoji);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidEndpoints")
    void rejectsTheWholeAnswerWithoutQuotingTheValue(
            String expectedMessage, DeliveryEndpointView invalid, String offendingValue) {
        var answer = new DeliveryEndpointList(
                null,
                List.of(
                        new DeliveryEndpointView(OTHER_ID, PROJECT, "Other", 1L, "ACTIVE", DESTINATION, null),
                        invalid));

        assertThatThrownBy(() -> DeliveryViewValidator.validate(answer))
                .isInstanceOf(InvalidConfigurationException.class)
                .hasMessage(expectedMessage)
                .message()
                .doesNotContain(offendingValue)
                .doesNotContain(DeliveryAnswers.DESTINATION_MARKER);
    }

    static Stream<Arguments> invalidEndpoints() {
        return Stream.of(
                invalid("endpoints[1].endpointId is missing", view(null, PROJECT, "N", 1L, "ACTIVE", DESTINATION), "-"),
                invalid(
                        "endpoints[1].endpointId is not a UUID",
                        view("1-2-3-4-5", PROJECT, "N", 1L, "ACTIVE", DESTINATION),
                        "1-2-3-4-5"),
                invalid("endpoints[1].projectId is missing", view(ID, null, "N", 1L, "ACTIVE", DESTINATION), "-"),
                invalid(
                        "endpoints[1].projectId is not a UUID",
                        view(ID, "project-x", "N", 1L, "ACTIVE", DESTINATION),
                        "project-x"),
                invalid("endpoints[1].name is missing", view(ID, PROJECT, null, 1L, "ACTIVE", DESTINATION), "-"),
                invalid(
                        "endpoints[1].name is longer than 100 characters",
                        view(ID, PROJECT, "n".repeat(101), 1L, "ACTIVE", DESTINATION),
                        "n".repeat(101)),
                invalid(
                        "endpoints[1].configVersion is missing",
                        view(ID, PROJECT, "N", null, "ACTIVE", DESTINATION),
                        "-"),
                invalid(
                        "endpoints[1].configVersion is not positive",
                        view(ID, PROJECT, "N", 0L, "ACTIVE", DESTINATION),
                        "0"),
                invalid("endpoints[1].status is missing", view(ID, PROJECT, "N", 1L, null, DESTINATION), "-"),
                invalid(
                        "endpoints[1].status is not a supported value",
                        view(ID, PROJECT, "N", 1L, "ARCHIVED", DESTINATION),
                        "ARCHIVED"),
                invalid("endpoints[1].destinationUrl is missing", view(ID, PROJECT, "N", 1L, "ACTIVE", null), "-"),
                invalid("endpoints[1].destinationUrl is blank", view(ID, PROJECT, "N", 1L, "ACTIVE", "  "), "-"),
                invalid("endpoints[1].maxAttempts is not from 1 to 20", view(21, 10, 5), "21,"),
                invalid("endpoints[1].timeoutSeconds is not from 1 to 30", view(7, 31, 5), "31"),
                invalid("endpoints[1].maxConcurrentAttempts is not from 1 to 16", view(7, 10, 0), "0,"),
                invalid(
                        "endpoints[1].endpointId repeats an earlier endpoint",
                        view(OTHER_ID, PROJECT, "N", 2L, "ACTIVE", DESTINATION),
                        OTHER_ID));
    }

    @Test
    void rejectsANullEndpointOrAnAnswerWithoutAList() {
        assertThatThrownBy(() -> DeliveryViewValidator.validate(new DeliveryEndpointList(
                        null, Arrays.asList(view(ID, PROJECT, "N", 1L, "ACTIVE", DESTINATION), null))))
                .hasMessage("endpoints[1] is null");
        assertThatThrownBy(() -> DeliveryViewValidator.validate(new DeliveryEndpointList(null, null)))
                .hasMessage("the answer has no endpoints list");
        assertThatThrownBy(() -> DeliveryViewValidator.validate(null)).hasMessage("the answer has no body");
    }

    private static Arguments invalid(String message, DeliveryEndpointView view, String offendingValue) {
        return Arguments.of(message, view, offendingValue);
    }

    private static DeliveryEndpointView view(
            String endpointId, String projectId, String name, Long configVersion, String status, String destination) {
        return new DeliveryEndpointView(endpointId, projectId, name, configVersion, status, destination, null);
    }
}
