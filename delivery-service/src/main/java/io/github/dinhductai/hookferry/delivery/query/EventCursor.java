package io.github.dinhductai.hookferry.delivery.query;

import java.nio.ByteBuffer;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * A position in the event list: the last event of a page, whose older neighbours the next page starts with. Clients
 * see it only as text to send back. It holds nothing the list does not show, so it is not signed.
 *
 * @param receivedAt in whole microseconds, PostgreSQL's precision
 */
record EventCursor(Instant receivedAt, UUID eventId) {

    /** 24 bytes, the received time in microseconds since 1970 and the event ID, in Base64url. */
    private static final Pattern TEXT = Pattern.compile("[A-Za-z0-9_-]{32}");

    static EventCursor after(EventSummary last) {
        return new EventCursor(last.receivedAt(), last.eventId());
    }

    String encode() {
        byte[] bytes = ByteBuffer.allocate(24)
                .putLong(ChronoUnit.MICROS.between(Instant.EPOCH, receivedAt))
                .putLong(eventId.getMostSignificantBits())
                .putLong(eventId.getLeastSignificantBits())
                .array();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** Empty for text {@link #encode} cannot have written; a time before 1970 may be out of PostgreSQL's range. */
    static Optional<EventCursor> decode(String text) {
        if (!TEXT.matcher(text).matches()) {
            return Optional.empty();
        }
        ByteBuffer bytes = ByteBuffer.wrap(Base64.getUrlDecoder().decode(text));
        long micros = bytes.getLong();
        if (micros < 0) {
            return Optional.empty();
        }
        return Optional.of(new EventCursor(
                Instant.EPOCH.plus(micros, ChronoUnit.MICROS), new UUID(bytes.getLong(), bytes.getLong())));
    }
}
