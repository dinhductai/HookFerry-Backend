package io.github.dinhductai.hookferry.delivery.dispatch;

import io.github.dinhductai.hookferry.delivery.dispatch.AddressRanges.Kind;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;
import org.apache.hc.client5.http.DnsResolver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The SSRF guard (M1-6): the HTTP client's only source of addresses. It resolves a destination's host, IP literals
 * included, checks <em>every</em> address against {@link AddressRanges}, and refuses the whole host if any one of them
 * is not allowed, so a DNS answer that mixes a public and a private address cannot reach the private one. The
 * connection then goes to an address from the checked answer and nowhere else, so caching or a DNS change between
 * check and connect cannot move it.
 *
 * <p>It never logs or reports a host name or an address: a refusal logs only the kind of address and the setting.
 */
final class DestinationGuard implements DnsResolver {

    private static final Logger log = LoggerFactory.getLogger(DestinationGuard.class);

    private final boolean allowPrivate;
    private final Lookup lookup;

    /** @param allowPrivate whether loopback, private, shared and link-local addresses are allowed */
    DestinationGuard(boolean allowPrivate) {
        this(allowPrivate, InetAddress::getAllByName);
    }

    /** @param lookup where addresses come from: the system resolver, or a test's own answers */
    DestinationGuard(boolean allowPrivate, Lookup lookup) {
        this.allowPrivate = allowPrivate;
        this.lookup = lookup;
    }

    /**
     * @throws DestinationBlockedException if any address of the host is not allowed
     * @throws UnknownHostException if the host has no address; the message names no host
     */
    @Override
    public InetAddress[] resolve(String host) throws UnknownHostException {
        InetAddress[] found;
        try {
            found = lookup.addressesOf(unbracketed(host));
        } catch (UnknownHostException e) {
            throw new UnknownHostException("The destination's host has no address");
        }
        if (found == null || found.length == 0) {
            throw new UnknownHostException("The destination's host has no address");
        }
        for (InetAddress address : found) {
            Kind kind = AddressRanges.classify(address);
            if (!AddressRanges.permits(address, allowPrivate)) {
                log.atWarn()
                        .addKeyValue("addressKind", kind)
                        .addKeyValue("privateDestinationsAllowed", allowPrivate)
                        .log("Destination refused by the SSRF guard");
                throw new DestinationBlockedException();
            }
        }
        return found.clone();
    }

    /** The checked addresses only: never an unresolved address the socket would look up again by itself. */
    @Override
    public List<InetSocketAddress> resolve(String host, int port) throws UnknownHostException {
        return Arrays.stream(resolve(host))
                .map(address -> new InetSocketAddress(address, port))
                .toList();
    }

    /** No reverse lookup: the client does not need one, and it would be one more DNS query per request. */
    @Override
    public String resolveCanonicalHostname(String host) {
        return host;
    }

    private static String unbracketed(String host) {
        return host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
    }

    /** Where addresses come from. */
    @FunctionalInterface
    interface Lookup {
        InetAddress[] addressesOf(String host) throws UnknownHostException;
    }

    /**
     * An address of the destination's host is not allowed. It is an {@link UnknownHostException} only because a
     * {@link DnsResolver} may throw nothing else; the sender tells the two apart.
     */
    static final class DestinationBlockedException extends UnknownHostException {

        DestinationBlockedException() {
            super("The destination's host has an address the SSRF guard does not allow");
        }
    }
}
