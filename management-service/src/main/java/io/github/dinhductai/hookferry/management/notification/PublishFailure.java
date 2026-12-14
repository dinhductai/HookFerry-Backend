package io.github.dinhductai.hookferry.management.notification;

/**
 * Why a publish did not get a positive confirm for a routed message, as stored in {@code change_outbox.last_error}.
 * The values are stable and never carry broker text. Every one keeps the notification for its next attempt.
 */
enum PublishFailure {

    /** The broker confirmed negatively, or the channel closed before the confirm, for example on a missing exchange. */
    NACKED(false),

    /** The broker returned the message: no queue is bound for {@code endpoint.changed} yet. */
    RETURNED(false),

    /** No confirm arrived within the confirm timeout. The broker may still have the message. */
    TIMEOUT(true),

    /** Opening the connection failed, before anything was sent. */
    CONNECTION_FAILED(true),

    /** The connection was open, but opening a channel or sending failed. */
    PUBLISH_FAILED(true),

    /** Any other error while building or sending the message: a bug. */
    UNEXPECTED(false);

    private final boolean stopsTheRun;

    PublishFailure(boolean stopsTheRun) {
        this.stopsTheRun = stopsTheRun;
    }

    /** Whether the broker looks unavailable, so the rest of the run is left for the next one. */
    boolean stopsTheRun() {
        return stopsTheRun;
    }
}
