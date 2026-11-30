package io.github.dinhductai.hookferry.delivery.query;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/**
 * The newest events, newest first, the event ID breaking a tie. An object rather than a bare array, so a cursor can be
 * added later without breaking clients.
 */
@Schema(description = "The newest events, newest first, the event ID breaking a tie; empty when none is stored")
public record EventList(List<EventSummary> events) {}
