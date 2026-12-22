package io.github.dinhductai.hookferry.bff.management;

import io.github.dinhductai.hookferry.bff.discovery.DiscoveryRouting;
import io.github.dinhductai.hookferry.bff.relay.ApiRelay;
import io.github.dinhductai.hookferry.bff.relay.RelayTokens;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import org.jspecify.annotations.Nullable;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

/**
 * The BFF's routes to Management's admin API (M1-5): projects and endpoints, at the same paths as Management's. They
 * need a session and the realm role {@code hookferry-admin}; a change also needs the CSRF token (SecurityConfiguration).
 * Each relayed request carries the session's access token, and the client's {@code If-Match}.
 *
 * <p>The routes are a fixed list, not a proxy: any other path gets 404 and any other method 405, and none reaches
 * Management. Management's URL is built here from the route, never from the path the client sent, and an ID must be
 * letters, digits and hyphens, so nothing in it can change Management's path; whether it is a UUID is still
 * Management's decision. No query string is passed on. A change's body is read whole, up to
 * {@value #MAX_BODY_BYTES} bytes, before anything is sent.
 */
@RestController
class ManagementApiController {

    static final String BASE = "/api/management";
    static final int MAX_BODY_BYTES = 16 * 1024;

    private static final String ID = "{id:[0-9A-Za-z-]+}";

    private final ApiRelay relay;
    private final RelayTokens tokens;

    ManagementApiController(ManagementApiProperties properties, RelayTokens tokens, DiscoveryRouting routing) {
        this.relay = new ApiRelay(
                "Management", properties.origin(), properties.connectTimeout(), properties.responseTimeout(), routing);
        this.tokens = tokens;
    }

    /** Aborts a request still in flight, so shutdown does not wait for Management. */
    @PreDestroy
    void stop() {
        relay.destroy();
    }

    @RequestMapping(
            path = BASE + "/projects",
            method = {RequestMethod.GET, RequestMethod.POST})
    void projects(HttpServletRequest request, HttpServletResponse response) {
        relay("management-projects", BASE + "/projects", request, response);
    }

    @RequestMapping(
            path = BASE + "/projects/" + ID,
            method = {RequestMethod.GET, RequestMethod.PATCH, RequestMethod.DELETE})
    void project(@PathVariable String id, HttpServletRequest request, HttpServletResponse response) {
        relay("management-project", BASE + "/projects/" + id, request, response);
    }

    @RequestMapping(
            path = BASE + "/projects/" + ID + "/endpoints",
            method = {RequestMethod.GET, RequestMethod.POST})
    void projectEndpoints(@PathVariable String id, HttpServletRequest request, HttpServletResponse response) {
        relay("management-project-endpoints", BASE + "/projects/" + id + "/endpoints", request, response);
    }

    @RequestMapping(
            path = BASE + "/endpoints/" + ID,
            method = {RequestMethod.GET, RequestMethod.PATCH, RequestMethod.DELETE})
    void endpoint(@PathVariable String id, HttpServletRequest request, HttpServletResponse response) {
        relay("management-endpoint", BASE + "/endpoints/" + id, request, response);
    }

    @RequestMapping(
            path = BASE + "/endpoints/" + ID + "/{action:disable|enable|rotate-token}",
            method = RequestMethod.POST)
    void endpointAction(
            @PathVariable String id,
            @PathVariable String action,
            HttpServletRequest request,
            HttpServletResponse response) {
        relay("management-endpoint-" + action, BASE + "/endpoints/" + id + "/" + action, request, response);
    }

    private void relay(String route, String path, HttpServletRequest request, HttpServletResponse response) {
        byte[] body = bodyOf(request);
        relay.relay(route, path, tokens.accessToken(request, response), body, request, response);
    }

    /**
     * The body of a POST or PATCH, read whole, or {@code null} for other methods. An empty body is sent as one.
     *
     * @throws BodyTooLargeException over {@value #MAX_BODY_BYTES} bytes
     */
    private static byte @Nullable [] bodyOf(HttpServletRequest request) {
        String method = request.getMethod();
        if (!"POST".equals(method) && !"PATCH".equals(method)) {
            return null;
        }
        if (request.getContentLengthLong() > MAX_BODY_BYTES) {
            throw new BodyTooLargeException();
        }
        try (InputStream in = request.getInputStream()) {
            byte[] body = in.readNBytes(MAX_BODY_BYTES + 1);
            if (body.length > MAX_BODY_BYTES) {
                throw new BodyTooLargeException();
            }
            return body;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
