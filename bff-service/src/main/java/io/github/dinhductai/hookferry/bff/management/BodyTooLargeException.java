package io.github.dinhductai.hookferry.bff.management;

/** A request body to relay to Management is over the BFF's limit; answered with 413. */
public final class BodyTooLargeException extends RuntimeException {

    BodyTooLargeException() {
        super("The request body is too large", null, false, false);
    }
}
