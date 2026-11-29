package io.github.dinhductai.hookferry.ingestion.intake;

import io.github.dinhductai.hookferry.ingestion.correlation.CorrelationIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code POST /hooks/{token}}: durable acceptance (FR-12 to FR-15, FR-18).
 *
 * <ol>
 *   <li>Any other method gets 405 before anything else happens.
 *   <li>The token must belong to an ACTIVE endpoint in the local replica, otherwise 404.
 *   <li>The body is read with the size limit, outside any transaction, otherwise 413.
 *   <li>The event and its outbox record commit together; only then is the answer 200 with the event ID.
 * </ol>
 *
 * <p>The body is stored as raw bytes, whatever its content type, and never parsed. Nothing logged names the token,
 * the query string, a header value or the body.
 */
@RestController
class WebhookController {

    private static final Logger log = LoggerFactory.getLogger(WebhookController.class);

    private final WebhookIntake intake;
    private final IntakeProperties limits;
    private final Clock clock;

    WebhookController(WebhookIntake intake, IntakeProperties limits, Clock clock) {
        this.intake = intake;
        this.limits = limits;
        this.clock = clock;
    }

    /**
     * Mapped for every method, so this handler answers each one itself (FR-12 allows only POST). OPTIONS must be
     * listed: Spring MVC answers it with 200 on its own unless a mapping declares it. Tomcat refuses TRACE before
     * Spring MVC sees it.
     */
    @RequestMapping(
            path = "/hooks/{token}",
            method = {
                RequestMethod.POST,
                RequestMethod.GET,
                RequestMethod.HEAD,
                RequestMethod.PUT,
                RequestMethod.PATCH,
                RequestMethod.DELETE,
                RequestMethod.OPTIONS
            })
    ResponseEntity<AcceptedWebhook> receive(@PathVariable String token, HttpServletRequest request)
            throws HttpRequestMethodNotSupportedException {
        if (!HttpMethod.POST.matches(request.getMethod())) {
            throw new HttpRequestMethodNotSupportedException(request.getMethod(), List.of(HttpMethod.POST.name()));
        }
        Instant receivedAt = clock.instant();
        UUID endpointId = intake.activeEndpointFor(token);
        byte[] body = readBody(request, endpointId);
        UUID eventId = intake.accept(new ReceivedWebhook(
                endpointId,
                receivedAt,
                CorrelationIdFilter.chosenFor(request),
                request.getRemoteAddr(),
                request.getQueryString(),
                headersOf(request),
                request.getContentType(),
                body,
                TraceParent.validOrNull(request.getHeaders(TraceParent.HEADER))));
        log.atInfo()
                .addKeyValue("eventId", eventId)
                .addKeyValue("endpointId", endpointId)
                .addKeyValue("bodyBytes", body.length)
                .log("Webhook accepted");
        // The content type is set here, so a provider's Accept header can never turn a stored event into a 406.
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(new AcceptedWebhook(eventId));
    }

    private byte[] readBody(HttpServletRequest request, UUID endpointId) {
        try {
            return BoundedBodyReader.read(
                    request.getInputStream(), request.getContentLengthLong(), limits.maxBodyBytes());
        } catch (PayloadTooLargeException tooLarge) {
            // FR-13 counts rejections per endpoint. Until a stored counter exists (TD-20), this line is the count.
            log.atWarn()
                    .addKeyValue("endpointId", endpointId)
                    .addKeyValue("limitBytes", tooLarge.limitBytes())
                    .addKeyValue("declaredLength", tooLarge.isDeclared())
                    .log("Webhook rejected: body too large");
            throw tooLarge;
        } catch (IOException unreadable) {
            throw new UnreadableBodyException();
        }
    }

    /**
     * Every header line, duplicates kept. Tomcat groups them by name: names in the order each first arrived, each
     * name's values in arrival order.
     */
    private static List<ReceivedHeader> headersOf(HttpServletRequest request) {
        List<ReceivedHeader> headers = new ArrayList<>();
        for (String name : Collections.list(request.getHeaderNames())) {
            for (String value : Collections.list(request.getHeaders(name))) {
                headers.add(new ReceivedHeader(name, value));
            }
        }
        return headers;
    }

    /** The answer to an accepted webhook. */
    record AcceptedWebhook(UUID eventId) {}
}
