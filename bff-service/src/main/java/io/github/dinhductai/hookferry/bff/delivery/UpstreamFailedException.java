package io.github.dinhductai.hookferry.bff.delivery;

/** Delivery sent no status line: it could not be reached, or did not answer in time. Answered with 502 or 504. */
public final class UpstreamFailedException extends RuntimeException {

    /** What went wrong, for the answer's status and type. */
    public enum Failure {
        /** No connection, or the connection failed before a status line arrived: 502. */
        UNAVAILABLE,
        /** The connection or the status line took longer than its timeout: 504. */
        TIMEOUT
    }

    private final Failure failure;

    UpstreamFailedException(Failure failure) {
        // A fixed message, no cause and no stack trace: the relay has logged the failure, and its cause can quote
        // Delivery's address.
        super("Delivery sent no answer: " + failure, null, false, false);
        this.failure = failure;
    }

    public Failure failure() {
        return failure;
    }
}
