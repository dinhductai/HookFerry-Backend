package io.github.dinhductai.hookferry.delivery.config;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Management's answer to {@code GET /internal/v1/delivery/endpoints}, as Delivery reads it. Delivery owns this copy of
 * the contract ({@code docs/api/internal-configuration-api.md}) and ignores fields it does not know, so Management can
 * add fields first. Everything is nullable here: {@link DeliveryViewValidator} decides what is missing.
 *
 * @param configurationEpoch Management's database ID (M1-5, TD-18); absent from a Management older than M1-5
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record DeliveryEndpointList(
        @Nullable String configurationEpoch, @Nullable List<@Nullable DeliveryEndpointView> endpoints) {}
