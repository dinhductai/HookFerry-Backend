package io.github.dinhductai.hookferry.management.admin;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Sorts an address into one of three kinds for the save-time SSRF check (M1-6). Delivery keeps the same table for
 * its attempt-time guard, the one that counts; services share no code, so both copies are tested against the same
 * cases.
 *
 * <p>The table is explicit because {@link InetAddress}'s own tests miss ranges such as 100.64.0.0/10 and fc00::/7. An
 * IPv6 address that carries an IPv4 address (IPv4-mapped {@code ::ffff:0:0/96}, NAT64 {@code 64:ff9b::/96} and
 * {@code 64:ff9b:1::/48}, 6to4 {@code 2002::/16}) is judged by the IPv4 address inside it.
 */
final class AddressRanges {

    /** What the guard does with an address. */
    enum Kind {
        /** Any other address: always allowed. */
        PUBLIC,
        /** Loopback, private, shared, unique-local and link-local addresses: allowed only when private is allowed. */
        PRIVATE,
        /** Unspecified, metadata, multicast, broadcast, documentation and reserved addresses: never allowed. */
        BLOCKED
    }

    /** First match wins, so the metadata addresses come before the link-local ranges that hold them. */
    private static final List<Range> IPV4 = List.of(
            range("169.254.169.254", 32, Kind.BLOCKED),
            range("0.0.0.0", 8, Kind.BLOCKED),
            range("192.0.0.0", 24, Kind.BLOCKED),
            range("192.0.2.0", 24, Kind.BLOCKED),
            range("198.18.0.0", 15, Kind.BLOCKED),
            range("198.51.100.0", 24, Kind.BLOCKED),
            range("203.0.113.0", 24, Kind.BLOCKED),
            range("224.0.0.0", 4, Kind.BLOCKED),
            range("240.0.0.0", 4, Kind.BLOCKED),
            range("10.0.0.0", 8, Kind.PRIVATE),
            range("100.64.0.0", 10, Kind.PRIVATE),
            range("127.0.0.0", 8, Kind.PRIVATE),
            range("169.254.0.0", 16, Kind.PRIVATE),
            range("172.16.0.0", 12, Kind.PRIVATE),
            range("192.168.0.0", 16, Kind.PRIVATE));

    private static final List<Range> IPV6 = List.of(
            range("::1", 128, Kind.PRIVATE),
            range("::", 128, Kind.BLOCKED),
            range("fd00:ec2::254", 128, Kind.BLOCKED),
            // IPv4-compatible addresses, deprecated since RFC 4291.
            range("::", 96, Kind.BLOCKED),
            range("100::", 64, Kind.BLOCKED),
            // Teredo carries an obfuscated IPv4 address the table cannot judge.
            range("2001::", 32, Kind.BLOCKED),
            range("2001:db8::", 32, Kind.BLOCKED),
            range("ff00::", 8, Kind.BLOCKED),
            range("fc00::", 7, Kind.PRIVATE),
            range("fe80::", 10, Kind.PRIVATE),
            // Site-local, deprecated since RFC 3879.
            range("fec0::", 10, Kind.PRIVATE));

    private static final Range MAPPED = range("::ffff:0:0", 96, Kind.PUBLIC);
    private static final Range NAT64 = range("64:ff9b::", 96, Kind.PUBLIC);
    private static final Range LOCAL_NAT64 = range("64:ff9b:1::", 48, Kind.PUBLIC);
    private static final Range SIX_TO_FOUR = range("2002::", 16, Kind.PUBLIC);

    private AddressRanges() {}

    static Kind classify(InetAddress address) {
        byte[] bytes = address.getAddress();
        if (bytes.length == 4) {
            return lookUp(IPV4, bytes);
        }
        byte[] embedded = embeddedIpv4(bytes);
        return embedded != null ? lookUp(IPV4, embedded) : lookUp(IPV6, bytes);
    }

    /** Whether the guard lets a connection go to the address. */
    static boolean permits(InetAddress address, boolean allowPrivate) {
        return switch (classify(address)) {
            case PUBLIC -> true;
            case PRIVATE -> allowPrivate;
            case BLOCKED -> false;
        };
    }

    private static byte @Nullable [] embeddedIpv4(byte[] ipv6) {
        if (MAPPED.contains(ipv6) || NAT64.contains(ipv6) || LOCAL_NAT64.contains(ipv6)) {
            return Arrays.copyOfRange(ipv6, 12, 16);
        }
        if (SIX_TO_FOUR.contains(ipv6)) {
            return Arrays.copyOfRange(ipv6, 2, 6);
        }
        return null;
    }

    private static Kind lookUp(List<Range> table, byte[] address) {
        for (Range range : table) {
            if (range.contains(address)) {
                return range.kind();
            }
        }
        return Kind.PUBLIC;
    }

    private static Range range(String network, int prefix, Kind kind) {
        try {
            // Literals only: InetAddress parses them without a DNS lookup. getByName would turn ::ffff:a.b.c.d into
            // an IPv4 address, so IPv6 networks keep their 16 bytes through getByAddress.
            byte[] bytes = InetAddress.getByName(network).getAddress();
            if (network.contains(":") && bytes.length == 4) {
                bytes = mappedBytes(bytes);
            }
            return new Range(bytes, prefix, kind);
        } catch (UnknownHostException e) {
            throw new IllegalStateException("Not an address literal: " + network, e);
        }
    }

    private static byte[] mappedBytes(byte[] ipv4) {
        byte[] mapped = new byte[16];
        mapped[10] = (byte) 0xff;
        mapped[11] = (byte) 0xff;
        System.arraycopy(ipv4, 0, mapped, 12, 4);
        return mapped;
    }

    private record Range(byte[] network, int prefix, Kind kind) {

        boolean contains(byte[] address) {
            if (address.length != network.length) {
                return false;
            }
            int whole = prefix / 8;
            for (int i = 0; i < whole; i++) {
                if (address[i] != network[i]) {
                    return false;
                }
            }
            int rest = prefix % 8;
            if (rest == 0) {
                return true;
            }
            int mask = (0xff << (8 - rest)) & 0xff;
            return (address[whole] & mask) == (network[whole] & mask);
        }
    }
}
