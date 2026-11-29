package io.github.dinhductai.hookferry.ingestion.outbox;

/**
 * Why a publish attempt did not dispatch its record, as stored in {@code outbox_message.last_error}. The values are
 * stable and never carry broker text, which can quote names or values. Every one leaves the record PENDING until its
 * next attempt.
 */
enum PublishFailure {

    /** The broker confirmed the message negatively, or its channel closed before a confirm arrived. */
    NACKED,

    /** The broker confirmed the message, but returned it first: no queue is bound for its routing key. */
    RETURNED,

    /** No confirm arrived within {@code hookferry.outbox.confirm-timeout}. The broker may still have the message. */
    TIMEOUT,

    /** No connection to the broker: refused, unreachable, closed, or the login or virtual host refused. */
    CONNECTION_FAILED,

    /** Any other broker error while sending: an I/O error or timeout on the socket, or no channel available. */
    PUBLISH_FAILED,

    /** An error outside the broker client, while building or sending the message: a bug. */
    UNEXPECTED
}
