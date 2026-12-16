package io.github.dinhductai.hookferry.delivery.dispatch;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.dinhductai.hookferry.delivery.dispatch.AddressRanges.Kind;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The SSRF guard's table. Management's save-time check keeps the same table and the same cases: change both together.
 */
class AddressRangesTest {

    @ParameterizedTest
    @CsvSource({
        // AC-15
        "127.0.0.1, PRIVATE",
        "127.255.255.254, PRIVATE",
        "10.0.0.1, PRIVATE",
        "172.16.0.1, PRIVATE",
        "172.31.255.255, PRIVATE",
        "192.168.1.1, PRIVATE",
        "169.254.169.254, BLOCKED",
        "::1, PRIVATE",
        "fc00::1, PRIVATE",
        "fd12:3456::1, PRIVATE",
        // The rest of NFR-13 and the plan's list
        "100.64.0.1, PRIVATE",
        "100.127.255.255, PRIVATE",
        "169.254.1.1, PRIVATE",
        "fe80::1, PRIVATE",
        "fec0::1, PRIVATE",
        "0.0.0.0, BLOCKED",
        "0.1.2.3, BLOCKED",
        "::, BLOCKED",
        "fd00:ec2::254, BLOCKED",
        "224.0.0.1, BLOCKED",
        "239.255.255.250, BLOCKED",
        "ff02::1, BLOCKED",
        "255.255.255.255, BLOCKED",
        "240.0.0.1, BLOCKED",
        "192.0.0.8, BLOCKED",
        "192.0.2.10, BLOCKED",
        "198.18.0.1, BLOCKED",
        "198.19.255.255, BLOCKED",
        "198.51.100.7, BLOCKED",
        "203.0.113.9, BLOCKED",
        "2001:db8::1, BLOCKED",
        "100::1, BLOCKED",
        "2001::1, BLOCKED",
        // Boundaries: the next address outside a range is public
        "172.15.255.255, PUBLIC",
        "172.32.0.0, PUBLIC",
        "100.63.255.255, PUBLIC",
        "100.128.0.0, PUBLIC",
        "11.0.0.0, PUBLIC",
        "9.255.255.255, PUBLIC",
        "192.169.0.0, PUBLIC",
        "198.17.255.255, PUBLIC",
        "198.20.0.0, PUBLIC",
        "223.255.255.255, PUBLIC",
        "fbff:ffff::1, PUBLIC",
        "fe00::1, PUBLIC",
        // Public addresses
        "1.1.1.1, PUBLIC",
        "8.8.8.8, PUBLIC",
        "2606:4700:4700::1111, PUBLIC",
        "2a00:1450:4001::200e, PUBLIC"
    })
    void sortsEachAddressIntoItsKind(String literal, Kind kind) throws UnknownHostException {
        assertThat(AddressRanges.classify(InetAddress.getByName(literal))).isEqualTo(kind);
    }

    @ParameterizedTest
    @CsvSource({
        // IPv4-mapped, NAT64 and 6to4 addresses are judged by the IPv4 address they carry.
        "::ffff:127.0.0.1, PRIVATE",
        "::ffff:169.254.169.254, BLOCKED",
        "::ffff:8.8.8.8, PUBLIC",
        "64:ff9b::a00:1, PRIVATE",
        "64:ff9b::a9fe:a9fe, BLOCKED",
        "64:ff9b::808:808, PUBLIC",
        "64:ff9b:1::c0a8:101, PRIVATE",
        "2002:7f00:1::1, PRIVATE",
        "2002:a9fe:a9fe::1, BLOCKED",
        "2002:808:808::1, PUBLIC",
        // IPv4-compatible (deprecated) addresses are never allowed.
        "::7f00:1, BLOCKED",
        "::808:808, BLOCKED"
    })
    void judgesAnIpv6AddressByTheIpv4AddressInsideIt(String literal, Kind kind) throws UnknownHostException {
        assertThat(AddressRanges.classify(sixteenBytes(literal))).isEqualTo(kind);
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "10.1.2.3", "::1", "fd00::1", "169.254.1.1"})
    void allowsAPrivateAddressOnlyWhenPrivateDestinationsAreAllowed(String literal) throws UnknownHostException {
        InetAddress address = InetAddress.getByName(literal);

        assertThat(AddressRanges.permits(address, false)).isFalse();
        assertThat(AddressRanges.permits(address, true)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"169.254.169.254", "fd00:ec2::254", "0.0.0.0", "224.0.0.1", "ff02::1", "192.0.2.1"})
    void neverAllowsABlockedAddress(String literal) throws UnknownHostException {
        InetAddress address = InetAddress.getByName(literal);

        assertThat(AddressRanges.permits(address, false)).isFalse();
        assertThat(AddressRanges.permits(address, true)).isFalse();
    }

    /** Keeps all 16 bytes: {@link InetAddress#getByName} would turn an IPv4-mapped literal into an IPv4 address. */
    private static InetAddress sixteenBytes(String literal) throws UnknownHostException {
        InetAddress parsed = InetAddress.getByName(literal);
        byte[] bytes = parsed.getAddress();
        if (bytes.length == 4) {
            byte[] mapped = new byte[16];
            mapped[10] = (byte) 0xff;
            mapped[11] = (byte) 0xff;
            System.arraycopy(bytes, 0, mapped, 12, 4);
            bytes = mapped;
        }
        return Inet6Address.getByAddress(null, bytes, -1);
    }
}
