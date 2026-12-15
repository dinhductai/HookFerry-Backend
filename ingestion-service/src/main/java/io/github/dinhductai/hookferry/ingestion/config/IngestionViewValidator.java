package io.github.dinhductai.hookferry.ingestion.config;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Checks Management's whole answer before any of it is applied: one invalid endpoint rejects the whole list, so the
 * replica never holds part of an answer. That includes a status or source type this version does not know, which keeps
 * the replica at its last state until Ingestion is updated (all services ship together).
 *
 * <p>Messages name the position and the field, never the value.
 */
final class IngestionViewValidator {

    /** The canonical 8-4-4-4-12 form; {@link UUID#fromString} alone also accepts shortened forms. */
    private static final Pattern CANONICAL_UUID =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    /** The contract's encoding of a SHA-256 digest: 64 lowercase hexadecimal characters, so 32 bytes. */
    private static final Pattern SHA256_HEX = Pattern.compile("[0-9a-f]{64}");

    private IngestionViewValidator() {}

    /**
     * @return every endpoint of the answer, in its order
     * @throws InvalidConfigurationException if anything in the answer is missing, malformed, unsupported or repeated
     */
    static List<ReplicatedEndpoint> validate(@Nullable IngestionEndpointList answer) {
        if (answer == null) {
            throw new InvalidConfigurationException("the answer has no body");
        }
        List<@Nullable IngestionEndpointView> views = answer.endpoints();
        if (views == null) {
            throw new InvalidConfigurationException("the answer has no endpoints list");
        }
        List<ReplicatedEndpoint> endpoints = new ArrayList<>(views.size());
        Set<UUID> endpointIds = new HashSet<>();
        Set<String> tokenHashes = new HashSet<>();
        for (int index = 0; index < views.size(); index++) {
            String at = "endpoints[" + index + "]";
            IngestionEndpointView view = views.get(index);
            if (view == null) {
                throw new InvalidConfigurationException(at + " is null");
            }
            ReplicatedEndpoint endpoint = validate(view, at + ".");
            if (!endpointIds.add(endpoint.endpointId())) {
                throw new InvalidConfigurationException(at + ".endpointId repeats an earlier endpoint");
            }
            if (!tokenHashes.add(HexFormat.of().formatHex(endpoint.ingestTokenSha256()))) {
                throw new InvalidConfigurationException(at + ".ingestTokenSha256 repeats an earlier endpoint");
            }
            endpoints.add(endpoint);
        }
        return endpoints;
    }

    /**
     * Checks a single view, as Management answers {@code GET /internal/v1/ingestion/endpoints/{endpointId}}.
     *
     * @throws InvalidConfigurationException if anything in it is missing, malformed or unsupported
     */
    static ReplicatedEndpoint validateOne(@Nullable IngestionEndpointView view) {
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
    static @Nullable UUID epoch(IngestionEndpointView view) {
        String epoch = view.configurationEpoch();
        return epoch == null ? null : requireUuid(epoch, "configurationEpoch");
    }

    /**
     * The answer's configuration epoch (TD-18), or {@code null} if Management sent none, as one older than M1-5 does.
     *
     * @throws InvalidConfigurationException if it is not a UUID
     */
    static @Nullable UUID epoch(IngestionEndpointList answer) {
        String epoch = answer.configurationEpoch();
        return epoch == null ? null : requireUuid(epoch, "configurationEpoch");
    }

    private static ReplicatedEndpoint validate(IngestionEndpointView view, String at) {
        return new ReplicatedEndpoint(
                requireUuid(view.endpointId(), at + "endpointId"),
                requirePositive(view.configVersion(), at + "configVersion"),
                requireKnown(EndpointStatus.class, view.status(), at + "status"),
                requireKnown(SourceType.class, view.sourceType(), at + "sourceType"),
                requireSha256(view.ingestTokenSha256(), at + "ingestTokenSha256"));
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

    private static long requirePositive(@Nullable Long value, String field) {
        if (value == null) {
            throw missing(field);
        }
        if (value < 1) {
            throw new InvalidConfigurationException(field + " is not positive");
        }
        return value;
    }

    private static <E extends Enum<E>> E requireKnown(Class<E> type, @Nullable String value, String field) {
        if (value == null) {
            throw missing(field);
        }
        for (E constant : type.getEnumConstants()) {
            if (constant.name().equals(value)) {
                return constant;
            }
        }
        throw new InvalidConfigurationException(field + " is not a supported value");
    }

    private static byte[] requireSha256(@Nullable String value, String field) {
        if (value == null) {
            throw missing(field);
        }
        if (!SHA256_HEX.matcher(value).matches()) {
            throw new InvalidConfigurationException(field + " is not 64 lowercase hexadecimal characters");
        }
        return HexFormat.of().parseHex(value);
    }

    private static InvalidConfigurationException missing(String field) {
        return new InvalidConfigurationException(field + " is missing");
    }
}
