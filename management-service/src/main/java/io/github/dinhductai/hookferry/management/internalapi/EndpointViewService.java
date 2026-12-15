package io.github.dinhductai.hookferry.management.internalapi;

import io.github.dinhductai.hookferry.management.endpoint.EndpointNotFoundException;
import io.github.dinhductai.hookferry.management.endpoint.EndpointRepository;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Each consumer's view of the endpoints. Lists include disabled and deleted endpoints, so copies can follow them. */
@Service
@Transactional(readOnly = true)
public class EndpointViewService {

    private final EndpointRepository endpoints;
    private final ConfigurationEpoch epoch;

    EndpointViewService(EndpointRepository endpoints, ConfigurationEpoch epoch) {
        this.endpoints = endpoints;
        this.epoch = epoch;
    }

    public EndpointList<IngestionEndpointView> ingestionViews() {
        UUID current = epoch.current();
        return new EndpointList<>(
                current,
                endpoints.findAll().stream()
                        .map(endpoint -> IngestionEndpointView.of(endpoint, current))
                        .toList());
    }

    public IngestionEndpointView ingestionView(UUID endpointId) {
        return endpoints
                .findById(endpointId)
                .map(endpoint -> IngestionEndpointView.of(endpoint, epoch.current()))
                .orElseThrow(() -> new EndpointNotFoundException(endpointId));
    }

    public EndpointList<DeliveryEndpointView> deliveryViews() {
        UUID current = epoch.current();
        return new EndpointList<>(
                current,
                endpoints.findAll().stream()
                        .map(endpoint -> DeliveryEndpointView.of(endpoint, current))
                        .toList());
    }

    public DeliveryEndpointView deliveryView(UUID endpointId) {
        return endpoints
                .findById(endpointId)
                .map(endpoint -> DeliveryEndpointView.of(endpoint, epoch.current()))
                .orElseThrow(() -> new EndpointNotFoundException(endpointId));
    }
}
