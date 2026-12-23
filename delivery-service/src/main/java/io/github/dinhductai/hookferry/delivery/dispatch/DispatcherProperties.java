package io.github.dinhductai.hookferry.delivery.dispatch;

import io.github.dinhductai.hookferry.delivery.config.DeliverySettings;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * How the dispatcher sends runs and recovers interrupted ones.
 *
 * @param workers how many runs are sent at the same time, from {@code HOOKFERRY_DELIVERY_WORKERS}, 1 to
 *     {@value #MAX_WORKERS}; each worker holds a database connection only while it claims or records
 * @param pollInterval how long an idle worker waits before it looks for a due run again
 * @param lease how long a claimed run may stay IN_PROGRESS before recovery may take it back, from
 *     {@code HOOKFERRY_DELIVERY_LEASE}
 * @param connectTimeout the longest wait for a connection to a destination
 * @param requestTimeout the deadline of a whole exchange, connecting and reading the response excerpt included, from
 *     {@code HOOKFERRY_DELIVERY_REQUEST_TIMEOUT}
 * @param recoveryInterval the time between two runs of lease recovery
 * @param missingDestinationDelay how long a run waits before Delivery looks again for a destination it lacks
 * @param retryDelays the waits between a run's attempts, in order, from {@code HOOKFERRY_DELIVERY_RETRY_DELAYS}: at
 *     least one, and the last repeats for every later attempt. How many attempts a run gets is its endpoint's setting
 * @param shutdownTimeout how long stopping waits for requests in flight before it cancels them
 * @param allowedHosts if not empty, the only hosts attempts may call, from {@code HOOKFERRY_DELIVERY_ALLOWED_HOSTS};
 *     empty, the default since M1-6, means any host the SSRF guard allows. A listed host must pass the guard too.
 * @param allowPrivateDestinations whether the SSRF guard allows loopback, private, shared and link-local addresses,
 *     from {@code HOOKFERRY_ALLOW_PRIVATE_DESTINATIONS}; {@code false} by default. Metadata, multicast and reserved
 *     addresses stay blocked either way.
 * @param autoStartup whether the workers and recovery start with the service. Tests switch them off and run them where
 *     they need them.
 */
@ConfigurationProperties("hookferry.dispatcher")
public record DispatcherProperties(
        int workers,
        Duration pollInterval,
        Duration lease,
        Duration connectTimeout,
        Duration requestTimeout,
        Duration recoveryInterval,
        Duration missingDestinationDelay,
        List<Duration> retryDelays,
        Duration shutdownTimeout,
        List<String> allowedHosts,
        boolean allowPrivateDestinations,
        boolean autoStartup) {

    static final int MAX_WORKERS = 16;

    /** One less than the most attempts an endpoint can allow. */
    private static final int MAX_RETRY_DELAYS = DeliverySettings.HIGHEST_MAX_ATTEMPTS - 1;

    /**
     * What a claimed run may need on top of its request deadline before its outcome is recorded: waiting for a
     * database connection (2 s), the recording transaction, cancelling the exchange, and pauses of the JVM.
     */
    static final Duration LEASE_MARGIN = Duration.ofSeconds(30);

    private static final Duration MAX_REQUEST_TIMEOUT = Duration.ofMinutes(5);
    private static final Duration MAX_LEASE = Duration.ofHours(1);

    public DispatcherProperties {
        if (workers < 1 || workers > MAX_WORKERS) {
            throw new IllegalStateException(
                    "hookferry.dispatcher.workers (HOOKFERRY_DELIVERY_WORKERS) must be between 1 and " + MAX_WORKERS);
        }
        requireBetween(pollInterval, Duration.ofMillis(10), Duration.ofSeconds(10), "poll-interval");
        requireBetween(requestTimeout, Duration.ofSeconds(1), MAX_REQUEST_TIMEOUT, "request-timeout");
        requireBetween(connectTimeout, Duration.ofMillis(100), requestTimeout, "connect-timeout");
        requireBetween(lease, requestTimeout.plus(LEASE_MARGIN), MAX_LEASE, "lease");
        requireBetween(recoveryInterval, Duration.ofSeconds(1), lease, "recovery-interval");
        requireBetween(
                missingDestinationDelay, Duration.ofSeconds(1), Duration.ofHours(1), "missing-destination-delay");
        retryDelays = retryDelays == null ? List.of() : List.copyOf(retryDelays);
        if (retryDelays.isEmpty()
                || retryDelays.size() > MAX_RETRY_DELAYS
                || retryDelays.stream().anyMatch(delay -> delay.compareTo(Duration.ofMillis(100)) < 0)
                || retryDelays.stream().reduce(Duration.ZERO, Duration::plus).compareTo(RetryPolicy.WINDOW) > 0) {
            throw new IllegalStateException("hookferry.dispatcher.retry-delays (HOOKFERRY_DELIVERY_RETRY_DELAYS) must"
                    + " hold 1 to " + MAX_RETRY_DELAYS + " waits of at least 100ms, together at most 72h");
        }
        requireBetween(shutdownTimeout, Duration.ofSeconds(1), Duration.ofMinutes(1), "shutdown-timeout");
        allowedHosts = allowedHosts == null ? List.of() : List.copyOf(allowedHosts);
    }

    private static void requireBetween(Duration value, Duration min, Duration max, String name) {
        if (value == null || value.compareTo(min) < 0 || value.compareTo(max) > 0) {
            throw new IllegalStateException(
                    "hookferry.dispatcher." + name + " must be between " + min + " and " + max + " (" + value + ")");
        }
    }
}
