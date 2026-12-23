package io.github.dinhductai.hookferry.management.admin;

import io.github.dinhductai.hookferry.management.endpoint.DeliverySettings;
import org.jspecify.annotations.Nullable;

/** The delivery settings a request changes; {@code null} leaves one as it is. */
public record DeliveryChange(
        @Nullable Integer maxAttempts,
        @Nullable Integer timeoutSeconds,
        @Nullable Integer maxConcurrentAttempts) {

    /** Every setting stays as it is; for a new endpoint, the defaults. */
    public static final DeliveryChange NONE = new DeliveryChange(null, null, null);

    /**
     * @throws RequestRefusedException 400 if a value is out of its range
     */
    DeliverySettings applyTo(DeliverySettings current) {
        return new DeliverySettings(
                choose("maxAttempts", maxAttempts, current.maxAttempts(), DeliverySettings.HIGHEST_MAX_ATTEMPTS),
                choose(
                        "timeoutSeconds",
                        timeoutSeconds,
                        current.timeoutSeconds(),
                        DeliverySettings.LONGEST_TIMEOUT_SECONDS),
                choose(
                        "maxConcurrentAttempts",
                        maxConcurrentAttempts,
                        current.maxConcurrentAttempts(),
                        DeliverySettings.HIGHEST_MAX_CONCURRENT_ATTEMPTS));
    }

    private static int choose(String field, @Nullable Integer requested, int current, int highest) {
        if (requested == null) {
            return current;
        }
        if (requested < 1 || requested > highest) {
            throw RequestRefusedException.invalid(field + " must be from 1 to " + highest + ".");
        }
        return requested;
    }
}
