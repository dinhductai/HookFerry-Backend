package io.github.dinhductai.hookferry.management.endpoint;

import java.util.UUID;

/** No endpoint has the requested ID. */
public class EndpointNotFoundException extends RuntimeException {

    public EndpointNotFoundException(UUID endpointId) {
        super("No endpoint " + endpointId);
    }
}
