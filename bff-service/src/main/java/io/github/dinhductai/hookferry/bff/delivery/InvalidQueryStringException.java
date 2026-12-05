package io.github.dinhductai.hookferry.bff.delivery;

/** The list's query string is not percent-encoded as RFC 3986 requires, so it cannot be passed on unchanged: a 400. */
public final class InvalidQueryStringException extends RuntimeException {

    InvalidQueryStringException() {
        // A fixed message: never the query string itself.
        super("The query string is not a valid RFC 3986 query", null, false, false);
    }
}
