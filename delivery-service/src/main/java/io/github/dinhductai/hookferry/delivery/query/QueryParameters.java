package io.github.dinhductai.hookferry.delivery.query;

import io.github.dinhductai.hookferry.delivery.query.InvalidQueryParameterException.Parameter;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/** Strict parsing of the query API's parameters: canonical forms only, anything else a 400. */
final class QueryParameters {

    static final int DEFAULT_LIMIT = 50;
    static final int MAX_LIMIT = 200;

    /** A whole number without sign, spaces or leading zeros. */
    private static final Pattern LIMIT = Pattern.compile("[1-9][0-9]{0,2}");

    /**
     * The canonical 8-4-4-4-12 form, in either case. {@link UUID#fromString} alone also accepts short groups such as
     * {@code 1-1-1-1-1}.
     */
    private static final Pattern UUID_TEXT =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private QueryParameters() {}

    /**
     * @param limit the parameter as Spring MVC gives it: {@code null} when absent, empty when sent empty, and the values
     *     joined with commas when sent more than once
     */
    static int limit(@Nullable String limit) {
        if (limit == null) {
            return DEFAULT_LIMIT;
        }
        if (!LIMIT.matcher(limit).matches() || Integer.parseInt(limit) > MAX_LIMIT) {
            throw new InvalidQueryParameterException(Parameter.LIMIT);
        }
        return Integer.parseInt(limit);
    }

    /** @param before the parameter as Spring MVC gives it, like {@link #limit}'s; {@code null} for the first page */
    static @Nullable EventCursor before(@Nullable String before) {
        if (before == null) {
            return null;
        }
        return EventCursor.decode(before).orElseThrow(() -> new InvalidQueryParameterException(Parameter.BEFORE));
    }

    static UUID eventId(String eventId) {
        if (!UUID_TEXT.matcher(eventId).matches()) {
            throw new InvalidQueryParameterException(Parameter.EVENT_ID);
        }
        return UUID.fromString(eventId);
    }
}
