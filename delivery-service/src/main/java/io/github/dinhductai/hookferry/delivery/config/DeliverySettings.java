package io.github.dinhductai.hookferry.delivery.config;

/**
 * How an endpoint's webhooks are sent (FR-24, FR-26, FR-27; M2-2), as set in Management.
 *
 * @param maxAttempts how often a webhook is sent at most, the first time included; 1 means no retry
 * @param timeoutSeconds the deadline of one whole attempt
 * @param maxConcurrentAttempts how many of the endpoint's webhooks are being sent at the same moment at most
 */
public record DeliverySettings(int maxAttempts, int timeoutSeconds, int maxConcurrentAttempts) {

    public static final int HIGHEST_MAX_ATTEMPTS = 20;
    public static final int LONGEST_TIMEOUT_SECONDS = 30;
    public static final int HIGHEST_MAX_CONCURRENT_ATTEMPTS = 16;

    /** Management's defaults, used while it does not send the settings. */
    public static final DeliverySettings DEFAULT = new DeliverySettings(7, 10, 5);
}
