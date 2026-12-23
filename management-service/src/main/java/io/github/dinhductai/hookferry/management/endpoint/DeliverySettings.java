package io.github.dinhductai.hookferry.management.endpoint;

/**
 * How Delivery sends an endpoint's webhooks (FR-24, FR-26, FR-27; M2-2).
 *
 * @param maxAttempts how often a webhook is sent at most, the first time included; 1 means no retry
 * @param timeoutSeconds the deadline of one whole attempt
 * @param maxConcurrentAttempts how many of the endpoint's webhooks are being sent at the same moment at most
 */
public record DeliverySettings(int maxAttempts, int timeoutSeconds, int maxConcurrentAttempts) {

    public static final int HIGHEST_MAX_ATTEMPTS = 20;
    public static final int LONGEST_TIMEOUT_SECONDS = 30;
    public static final int HIGHEST_MAX_CONCURRENT_ATTEMPTS = 16;

    /** Also the columns' defaults, here and in Delivery's replica. */
    public static final DeliverySettings DEFAULT = new DeliverySettings(7, 10, 5);
}
