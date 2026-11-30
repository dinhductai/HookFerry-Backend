package io.github.dinhductai.hookferry.delivery.query;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.jspecify.annotations.Nullable;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The query API: stored events with their runs and attempts, for the Operations app. Read only, no authentication
 * until M1-4: the service listens on loopback, and the edge never routes {@code /api/delivery} or the API document
 * (S13). Every answer is {@code Cache-Control: no-store}.
 */
@RestController
@RequestMapping(path = "/api/delivery/events", produces = MediaType.APPLICATION_JSON_VALUE)
@Tag(name = "Events", description = "Stored webhooks with their delivery runs and attempts")
class EventQueryController {

    private final EventQueries queries;

    EventQueryController(EventQueries queries) {
        this.queries = queries;
    }

    @GetMapping
    @Operation(
            summary = "List the newest events",
            description =
                    "Newest first by received time, the event ID breaking a tie, each with its latest run and that"
                            + " run's latest attempt. No headers, query strings or bodies.")
    @ApiResponse(responseCode = "200", description = "The newest events; an empty list when none is stored")
    @ApiResponse(
            responseCode = "400",
            description = "invalid-limit: limit is not a whole number from 1 to 200 without leading zeros, or was sent"
                    + " empty or more than once",
            content =
                    @Content(mediaType = "application/problem+json", schema = @Schema(implementation = Problem.class)))
    @ProblemResponses
    EventList latest(
            @Parameter(
                            description = "How many events, 1 to 200",
                            schema =
                                    @Schema(
                                            type = "integer",
                                            format = "int32",
                                            minimum = "1",
                                            maximum = "200",
                                            defaultValue = "50"))
                    @RequestParam(required = false)
                    @Nullable String limit) {
        return queries.latest(QueryParameters.limit(limit));
    }

    @GetMapping("/{eventId}")
    @Operation(
            summary = "Get one event with every run and attempt",
            description = "Header values and the query string are masked where they may hold a secret: by name, a"
                    + " heuristic that cannot find every secret. The body and response excerpts are not masked.")
    @ApiResponse(responseCode = "200", description = "The event")
    @ApiResponse(
            responseCode = "400",
            description = "invalid-event-id: the event ID is not a UUID in its 8-4-4-4-12 form",
            content =
                    @Content(mediaType = "application/problem+json", schema = @Schema(implementation = Problem.class)))
    @ApiResponse(
            responseCode = "404",
            description = "event-not-found: no event with this ID is stored",
            content =
                    @Content(mediaType = "application/problem+json", schema = @Schema(implementation = Problem.class)))
    @ProblemResponses
    EventDetail detail(
            @Parameter(description = "The event ID", schema = @Schema(type = "string", format = "uuid")) @PathVariable
                    String eventId) {
        return queries.detail(QueryParameters.eventId(eventId)).orElseThrow(EventNotFoundException::new);
    }

    /** The errors both operations can answer with. */
    @Target(ElementType.METHOD)
    @Retention(RetentionPolicy.RUNTIME)
    @ApiResponse(
            responseCode = "500",
            description = "internal-server-error: the request failed; quote its correlationId",
            content =
                    @Content(mediaType = "application/problem+json", schema = @Schema(implementation = Problem.class)))
    @ApiResponse(
            responseCode = "503",
            description = "storage-unavailable: Delivery's database is unavailable",
            content =
                    @Content(mediaType = "application/problem+json", schema = @Schema(implementation = Problem.class)))
    @interface ProblemResponses {}

    /** The Problem Details every error answers with, for the API document only. */
    @Schema(
            name = "Problem",
            description = "RFC 9457 Problem Details",
            requiredProperties = {"type", "title", "status", "instance", "correlationId"})
    record Problem(
            @Schema(example = "urn:hookferry:problem:event-not-found")
            String type,

            String title,
            int status,
            String detail,
            @Schema(example = "/api/delivery/events") String instance,

            @Schema(description = "The request's correlation ID, also in the X-Correlation-ID header")
            String correlationId) {}
}
