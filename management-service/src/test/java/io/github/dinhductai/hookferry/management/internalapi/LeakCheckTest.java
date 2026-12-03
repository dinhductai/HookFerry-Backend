package io.github.dinhductai.hookferry.management.internalapi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class LeakCheckTest {

    private static final String TOKEN = "test-only-leak-check-token";

    /** The startup line that failed CI run 47167552949 when the check looked for the port 8099. */
    private static final String STARTUP_LINE = "{\"@timestamp\":\"2026-12-03T17:54:11.274809901Z\","
            + "\"log\":{\"level\":\"INFO\",\"logger\":\"io.github.dinhductai.hookferry.management."
            + "ManagementServiceApplication\"},\"message\":\"Started ManagementServiceApplication\"}";

    @Test
    void passesALogLineWhoseTimestampContainsTheOldPortMarker() {
        assertThat(STARTUP_LINE).contains("8099");

        assertThatCode(() -> LeakCheck.assertLeaksNothing(STARTUP_LINE, TOKEN)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {LeakCheck.ACTIVE_DESTINATION, LeakCheck.DELETED_DESTINATION})
    void failsWhenATestDestinationLeaks(String destination) {
        String line = STARTUP_LINE + "\n{\"message\":\"Endpoint stored\",\"destinationUrl\":\"" + destination + "\"}";

        assertThatThrownBy(() -> LeakCheck.assertLeaksNothing(line, TOKEN)).isInstanceOf(AssertionError.class);
    }

    @Test
    void failsWhenANamedSecretLeaks() {
        String line = STARTUP_LINE + "\nAuthorization: Bearer " + TOKEN;

        assertThatThrownBy(() -> LeakCheck.assertLeaksNothing(line, TOKEN)).isInstanceOf(AssertionError.class);
    }
}
