package io.github.dinhductai.hookferry.delivery.dispatch;

/**
 * How an attempt ended, stored in {@code delivery_attempt.outcome}. Only {@link #SUCCEEDED} makes its run SUCCEEDED;
 * any other recorded outcome makes it FAILED, because S8 makes one attempt per run (retries arrive in M2).
 * {@link #INTERRUPTED} is written only by lease recovery, which queues the run again.
 */
enum AttemptOutcome {
    /** The destination answered with a 2xx status. */
    SUCCEEDED,
    /** The destination answered with any other status, a redirect included; redirects are never followed. */
    HTTP_ERROR,
    /** No connection, or no response status, within its timeout. */
    TIMEOUT,
    /** The connection could not be opened, or failed before a response status arrived. */
    CONNECTION_ERROR,
    /** Refused before any network activity: a destination not allowed, or a request that cannot be sent unchanged. */
    BLOCKED,
    /** The run's lease expired before the attempt was recorded, for example because Delivery stopped mid-request. */
    INTERRUPTED
}
