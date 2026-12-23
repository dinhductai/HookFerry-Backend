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
        @Nullable Integer maxAttempts,
        @Nullable Integer timeoutSeconds,
        @Nullable Integer maxConcurrentAttempts,
        @Nullable String configurationEpoch) {

    /** A view without delivery settings, as a Management older than M2-2 sends it. */
    DeliveryEndpointView(
            @Nullable String endpointId,
            @Nullable String projectId,
            @Nullable String name,
            @Nullable Long configVersion,
            @Nullable String status,
            @Nullable String destinationUrl,
            @Nullable String configurationEpoch) {
        this(endpointId, projectId, name, configVersion, status, destinationUrl, null, null, null, configurationEpoch);
    }

    @Override
    public String toString() {
        return "DeliveryEndpointView[endpointId=" + endpointId + ", projectId=" + projectId + ", name=" + name
                + ", configVersion=" + configVersion + ", status=" + status
                + ", destinationUrl=***, maxAttempts=" + maxAttempts + ", timeoutSeconds=" + timeoutSeconds
                + ", maxConcurrentAttempts=" + maxConcurrentAttempts + ", configurationEpoch="
                + configurationEpoch + "]";
    }
}
