package io.github.dinhductai.hookferry.management.internalapi;

import io.github.dinhductai.hookferry.management.endpoint.EndpointNotFoundException;
import io.github.dinhductai.hookferry.management.endpoint.EndpointRepository;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Each consumer's view of the endpoints. Lists include disabled and deleted endpoints, so copies can follow them. */
@Service
@Transactional(readOnly = true)
public class EndpointViewService {

    private final EndpointRepository endpoints;

    public EndpointViewService(EndpointRepository endpoints) {
        this.endpoints = endpoints;
    }

    public List<IngestionEndpointView> ingestionViews() {
        return endpoints.findAll().stream().map(IngestionEndpointView::of).toList();
    }

    public IngestionEndpointView ingestionView(UUID endpointId) {
        return endpoints
                .findById(endpointId)
                .map(IngestionEndpointView::of)
                .orElseThrow(() -> new EndpointNotFoundException(endpointId));
    }

    public List<DeliveryEndpointView> deliveryViews() {
        return endpoints.findAll().stream().map(DeliveryEndpointView::of).toList();
    }

    public DeliveryEndpointView deliveryView(UUID endpointId) {
        return endpoints
                .findById(endpointId)
                .map(DeliveryEndpointView::of)
                .orElseThrow(() -> new EndpointNotFoundException(endpointId));
    }
}
