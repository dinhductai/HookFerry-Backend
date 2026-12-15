package io.github.dinhductai.hookferry.delivery.config;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.jspecify.annotations.Nullable;

/**
 * One endpoint in {@link DeliveryEndpointList}, unchecked. Identifiers and the status stay strings, so that a bad value
 * reaches {@link DeliveryViewValidator} as data rather than as a parser exception that quotes it.
 *
 * @param destinationUrl where events are delivered; it may hold credentials, so it is never logged
 *
 * <p>{@code configurationEpoch} is Management's database ID (M1-5, TD-18), read only from a single view: a list
 * carries its own.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record DeliveryEndpointView(
        @Nullable String endpointId,
        @Nullable String projectId,
        @Nullable String name,
        @Nullable Long configVersion,
        @Nullable String status,
        @Nullable String destinationUrl,
        @Nullable String configurationEpoch) {

    @Override
    public String toString() {
        return "DeliveryEndpointView[endpointId=" + endpointId + ", projectId=" + projectId + ", name=" + name
                + ", configVersion=" + configVersion + ", status=" + status
                + ", destinationUrl=***, configurationEpoch="
                + configurationEpoch + "]";
    }
}
