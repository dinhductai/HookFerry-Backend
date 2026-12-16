package io.github.dinhductai.hookferry.delivery.dispatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.dinhductai.hookferry.delivery.dispatch.DestinationGuard.DestinationBlockedException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The resolver the HTTP client takes every address from, with DNS answers the test chooses. */
class DestinationGuardTest {

    private final List<String> asked = new ArrayList<>();

    @Test
    void returnsEveryAddressOfAPublicHost() throws UnknownHostException {
        DestinationGuard guard = guard(false, "8.8.8.8", "2001:4860:4860::8888");

        assertThat(guard.resolve("hooks.example.com"))
                .containsExactly(address("8.8.8.8"), address("2001:4860:4860::8888"));
        assertThat(asked).containsExactly("hooks.example.com");
    }

    @Test
    void refusesTheWholeHostWhenAnyOneAddressIsPrivate() {
        DestinationGuard guard = guard(false, "8.8.8.8", "10.0.0.5");

        assertThatThrownBy(() -> guard.resolve("mixed.example.com"))
                .isInstanceOf(DestinationBlockedException.class)
                .hasMessageNotContaining("mixed.example.com")
                .hasMessageNotContaining("10.0.0.5");
    }

    @Test
    void allowsAPrivateAddressOnlyWithTheSetting() throws UnknownHostException {
        assertThatThrownBy(() -> guard(false, "172.18.0.3").resolve("test-destination"))
                .isInstanceOf(DestinationBlockedException.class);

        assertThat(guard(true, "172.18.0.3").resolve("test-destination")).containsExactly(address("172.18.0.3"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"169.254.169.254", "fd00:ec2::254", "0.0.0.0", "224.0.0.251", "192.0.2.1"})
    void refusesABlockedAddressEvenWithTheSetting(String literal) {
        assertThatThrownBy(() -> guard(true, literal).resolve("metadata.example.com"))
                .isInstanceOf(DestinationBlockedException.class);
    }

    @Test
    void checksIpLiteralsTooWithoutTheirBrackets() {
        DestinationGuard system = new DestinationGuard(false);

        assertThatThrownBy(() -> system.resolve("127.0.0.1")).isInstanceOf(DestinationBlockedException.class);
        assertThatThrownBy(() -> system.resolve("[::1]")).isInstanceOf(DestinationBlockedException.class);
        // Shorthand IPv4 forms the JDK parses as literals, without asking DNS.
        assertThatThrownBy(() -> system.resolve("127.1")).isInstanceOf(DestinationBlockedException.class);
        assertThatThrownBy(() -> system.resolve("2130706433")).isInstanceOf(DestinationBlockedException.class);
    }

    @Test
    void checksTheAnswerOfEveryLookupSoAHostThatTurnsPrivateIsRefusedNextTime() throws UnknownHostException {
        List<String> answers = new ArrayList<>(List.of("93.184.215.14", "127.0.0.1"));
        DestinationGuard guard =
                new DestinationGuard(false, host -> new InetAddress[] {address(answers.removeFirst())});

        assertThat(guard.resolve("rebinding.example.com")).containsExactly(address("93.184.215.14"));
        assertThatThrownBy(() -> guard.resolve("rebinding.example.com"))
                .isInstanceOf(DestinationBlockedException.class);
    }

    @Test
    void reportsAHostWithoutAnAddressWithoutNamingIt() {
        DestinationGuard none = new DestinationGuard(false, host -> new InetAddress[0]);
        DestinationGuard unknown = new DestinationGuard(false, host -> {
            throw new UnknownHostException(host + ": Name or service not known");
        });

        for (DestinationGuard guard : List.of(none, unknown)) {
            assertThatThrownBy(() -> guard.resolve("missing.example.com"))
                    .isExactlyInstanceOf(UnknownHostException.class)
                    .hasMessageNotContaining("missing.example.com");
        }
    }

    @Test
    void givesTheClientResolvedSocketAddressesOnly() throws UnknownHostException {
        List<InetSocketAddress> endpoints = guard(false, "8.8.8.8", "1.1.1.1").resolve("hooks.example.com", 8443);

        assertThat(endpoints).allSatisfy(endpoint -> {
            assertThat(endpoint.isUnresolved()).isFalse();
            assertThat(endpoint.getPort()).isEqualTo(8443);
        });
        assertThat(endpoints)
                .extracting(InetSocketAddress::getAddress)
                .containsExactly(address("8.8.8.8"), address("1.1.1.1"));
    }

    @Test
    void neverLooksUpACanonicalName() {
        DestinationGuard guard = guard(false, "8.8.8.8");

        assertThat(guard.resolveCanonicalHostname("hooks.example.com")).isEqualTo("hooks.example.com");
        assertThat(asked).isEmpty();
    }

    private DestinationGuard guard(boolean allowPrivate, String... answer) {
        return new DestinationGuard(allowPrivate, host -> {
            asked.add(host);
            InetAddress[] addresses = new InetAddress[answer.length];
            for (int i = 0; i < answer.length; i++) {
                addresses[i] = address(answer[i]);
            }
            return addresses;
        });
    }

    private static InetAddress address(String literal) throws UnknownHostException {
        return InetAddress.getByName(literal);
    }
}
