package io.github.dinhductai.hookferry.delivery.query;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * One page of events, newest first, the event ID breaking a tie.
 *
 * @param nextCursor the {@code before} of the next page, {@code null} when no older event is stored
 */
@Schema(description = "One page of events, newest first, the event ID breaking a tie; empty when none is stored")
public record EventList(
        List<EventSummary> events,

        @Schema(description = "Send it as before to get the next, older page; null when there is none") @Nullable String nextCursor) {}
