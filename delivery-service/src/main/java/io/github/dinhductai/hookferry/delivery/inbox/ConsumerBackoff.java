package io.github.dinhductai.hookferry.delivery.inbox;

import java.time.Duration;

/**
 * The pause before a message that could not be stored goes back to the queue: 1 s after the first failure in a row,
 * doubling, at most 30 s. Retries never end; a message is never dead-lettered because storage was unavailable.
 */
final class ConsumerBackoff {

    static final Duration FIRST_DELAY = Duration.ofSeconds(1);
    static final Duration MAX_DELAY = Duration.ofSeconds(30);

    /** 2^5 s = 32 s is already past the cap, so the doubling stops there and can never overflow. */
    private static final int CAPPED_EXPONENT = 5;

    private ConsumerBackoff() {}

    /**
     * @param consecutiveFailures failures in a row so far, this one included, counted from 1
     */
    static Duration delayAfter(int consecutiveFailures) {
        if (consecutiveFailures < 1) {
            throw new IllegalArgumentException("Failures are counted from 1");
        }
        Duration delay = FIRST_DELAY.multipliedBy(1L << Math.min(consecutiveFailures - 1, CAPPED_EXPONENT));
        return delay.compareTo(MAX_DELAY) > 0 ? MAX_DELAY : delay;
    }
}
