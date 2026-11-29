package io.github.dinhductai.hookferry.ingestion.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class OutboxBackoffTest {

    @Test
    void startsAtOneSecondAndDoublesUpToSixtySeconds() {
        assertThat(IntStream.rangeClosed(1, 9).mapToObj(OutboxBackoff::delayAfter))
                .extracting(Duration::toSeconds)
                .containsExactly(1L, 2L, 4L, 8L, 16L, 32L, 60L, 60L, 60L);
    }

    @ParameterizedTest
    @CsvSource({"7", "63", "64", "1000", "2147483647"})
    void staysAtSixtySecondsForEveryLaterAttempt(int attempt) {
        assertThat(OutboxBackoff.delayAfter(attempt)).isEqualTo(Duration.ofSeconds(60));
    }

    @Test
    void refusesAnAttemptBeforeTheFirst() {
        assertThatThrownBy(() -> OutboxBackoff.delayAfter(0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void countsAttemptsWithoutOverflowing() {
        assertThat(OutboxBackoff.nextAttempt(0)).isEqualTo(1);
        assertThat(OutboxBackoff.nextAttempt(41)).isEqualTo(42);
        assertThat(OutboxBackoff.nextAttempt(Integer.MAX_VALUE - 1)).isEqualTo(Integer.MAX_VALUE);
        assertThat(OutboxBackoff.nextAttempt(Integer.MAX_VALUE)).isEqualTo(Integer.MAX_VALUE);
    }
}
