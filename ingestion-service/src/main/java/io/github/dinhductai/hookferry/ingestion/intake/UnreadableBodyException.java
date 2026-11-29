package io.github.dinhductai.hookferry.ingestion.intake;

/** The client stopped sending the body or the connection failed while it was read; nothing was stored. */
public class UnreadableBodyException extends RuntimeException {

    UnreadableBodyException() {
        super("The request body could not be read");
    }
}
