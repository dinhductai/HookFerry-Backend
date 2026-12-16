package io.github.dinhductai.hookferry.management.admin;

import io.github.dinhductai.hookferry.management.admin.AddressRanges.Kind;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.Collection;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

/**
 * The save-time check of a destination URL: an absolute http or https URL with a host and no user info, at most 2,048
 * characters (M1-5), whose host resolves to no address the SSRF guard refuses (M1-6). If {@code
 * HOOKFERRY_DELIVERY_ALLOWED_HOSTS} lists hosts, the host must also be one of them.
 *
 * <p>A host that does not resolve now is saved: Delivery checks every address again before each attempt, and that
 * check is the one that counts, so a DNS outage never blocks an edit. A refusal never quotes the URL, which may hold
 * credentials in its query, nor an address. The lookup is network I/O: callers run it outside any transaction.
 */
final class Destinations {

    static final int MAX_LENGTH = 2048;
    private static final Set<String> SCHEMES = Set.of("http", "https");
    private static final int MAX_PORT = 65535;

    private final Set<String> allowedHosts;
    private final boolean allowPrivate;
    private final Lookup lookup;

    /**
     * @param allowedHosts exact host names or IP literals, as {@code HOOKFERRY_DELIVERY_ALLOWED_HOSTS} lists them;
     *     empty allows any host
     * @param allowPrivate whether loopback, private, shared and link-local addresses are allowed
     */
    Destinations(Collection<String> allowedHosts, boolean allowPrivate) {
        this(allowedHosts, allowPrivate, InetAddress::getAllByName);
    }

    /** @param lookup where addresses come from: the system resolver, or a test's own answers */
    Destinations(Collection<String> allowedHosts, boolean allowPrivate, Lookup lookup) {
        this.allowedHosts = allowedHosts.stream()
                .map(String::strip)
                .filter(host -> !host.isEmpty())
                .map(host -> host.toLowerCase(Locale.ROOT))
                .collect(Collectors.toUnmodifiableSet());
        this.allowPrivate = allowPrivate;
        this.lookup = lookup;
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
        if (!allowedHosts.isEmpty() && !allowedHosts.contains(uri.getHost().toLowerCase(Locale.ROOT))) {
            throw RequestRefusedException.invalid(
                    "This installation does not allow deliveries to that host (HOOKFERRY_DELIVERY_ALLOWED_HOSTS).");
        }
        requireAllowedAddresses(uri.getHost());
        return destinationUrl;
    }

    private void requireAllowedAddresses(String host) {
        InetAddress[] addresses;
        try {
            addresses = lookup.addressesOf(unbracketed(host));
        } catch (UnknownHostException e) {
            return;
        }
        if (addresses == null) {
            return;
        }
        for (InetAddress address : addresses) {
            Kind kind = AddressRanges.classify(address);
            if (kind == Kind.BLOCKED) {
                throw RequestRefusedException.invalid("The destination's host resolves to an address that deliveries"
                        + " may never reach, such as a cloud metadata, multicast or reserved address.");
            }
            if (kind == Kind.PRIVATE && !allowPrivate) {
                throw RequestRefusedException.invalid("The destination's host resolves to a loopback, private or"
                        + " link-local address, which this installation does not allow"
                        + " (HOOKFERRY_ALLOW_PRIVATE_DESTINATIONS).");
            }
        }
    }

    private static String unbracketed(String host) {
        return host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
    }

    /** Where addresses come from. */
    @FunctionalInterface
    interface Lookup {
        InetAddress @Nullable [] addressesOf(String host) throws UnknownHostException;
    }
}
