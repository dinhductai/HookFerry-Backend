package io.github.dinhductai.hookferry.delivery.query;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class EventCursorTest {

    @Test
    void readsBackWhatItWroteToTheMicrosecond() {
        EventCursor cursor = new EventCursor(
                Instant.parse("2026-11-30T10:00:00.123456Z"), UUID.fromString("5c000000-0000-4000-8000-000000000003"));

        assertThat(EventCursor.decode(cursor.encode())).contains(cursor);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "five",
                "2026-11-30T10:00:00Z",
                "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
                "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
                "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
                "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAA+/",
                // A time before 1970.
                "gAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            })
    void refusesTextItCannotHaveWritten(String text) {
        assertThat(EventCursor.decode(text)).isEmpty();
    }
}
