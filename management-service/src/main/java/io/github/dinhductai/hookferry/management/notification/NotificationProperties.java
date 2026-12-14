package io.github.dinhductai.hookferry.management.notification;

import java.time.Duration;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * How the {@code endpoint.changed} relay works (M1-5).
 *
 * @param pollInterval the time from the end of one relay run to the start of the next
 * @param batchSize the most notifications one run publishes, one after the other
 * @param confirmTimeout how long one publish waits for the broker's confirm
 * @param scheduled whether the relay runs on its own thread. Tests switch it off and run each relay run themselves.
 */
@ConfigurationProperties("hookferry.notifications")
public record NotificationProperties(Duration pollInterval, int batchSize, Duration confirmTimeout, boolean scheduled) {

    static final int MAX_BATCH_SIZE = 1000;

    public NotificationProperties {
        requirePositive(pollInterval, "hookferry.notifications.poll-interval");
        requirePositive(confirmTimeout, "hookferry.notifications.confirm-timeout");
        if (batchSize < 1 || batchSize > MAX_BATCH_SIZE) {
            throw new IllegalStateException(
                    "hookferry.notifications.batch-size must be between 1 and " + MAX_BATCH_SIZE);
        }
    }

    private static void requirePositive(@Nullable Duration duration, String property) {
        if (duration == null || duration.isNegative() || duration.isZero()) {
            throw new IllegalStateException(property + " must be a positive duration, for example 500ms");
        }
    }
}
