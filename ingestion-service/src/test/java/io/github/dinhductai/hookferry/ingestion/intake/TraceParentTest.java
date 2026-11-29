package io.github.dinhductai.hookferry.ingestion.intake;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TraceParentTest {

    private static final String VALID = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

    @ParameterizedTest
    @ValueSource(
            strings = {
                VALID,
                "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-00",
                "00-00000000000000000000000000000001-0000000000000001-ff"
            })
    void keepsAValidVersion00Value(String value) {
        assertThat(TraceParent.validOrNull(Collections.enumeration(List.of(value))))
                .isEqualTo(value);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "00-00000000000000000000000000000000-00f067aa0ba902b7-01", // all-zero trace ID
                "00-4bf92f3577b34da6a3ce929d0e0e4736-0000000000000000-01", // all-zero parent ID
                "01-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01", // another version
                "ff-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01", // the forbidden version
                "00-4BF92F3577B34DA6A3CE929D0E0E4736-00F067AA0BA902B7-01", // uppercase
                "00-4bf92f3577b34da6a3ce929d0e0e473-00f067aa0ba902b7-01", // short trace ID
                "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01-extra", // trailing data
                "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01,00-4bf92f3577b34da6a3ce929d0e0e4737"
                        + "-00f067aa0ba902b7-01", // two values on one line
                " 00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01", // padded
                "00_4bf92f3577b34da6a3ce929d0e0e4736_00f067aa0ba902b7_01",
                ""
            })
    void dropsAnInvalidValue(String value) {
        assertThat(TraceParent.validOrNull(Collections.enumeration(List.of(value))))
                .isNull();
    }

    @Test
    void dropsSeveralHeaderLinesEvenWhenEachIsValid() {
        assertThat(TraceParent.validOrNull(Collections.enumeration(List.of(VALID, VALID))))
                .isNull();
    }

    @Test
    void isNullWithoutTheHeader() {
        assertThat(TraceParent.validOrNull(Collections.emptyEnumeration())).isNull();
        assertThat(TraceParent.validOrNull(null)).isNull();
    }
}
