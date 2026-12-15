package io.github.dinhductai.hookferry.management.admin;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Collection;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

/**
 * The save-time check of a destination URL (M1-5): an absolute http or https URL with a host and no user info, at
 * most 2,048 characters, to a host on the skeleton's allow-list. Delivery checks the same rules again before every
 * attempt; M1-6 replaces the allow-list with the SSRF guard. A refusal never quotes the URL, which may hold
 * credentials in its query.
 */
final class Destinations {

    static final int MAX_LENGTH = 2048;
    private static final Set<String> SCHEMES = Set.of("http", "https");
    private static final int MAX_PORT = 65535;

    private final Set<String> allowedHosts;

    /** @param allowedHosts exact host names or IP literals, as {@code HOOKFERRY_DELIVERY_ALLOWED_HOSTS} lists them */
    Destinations(Collection<String> allowedHosts) {
        this.allowedHosts = allowedHosts.stream()
                .map(String::strip)
                .filter(host -> !host.isEmpty())
                .map(host -> host.toLowerCase(Locale.ROOT))
                .collect(Collectors.toUnmodifiableSet());
    }

    /**
     * The destination, unchanged.
     *
     * @throws RequestRefusedException 400 if it breaks a rule, saying which
     */
    String require(@Nullable String destinationUrl) {
        if (destinationUrl == null || destinationUrl.isBlank()) {
            throw RequestRefusedException.invalid("A destination URL is required.");
        }
        if (destinationUrl.length() > MAX_LENGTH) {
            throw RequestRefusedException.invalid("A destination URL has at most " + MAX_LENGTH + " characters.");
        }
        URI uri;
        try {
            uri = new URI(destinationUrl);
        } catch (URISyntaxException e) {
            throw RequestRefusedException.invalid("The destination is not a valid URL.");
        }
        if (!uri.isAbsolute()
                || uri.isOpaque()
                || !SCHEMES.contains(uri.getScheme().toLowerCase(Locale.ROOT))) {
            throw RequestRefusedException.invalid("The destination must be an http or https URL.");
        }
        if (uri.getRawUserInfo() != null) {
            throw RequestRefusedException.invalid("The destination cannot contain a user name or password.");
        }
        if (uri.getHost() == null || uri.getPort() == 0 || uri.getPort() > MAX_PORT) {
            throw RequestRefusedException.invalid("The destination has no valid host or port.");
        }
        if (!allowedHosts.contains(uri.getHost().toLowerCase(Locale.ROOT))) {
            throw RequestRefusedException.invalid(
                    "This installation does not allow deliveries to that host (HOOKFERRY_DELIVERY_ALLOWED_HOSTS).");
        }
        return destinationUrl;
    }
}
