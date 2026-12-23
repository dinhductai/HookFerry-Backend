package io.github.dinhductai.hookferry.delivery.dispatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class DispatcherPropertiesTest {

    @Test
    void acceptsTheApprovedDefaults() {
        DispatcherProperties defaults = properties(4, Duration.ofSeconds(60), Duration.ofSeconds(10));

        assertThat(defaults.workers()).isEqualTo(4);
        assertThat(defaults.allowedHosts()).containsExactly("localhost");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1, 17, 100})
    void boundsTheWorkers(int workers) {
        assertThatThrownBy(() -> properties(workers, Duration.ofSeconds(60), Duration.ofSeconds(10)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("HOOKFERRY_DELIVERY_WORKERS");
    }

    @Test
    void acceptsOneToSixteenWorkers() {
        properties(1, Duration.ofSeconds(60), Duration.ofSeconds(10));
        properties(16, Duration.ofSeconds(60), Duration.ofSeconds(10));
    }

    @Test
    void requiresTheLeaseToOutlastTheRequestDeadlineByThirtySeconds() {
        properties(4, Duration.ofSeconds(40), Duration.ofSeconds(10));

        assertThatThrownBy(() -> properties(4, Duration.ofSeconds(39), Duration.ofSeconds(10)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("hookferry.dispatcher.lease");
        assertThatThrownBy(() -> properties(4, Duration.ofSeconds(60), Duration.ofSeconds(31)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("hookferry.dispatcher.lease");
    }

    @Test
    void keepsTheConnectTimeoutWithinTheRequestDeadline() {
        assertThatThrownBy(() -> new DispatcherProperties(
                        4,
                        Duration.ofMillis(250),
                        Duration.ofSeconds(60),
                        Duration.ofSeconds(11),
                        Duration.ofSeconds(10),
                        Duration.ofSeconds(15),
                        Duration.ofSeconds(60),
                        List.of(Duration.ofSeconds(10)),
                        Duration.ofSeconds(15),
                        List.of("localhost"),
                        false,
                        true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("connect-timeout");
    }

    @Test
    void keepsRecoveryMoreFrequentThanTheLease() {
        assertThatThrownBy(() -> new DispatcherProperties(
                        4,
                        Duration.ofMillis(250),
                        Duration.ofSeconds(60),
                        Duration.ofSeconds(5),
                        Duration.ofSeconds(10),
                        Duration.ofSeconds(61),
                        Duration.ofSeconds(60),
                        List.of(Duration.ofSeconds(10)),
                        Duration.ofSeconds(15),
                        List.of("localhost"),
                        false,
                        true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("recovery-interval");
    }

    @Test
    void refusesAMissingDuration() {
        assertThatThrownBy(() -> new DispatcherProperties(
                        4,
                        null,
                        Duration.ofSeconds(60),
                        Duration.ofSeconds(5),
                        Duration.ofSeconds(10),
                        Duration.ofSeconds(15),
                        Duration.ofSeconds(60),
                        List.of(Duration.ofSeconds(10)),
                        Duration.ofSeconds(15),
                        List.of("localhost"),
                        false,
                        true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("poll-interval");
    }

    @Test
    void acceptsAnEmptyAllowListWithPrivateDestinationsOffByDefault() {
        DispatcherProperties anyHost = new DispatcherProperties(
                4,
                Duration.ofMillis(250),
                Duration.ofSeconds(60),
                Duration.ofSeconds(5),
                Duration.ofSeconds(10),
                Duration.ofSeconds(15),
                Duration.ofSeconds(60),
                List.of(Duration.ofSeconds(10)),
                Duration.ofSeconds(15),
                null,
                false,
                true);

        assertThat(anyHost.allowedHosts()).isEmpty();
        assertThat(anyHost.allowPrivateDestinations()).isFalse();
    }

    @Test
    void pausesOneSecondDoublingToThirtyAfterStorageFailures() {
        assertThat(List.of(1, 2, 3, 4, 5, 6, 7, 100).stream()
                        .map(Dispatcher::pauseAfter)
                        .map(Duration::toSeconds)
                        .toList())
                .containsExactly(1L, 2L, 4L, 8L, 16L, 30L, 30L, 30L);
    }

    @Test
    void boundsTheRetryDelays() {
        withRetryDelays(List.of(Duration.ofMillis(100)));
        withRetryDelays(Collections.nCopies(19, Duration.ofHours(3)));

        for (List<Duration> refused : List.of(
                List.<Duration>of(),
                Collections.nCopies(20, Duration.ofSeconds(1)),
                List.of(Duration.ofMillis(99)),
                List.of(Duration.ofHours(72), Duration.ofSeconds(1)))) {
            assertThatThrownBy(() -> withRetryDelays(refused))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("HOOKFERRY_DELIVERY_RETRY_DELAYS");
        }
    }

    private static DispatcherProperties withRetryDelays(List<Duration> retryDelays) {
        return new DispatcherProperties(
                4,
                Duration.ofMillis(250),
                Duration.ofSeconds(60),
                Duration.ofSeconds(5),
                Duration.ofSeconds(10),
                Duration.ofSeconds(15),
                Duration.ofSeconds(60),
                retryDelays,
                Duration.ofSeconds(15),
                List.of("localhost"),
                false,
                true);
    }

    private static DispatcherProperties properties(int workers, Duration lease, Duration requestTimeout) {
        return new DispatcherProperties(
                workers,
                Duration.ofMillis(250),
                lease,
                Duration.ofSeconds(5),
                requestTimeout,
                Duration.ofSeconds(15),
                Duration.ofSeconds(60),
                List.of(Duration.ofSeconds(10)),
                Duration.ofSeconds(15),
                List.of("localhost"),
                false,
                true);
    }
}
