package io.github.dinhductai.hookferry.ingestion.intake;

/** The body is over the configured limit, so the webhook is answered 413 and nothing is stored (FR-13). */
public class PayloadTooLargeException extends RuntimeException {

    private final long limitBytes;
    private final boolean declared;

    PayloadTooLargeException(long limitBytes, boolean declared) {
        super("The body is larger than the limit of " + limitBytes + " bytes");
        this.limitBytes = limitBytes;
        this.declared = declared;
    }

    public long limitBytes() {
        return limitBytes;
    }

    /** Whether Content-Length already said so, before any of the body was read. */
    public boolean isDeclared() {
        return declared;
    }
}
