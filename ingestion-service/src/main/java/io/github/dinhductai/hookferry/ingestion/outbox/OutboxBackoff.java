package io.github.dinhductai.hookferry.ingestion.outbox;

import java.time.Duration;

/**
 * When a record may be published again: 1 s after its first attempt, doubling with each attempt, at most 60 s. A record
 * is retried for as long as it takes; nothing gives up on it.
 */
final class OutboxBackoff {

    static final Duration FIRST_DELAY = Duration.ofSeconds(1);
    static final Duration MAX_DELAY = Duration.ofSeconds(60);

    /** 2^6 s = 64 s is already past the cap, so the doubling stops there and can never overflow. */
    private static final int CAPPED_EXPONENT = 6;

    private OutboxBackoff() {}

    /**
     * @param attempt the attempt being started, counted from 1
     * @return the time from its start to the record's next attempt
     */
    static Duration delayAfter(int attempt) {
        if (attempt < 1) {
            throw new IllegalArgumentException("Attempts are counted from 1");
        }
        Duration delay = FIRST_DELAY.multipliedBy(1L << Math.min(attempt - 1, CAPPED_EXPONENT));
        return delay.compareTo(MAX_DELAY) > 0 ? MAX_DELAY : delay;
    }

    /**
     * The number of the next attempt. It stops at {@link Integer#MAX_VALUE}, about 4,000 years of attempts a minute
     * apart, instead of overflowing.
     */
    static int nextAttempt(int attemptsSoFar) {
        return attemptsSoFar == Integer.MAX_VALUE ? Integer.MAX_VALUE : attemptsSoFar + 1;
    }
}
