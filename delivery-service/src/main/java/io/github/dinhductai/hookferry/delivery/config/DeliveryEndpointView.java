package io.github.dinhductai.hookferry.delivery.config;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.jspecify.annotations.Nullable;

/**
 * One endpoint in {@link DeliveryEndpointList}, unchecked. Identifiers and the status stay strings, so that a bad value
 * reaches {@link DeliveryViewValidator} as data rather than as a parser exception that quotes it.
 *
 * @param destinationUrl where events are delivered; it may hold credentials, so it is never logged
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record DeliveryEndpointView(
        @Nullable String endpointId,
        @Nullable String projectId,
        @Nullable String name,
        @Nullable Long configVersion,
        @Nullable String status,
        @Nullable String destinationUrl) {

    @Override
    public String toString() {
        return "DeliveryEndpointView[endpointId=" + endpointId + ", projectId=" + projectId + ", name=" + name
                + ", configVersion=" + configVersion + ", status=" + status + ", destinationUrl=***]";
    }
}
