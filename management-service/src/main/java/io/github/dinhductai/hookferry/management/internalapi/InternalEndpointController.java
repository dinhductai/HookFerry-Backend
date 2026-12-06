package io.github.dinhductai.hookferry.management.internalapi;

import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The internal configuration API, for Ingestion and Delivery only: it needs a service-account token with the scope
 * {@code config.read} (M1-4), and the edge never routes {@code /internal/**}. Contract:
 * {@code docs/api/internal-configuration-api.md}.
 */
@RestController
@RequestMapping("/internal/v1")
class InternalEndpointController {

    private final EndpointViewService views;

    InternalEndpointController(EndpointViewService views) {
        this.views = views;
    }

    @GetMapping("/ingestion/endpoints")
    EndpointList<IngestionEndpointView> ingestionEndpoints() {
        return new EndpointList<>(views.ingestionViews());
    }

    @GetMapping("/ingestion/endpoints/{endpointId}")
    IngestionEndpointView ingestionEndpoint(@PathVariable UUID endpointId) {
        return views.ingestionView(endpointId);
    }

    @GetMapping("/delivery/endpoints")
    EndpointList<DeliveryEndpointView> deliveryEndpoints() {
        return new EndpointList<>(views.deliveryViews());
    }

    @GetMapping("/delivery/endpoints/{endpointId}")
    DeliveryEndpointView deliveryEndpoint(@PathVariable UUID endpointId) {
        return views.deliveryView(endpointId);
    }
}
