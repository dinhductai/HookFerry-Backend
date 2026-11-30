package io.github.dinhductai.hookferry.delivery.dispatch;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Collection;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

/**
 * The skeleton's destination check: an attempt may call only an absolute {@code http} or {@code https} URI without
 * user information, whose host is one of {@code HOOKFERRY_DELIVERY_ALLOWED_HOSTS}. Hosts match exactly, ignoring case:
 * no wildcard, suffix or substring, so {@code localhost.example.com}, {@code 127.0.0.1} and {@code localhost.} are not
 * {@code localhost}. The check runs before any network activity.
 *
 * <p>It compares names, not addresses: a listed name resolves to whatever DNS answers. The full SSRF guard, which
 * checks every resolved address, replaces it in M1-6.
 */
final class DestinationPolicy {

    private static final Set<String> SCHEMES = Set.of("http", "https");
    private static final int MAX_PORT = 65_535;

    private final Set<String> allowedHosts;

    /**
     * @param allowedHosts host names or IP literals, IPv6 in brackets; never a wildcard, port, path or user
     * @throws IllegalStateException if the list is empty or an entry is not a plain host
     */
    DestinationPolicy(Collection<String> allowedHosts) {
        if (allowedHosts.isEmpty()) {
            throw new IllegalStateException(
                    "hookferry.dispatcher.allowed-hosts (HOOKFERRY_DELIVERY_ALLOWED_HOSTS) names no host");
        }
        this.allowedHosts =
                allowedHosts.stream().map(DestinationPolicy::requirePlainHost).collect(Collectors.toUnmodifiableSet());
    }

    /** Whether an attempt may call the destination, without touching the network. Never logs the URL. */
    Verdict check(String destinationUrl) {
        URI uri;
        try {
            uri = new URI(destinationUrl);
        } catch (URISyntaxException e) {
            return new Refused(ErrorDetail.INVALID_DESTINATION);
        }
        if (!uri.isAbsolute()) {
            return new Refused(ErrorDetail.INVALID_DESTINATION);
        }
        if (!SCHEMES.contains(uri.getScheme().toLowerCase(Locale.ROOT))) {
            return new Refused(ErrorDetail.UNSUPPORTED_SCHEME);
        }
        // An opaque URI, such as http:localhost/hook, has no authority at all.
        if (uri.isOpaque()) {
            return new Refused(ErrorDetail.INVALID_DESTINATION);
        }
        if (uri.getRawUserInfo() != null) {
            return new Refused(ErrorDetail.USER_INFO_NOT_ALLOWED);
        }
        // No host means the authority is not a server name, such as one with "_" or "%", or a second "@".
        if (uri.getHost() == null || uri.getPort() == 0 || uri.getPort() > MAX_PORT) {
            return new Refused(ErrorDetail.INVALID_DESTINATION);
        }
        if (!allowedHosts.contains(normalise(uri.getHost()))) {
            return new Refused(ErrorDetail.HOST_NOT_ALLOWED);
        }
        return new Allowed(uri);
    }

    private static String requirePlainHost(@Nullable String entry) {
        String host = entry == null ? null : entry.strip();
        if (host == null || host.isEmpty()) {
            throw invalidEntry();
        }
        try {
            URI probe = new URI("http://" + host + "/");
            boolean plain = probe.getHost() != null
                    && probe.getHost().equalsIgnoreCase(host)
                    && probe.getPort() == -1
                    && probe.getRawUserInfo() == null
                    && "/".equals(probe.getRawPath())
                    && probe.getRawQuery() == null
                    && probe.getRawFragment() == null;
            if (!plain) {
                throw invalidEntry();
            }
            return normalise(probe.getHost());
        } catch (URISyntaxException e) {
            throw invalidEntry();
        }
    }

    private static IllegalStateException invalidEntry() {
        return new IllegalStateException("hookferry.dispatcher.allowed-hosts (HOOKFERRY_DELIVERY_ALLOWED_HOSTS) holds"
                + " an entry that is not a plain host name or IP literal; wildcards, ports and paths are not allowed");
    }

    private static String normalise(String host) {
        return host.toLowerCase(Locale.ROOT);
    }

    /** The outcome of {@link #check}. */
    sealed interface Verdict permits Allowed, Refused {}

    /** The attempt may call this URI: the destination exactly as configured, its own path and query included. */
    record Allowed(URI uri) implements Verdict {

        /** Names no part of the URI: its path and query may hold credentials. */
        @Override
        public String toString() {
            return "Allowed[]";
        }
    }

    /** The attempt is refused before any network activity. */
    record Refused(ErrorDetail reason) implements Verdict {}
}
