package io.github.dinhductai.hookferry.bff.delivery;

import io.github.dinhductai.hookferry.bff.discovery.DiscoveryRouting;
import io.github.dinhductai.hookferry.bff.relay.ApiRelay;
import io.github.dinhductai.hookferry.bff.relay.RelayTokens;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

/**
 * The BFF's routes to Delivery's query API: the newest events and one event, GET and HEAD only; and since M1-7 the
 * reveal of one event's masked values, POST only. Spring MVC answers any other path with 404 and any other method with
 * 405, and none of them reaches Delivery. Since M1-3 they need a session, and since M1-4 the realm role {@code hookferry-admin}
 * (SecurityConfiguration); each relayed request carries the session's access token, refreshed when it is about to
 * expire ({@link RelayTokens}).
 *
 * <p>Delivery's URL is built here from the route, never from the path the client sent: an encoded or non-canonical
 * spelling that Spring MVC matches, such as {@code /api/delivery/%65vents} or {@code /api;x=y/delivery/events}, still
 * reaches Delivery as {@value #EVENTS_PATH}. The event's ID must be letters, digits and hyphens, as every UUID is, so
 * nothing in it can change Delivery's path: any other segment, such as {@code ..} or an encoded {@code ;}, matches no
 * route. Whether the ID is a UUID is still Delivery's decision. Only the list's query string is passed on, unchanged.
 */
@RestController
class DeliveryApiController {

    static final String EVENTS_PATH = "/api/delivery/events";

    /** The characters RFC 3986 allows in a query string, {@code %} included. */
    private static final Pattern QUERY_CHARACTERS = Pattern.compile("[A-Za-z0-9._~!$&'()*+,;=:@/?%-]*");

    /** A {@code %} that does not start an escape of two hexadecimal digits. */
    private static final Pattern BROKEN_ESCAPE = Pattern.compile("%(?![0-9A-Fa-f]{2})");

    private final ApiRelay relay;
    private final RelayTokens tokens;

    DeliveryApiController(DeliveryApiProperties properties, RelayTokens tokens, DiscoveryRouting routing) {
        this.relay = new ApiRelay(
                "Delivery", properties.origin(), properties.connectTimeout(), properties.responseTimeout(), routing);
        this.tokens = tokens;
    }

    /** Aborts a request still in flight, so shutdown does not wait for Delivery. */
    @PreDestroy
    void stop() {
        relay.destroy();
    }

    @RequestMapping(
            path = EVENTS_PATH,
            method = {RequestMethod.GET, RequestMethod.HEAD})
    void events(HttpServletRequest request, HttpServletResponse response) {
        String pathAndQuery = EVENTS_PATH + queryToPassOn(request.getQueryString());
        relay.relay("delivery-events", pathAndQuery, tokens.accessToken(request, response), null, request, response);
    }

    @RequestMapping(
            path = EVENTS_PATH + "/{eventId:[0-9A-Za-z-]+}",
            method = {RequestMethod.GET, RequestMethod.HEAD})
    void event(@PathVariable String eventId, HttpServletRequest request, HttpServletResponse response) {
        relay.relay(
                "delivery-event",
                EVENTS_PATH + "/" + eventId,
                tokens.accessToken(request, response),
                null,
                request,
                response);
    }

    /**
     * The event's masked values, unmasked (FR-50, M1-7). A POST, so Spring Security checks the CSRF token before it gets
     * here; any body the client sends is not passed on. Delivery logs who revealed which event.
     */
    @RequestMapping(path = EVENTS_PATH + "/{eventId:[0-9A-Za-z-]+}/reveal", method = RequestMethod.POST)
    void reveal(@PathVariable String eventId, HttpServletRequest request, HttpServletResponse response) {
        relay.relay(
                "delivery-reveal",
                EVENTS_PATH + "/" + eventId + "/reveal",
                tokens.accessToken(request, response),
                null,
                request,
                response);
    }

    /**
     * The raw query string, unchanged, if it is percent-encoded as RFC 3986 requires; then it cannot change the URL's
     * meaning when appended to it.
     *
     * @throws InvalidQueryStringException otherwise
     */
    private static String queryToPassOn(@Nullable String query) {
        if (query == null || query.isEmpty()) {
            return "";
        }
        if (!QUERY_CHARACTERS.matcher(query).matches()
                || BROKEN_ESCAPE.matcher(query).find()) {
            throw new InvalidQueryStringException();
        }
        return "?" + query;
    }
}
