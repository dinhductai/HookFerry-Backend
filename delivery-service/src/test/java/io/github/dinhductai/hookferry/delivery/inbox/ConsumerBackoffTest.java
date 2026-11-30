package io.github.dinhductai.hookferry.delivery.inbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ConsumerBackoffTest {

    @Test
    void startsAtOneSecondAndDoublesUpToThirtySeconds() {
        assertThat(IntStream.rangeClosed(1, 8).mapToObj(ConsumerBackoff::delayAfter))
                .extracting(Duration::toSeconds)
                .containsExactly(1L, 2L, 4L, 8L, 16L, 30L, 30L, 30L);
    }

    @ParameterizedTest
    @ValueSource(ints = {6, 7, 32, 33, 1000, Integer.MAX_VALUE})
    void staysAtThirtySecondsForEveryLaterFailure(int consecutiveFailures) {
        assertThat(ConsumerBackoff.delayAfter(consecutiveFailures)).isEqualTo(Duration.ofSeconds(30));
    }

    @Test
    void refusesACountBeforeTheFirstFailure() {
        assertThatThrownBy(() -> ConsumerBackoff.delayAfter(0)).isInstanceOf(IllegalArgumentException.class);
    }
}
