package io.github.dinhductai.hookferry.bff.ingestion;

import io.github.dinhductai.hookferry.bff.discovery.DiscoveryRouting;
import io.github.dinhductai.hookferry.bff.relay.ApiRelay;
import io.github.dinhductai.hookferry.bff.relay.RelayTokens;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

/**
 * The BFF's route to Ingestion's pending-ingestion status (M1-9), GET and HEAD only, for the banner in Operations. It
 * needs a session with the realm role {@code hookferry-admin} (SecurityConfiguration), and the relayed request carries
 * the session's access token ({@link RelayTokens}). Ingestion's URL is fixed here; nothing from the client's path or
 * query is passed on.
 */
@RestController
class IngestionApiController {

    static final String STATUS_PATH = "/api/ingestion/status";

    private final ApiRelay relay;
    private final RelayTokens tokens;

    IngestionApiController(IngestionApiProperties properties, RelayTokens tokens, DiscoveryRouting routing) {
        this.relay = new ApiRelay(
                "Ingestion", properties.origin(), properties.connectTimeout(), properties.responseTimeout(), routing);
        this.tokens = tokens;
    }

    /** Aborts a request still in flight, so shutdown does not wait for Ingestion. */
    @PreDestroy
    void stop() {
        relay.destroy();
    }

    @RequestMapping(
            path = STATUS_PATH,
            method = {RequestMethod.GET, RequestMethod.HEAD})
    void status(HttpServletRequest request, HttpServletResponse response) {
        relay.relay("ingestion-status", STATUS_PATH, tokens.accessToken(request, response), null, request, response);
    }
}
