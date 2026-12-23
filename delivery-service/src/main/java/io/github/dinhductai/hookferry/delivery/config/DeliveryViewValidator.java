package io.github.dinhductai.hookferry.delivery.config;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Checks Management's whole answer before any of it is applied: one invalid endpoint rejects the whole list, so the
 * replica never holds part of an answer. That includes a status this version does not know, which keeps the replica
 * at its last state until Delivery is updated (all services ship together).
 *
 * <p>Messages name the position and the field, never the value. The destination URL is only checked for presence
 * here; whether Delivery may call it is decided when it delivers (S8).
 */
final class DeliveryViewValidator {

    /** The canonical 8-4-4-4-12 form; {@link UUID#fromString} alone also accepts shortened forms. */
    private static final Pattern CANONICAL_UUID =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    /** The length of endpoint_replica.name, varchar(100), which PostgreSQL counts in characters. */
    private static final int MAX_NAME_CHARACTERS = 100;

    private DeliveryViewValidator() {}

    /**
     * @return every endpoint of the answer, in its order
     * @throws InvalidConfigurationException if anything in the answer is missing, malformed, unsupported or repeated
     */
    static List<ReplicatedEndpoint> validate(@Nullable DeliveryEndpointList answer) {
        if (answer == null) {
            throw new InvalidConfigurationException("the answer has no body");
        }
        List<@Nullable DeliveryEndpointView> views = answer.endpoints();
        if (views == null) {
            throw new InvalidConfigurationException("the answer has no endpoints list");
        }
        List<ReplicatedEndpoint> endpoints = new ArrayList<>(views.size());
        Set<UUID> endpointIds = new HashSet<>();
        for (int index = 0; index < views.size(); index++) {
            String at = "endpoints[" + index + "]";
            DeliveryEndpointView view = views.get(index);
            if (view == null) {
                throw new InvalidConfigurationException(at + " is null");
            }
            ReplicatedEndpoint endpoint = validate(view, at + ".");
            if (!endpointIds.add(endpoint.endpointId())) {
                throw new InvalidConfigurationException(at + ".endpointId repeats an earlier endpoint");
            }
            endpoints.add(endpoint);
        }
        return endpoints;
    }

    /**
     * Checks a single view, as Management answers {@code GET /internal/v1/delivery/endpoints/{endpointId}}.
     *
     * @throws InvalidConfigurationException if anything in it is missing, malformed or unsupported
     */
    static ReplicatedEndpoint validateOne(@Nullable DeliveryEndpointView view) {
        if (view == null) {
            throw new InvalidConfigurationException("the answer has no body");
        }
        return validate(view, "");
    }

    /**
     * A single view's configuration epoch, or {@code null} if Management sent none.
     *
     * @throws InvalidConfigurationException if it is not a UUID
     */
    static @Nullable UUID epoch(DeliveryEndpointView view) {
        String epoch = view.configurationEpoch();
        return epoch == null ? null : requireUuid(epoch, "configurationEpoch");
    }

    /**
     * The answer's configuration epoch (TD-18), or {@code null} if Management sent none, as one older than M1-5 does.
     *
     * @throws InvalidConfigurationException if it is not a UUID
     */
    static @Nullable UUID epoch(DeliveryEndpointList answer) {
        String epoch = answer.configurationEpoch();
        return epoch == null ? null : requireUuid(epoch, "configurationEpoch");
    }

    private static ReplicatedEndpoint validate(DeliveryEndpointView view, String at) {
        return new ReplicatedEndpoint(
                requireUuid(view.endpointId(), at + "endpointId"),
                requireUuid(view.projectId(), at + "projectId"),
                requireName(view.name(), at + "name"),
                requirePositive(view.configVersion(), at + "configVersion"),
                requireKnown(view.status(), at + "status"),
                requireDestination(view.destinationUrl(), at + "destinationUrl"),
                requireSettings(view, at));
    }

    /** A setting Management did not send, as one older than M2-2 does, gets its default. */
    private static DeliverySettings requireSettings(DeliveryEndpointView view, String at) {
        DeliverySettings defaults = DeliverySettings.DEFAULT;
        return new DeliverySettings(
                inRange(
                        view.maxAttempts(),
                        defaults.maxAttempts(),
                        DeliverySettings.HIGHEST_MAX_ATTEMPTS,
                        at + "maxAttempts"),
                inRange(
                        view.timeoutSeconds(),
                        defaults.timeoutSeconds(),
                        DeliverySettings.LONGEST_TIMEOUT_SECONDS,
                        at + "timeoutSeconds"),
                inRange(
                        view.maxConcurrentAttempts(),
                        defaults.maxConcurrentAttempts(),
                        DeliverySettings.HIGHEST_MAX_CONCURRENT_ATTEMPTS,
                        at + "maxConcurrentAttempts"));
    }

    private static int inRange(@Nullable Integer value, int defaultValue, int highest, String field) {
        if (value == null) {
            return defaultValue;
        }
        if (value < 1 || value > highest) {
            throw new InvalidConfigurationException(field + " is not from 1 to " + highest);
        }
        return value;
    }

    private static UUID requireUuid(@Nullable String value, String field) {
        if (value == null) {
            throw missing(field);
        }
        if (!CANONICAL_UUID.matcher(value).matches()) {
            throw new InvalidConfigurationException(field + " is not a UUID");
        }
        return UUID.fromString(value);
    }

    private static String requireName(@Nullable String value, String field) {
        if (value == null) {
            throw missing(field);
        }
        if (value.codePointCount(0, value.length()) > MAX_NAME_CHARACTERS) {
            throw new InvalidConfigurationException(field + " is longer than " + MAX_NAME_CHARACTERS + " characters");
        }
        return value;
    }

    private static long requirePositive(@Nullable Long value, String field) {
        if (value == null) {
            throw missing(field);
        }
        if (value < 1) {
            throw new InvalidConfigurationException(field + " is not positive");
        }
        return value;
    }

    private static EndpointStatus requireKnown(@Nullable String value, String field) {
        if (value == null) {
            throw missing(field);
        }
        for (EndpointStatus status : EndpointStatus.values()) {
            if (status.name().equals(value)) {
                return status;
            }
        }
        throw new InvalidConfigurationException(field + " is not a supported value");
    }

    private static String requireDestination(@Nullable String value, String field) {
        if (value == null) {
            throw missing(field);
        }
        if (value.isBlank()) {
            throw new InvalidConfigurationException(field + " is blank");
        }
        return value;
    }

    private static InvalidConfigurationException missing(String field) {
        return new InvalidConfigurationException(field + " is missing");
    }
}
