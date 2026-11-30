package io.github.dinhductai.hookferry.ingestion.outbox;

import java.time.Duration;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * How the outbox relay works.
 *
 * @param pollInterval the time from the end of one relay run to the start of the next, from
 *     {@code HOOKFERRY_OUTBOX_POLL_INTERVAL}
 * @param batchSize the most records one run publishes, one after the other
 * @param confirmTimeout how long one publish waits for the broker's confirm before it counts as {@code TIMEOUT}. It
 *     does not bound connecting, which {@code spring.rabbitmq.connection-timeout} and the client's handshake timeout
 *     do, nor writing the message to the socket.
 * @param scheduled whether the relay runs on its own thread. Tests switch it off and run each relay run themselves.
 */
@ConfigurationProperties("hookferry.outbox")
public record OutboxProperties(Duration pollInterval, int batchSize, Duration confirmTimeout, boolean scheduled) {

    static final int MAX_BATCH_SIZE = 1000;

    public OutboxProperties {
        requirePositive(pollInterval, "hookferry.outbox.poll-interval (HOOKFERRY_OUTBOX_POLL_INTERVAL)");
        requirePositive(confirmTimeout, "hookferry.outbox.confirm-timeout");
        if (batchSize < 1 || batchSize > MAX_BATCH_SIZE) {
            throw new IllegalStateException("hookferry.outbox.batch-size must be between 1 and " + MAX_BATCH_SIZE);
        }
    }

    private static void requirePositive(@Nullable Duration duration, String property) {
        if (duration == null || duration.isNegative() || duration.isZero()) {
            throw new IllegalStateException(property + " must be a positive duration, for example 500ms");
        }
    }
}
