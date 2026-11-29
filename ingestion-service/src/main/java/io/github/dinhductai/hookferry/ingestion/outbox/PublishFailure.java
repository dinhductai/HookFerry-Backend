package io.github.dinhductai.hookferry.ingestion.outbox;

/**
 * Why a publish attempt did not dispatch its record, as stored in {@code outbox_message.last_error}. The values are
 * stable and never carry broker text, which can quote names or values. Every one leaves the record PENDING until its
 * next attempt.
 *
 * <p>Connection and publish errors are told apart by where they happen, not by exception type: Spring AMQP reports a
 * refused connection, a connect timeout and an I/O error while writing with overlapping exception classes.
 */
enum PublishFailure {

    /**
     * The broker confirmed the message negatively, or the channel closed before the confirm arrived, for example
     * because the exchange is missing; Spring then completes the confirm negatively itself.
     */
    NACKED(false),

    /** The broker confirmed the message, but returned it first: no queue is bound for its routing key. */
    RETURNED(false),

    /** No confirm arrived within {@code hookferry.outbox.confirm-timeout}. The broker may still have the message. */
    TIMEOUT(true),

    /**
     * Opening the connection failed, before anything was sent: refused, unreachable, the TCP connect or AMQP handshake
     * timed out, or the login or virtual host was refused.
     */
    CONNECTION_FAILED(true),

    /**
     * The connection was open, but sending failed: opening a channel, switching it to confirms or writing the message,
     * for example on an I/O error, a channel request timeout or a connection the broker just closed.
     */
    PUBLISH_FAILED(true),

    /** Any other error while building or sending the message: a bug. */
    UNEXPECTED(false);

    private final boolean stopsTheRun;

    PublishFailure(boolean stopsTheRun) {
        this.stopsTheRun = stopsTheRun;
    }

    /**
     * Whether the broker looks unavailable, so the rest of the run is not tried: the remaining records stay due for
     * the next run, without an attempt counted. A nack or a return means the broker answered, so the run goes on.
     */
    boolean stopsTheRun() {
        return stopsTheRun;
    }
}
