package io.github.dinhductai.hookferry.delivery.query;

/** No event with a well-formed ID is stored; the answer is a 404 {@code event-not-found}. */
public final class EventNotFoundException extends RuntimeException {

    EventNotFoundException() {
        super("No such event", null, false, false);
    }
}
