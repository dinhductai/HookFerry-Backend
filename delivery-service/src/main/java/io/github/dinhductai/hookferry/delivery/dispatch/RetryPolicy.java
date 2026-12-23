package io.github.dinhductai.hookferry.delivery.dispatch;

import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.List;
import java.util.function.DoubleSupplier;

/**
 * What becomes of a run after an attempt (M2-1, ADR 0015): whether trying again can help, and when. It decides only;
 * {@link RunDispatchStore} stores the decision together with the attempt's outcome.
 */
final class RetryPolicy {

    /** Each wait of the schedule varies by up to this share either way, so failed runs do not all return at once. */
    static final double JITTER = 0.1;

    /** FR-24: no attempt starts later than this after the run's first. */
    static final Duration WINDOW = Duration.ofHours(72);

    private static final int MAX_RETRY_AFTER_DIGITS = 9;

    private final List<Duration> delays;
    private final Duration longestDelay;
    private final DoubleSupplier random;

    /**
     * @param delays the waits between attempts, in order, at least one; the last repeats for every later attempt
     * @param random numbers from 0 to 1, for the jitter
     */
    RetryPolicy(List<Duration> delays, DoubleSupplier random) {
        this.delays = List.copyOf(delays);
        this.longestDelay = Collections.max(delays);
        this.random = random;
    }

    /**
     * @param attemptsUsed how many of the run's allowed attempts are used up, this one included; interrupted attempts
     *     do not count
     * @param maxAttempts how many attempts the endpoint allows now
     * @param firstStarted when the run's first attempt started
     * @param now when the attempt ended
     */
    Decision after(AttemptResult result, int attemptsUsed, int maxAttempts, Instant firstStarted, Instant now) {
        if (result.outcome() == AttemptOutcome.SUCCEEDED) {
            return new Decision.Finish("SUCCEEDED");
        }
        if (!isWorthRepeating(result)) {
            return new Decision.Finish("FAILED");
        }
        if (attemptsUsed >= maxAttempts) {
            return new Decision.Finish("EXHAUSTED");
        }
        Duration scheduled = withJitter(delays.get(Math.min(attemptsUsed, delays.size()) - 1));
        Duration asked = retryAfter(result, now);
        Instant next = now.plus(asked.compareTo(scheduled) > 0 ? asked : scheduled);
        return next.isAfter(firstStarted.plus(WINDOW)) ? new Decision.Finish("EXHAUSTED") : new Decision.RetryAt(next);
    }

    /** FR-23: failures that may pass by themselves. An unclassified one counts as such: the attempts are bounded. */
    private static boolean isWorthRepeating(AttemptResult result) {
        return switch (result.outcome()) {
            case HTTP_ERROR -> {
                Integer status = result.statusCode();
                yield status != null && (status == 408 || status == 429 || (status >= 500 && status < 600));
            }
            case TIMEOUT -> true;
            case CONNECTION_ERROR -> result.errorDetail() != ErrorDetail.TLS_CERTIFICATE_INVALID;
            case SUCCEEDED, BLOCKED, INTERRUPTED -> false;
        };
    }

    private Duration withJitter(Duration delay) {
        double factor = 1 - JITTER + 2 * JITTER * random.getAsDouble();
        return Duration.ofMillis(Math.round(delay.toMillis() * factor));
    }

    /**
     * FR-25: the wait a 429 or 503 asks for, as seconds or as an HTTP date, at most the schedule's longest. Zero if it
     * asks for none, or for something unreadable.
     */
    private Duration retryAfter(AttemptResult result, Instant now) {
        Integer status = result.statusCode();
        List<List<String>> headers = result.responseHeaders();
        if (status == null || headers == null || (status != 429 && status != 503)) {
            return Duration.ZERO;
        }
        Duration asked = headers.stream()
                .filter(line -> line.get(0).equalsIgnoreCase("retry-after"))
                .findFirst()
                .map(line -> parse(line.get(1).strip(), now))
                .orElse(Duration.ZERO);
        return asked.compareTo(longestDelay) > 0 ? longestDelay : asked;
    }

    private Duration parse(String value, Instant now) {
        if (!value.isEmpty() && value.chars().allMatch(c -> c >= '0' && c <= '9')) {
            return value.length() > MAX_RETRY_AFTER_DIGITS ? longestDelay : Duration.ofSeconds(Long.parseLong(value));
        }
        try {
            return Duration.between(
                    now,
                    ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME)
                            .toInstant());
        } catch (DateTimeParseException e) {
            return Duration.ZERO;
        }
    }

    /** What the run does next. */
    sealed interface Decision {

        /** The run ends with this status. */
        record Finish(String status) implements Decision {}

        /** The run is queued again, due at this time. */
        record RetryAt(Instant time) implements Decision {}
    }
}
