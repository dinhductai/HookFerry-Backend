package io.github.dinhductai.hookferry.management.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The save-time check of a destination (M1-5, M1-6), with DNS answers the test chooses. */
class DestinationsTest {

    private final List<String> asked = new ArrayList<>();

    @ParameterizedTest
    @ValueSource(
            strings = {
                // AC-15
                "http://127.0.0.1/hook",
                "http://10.1.2.3/hook",
                "http://172.16.5.4/hook",
                "http://192.168.0.10/hook",
                "http://[::1]/hook",
                "http://[fc00::1]/hook",
                "http://[fd12::1]/hook",
                "http://localhost:8080/hook",
                // A shorthand IPv4 form the JDK parses as a literal. (java.net.URI already refuses 127.1 as a host.)
                "http://2130706433/hook"
            })
    void refusesAPrivateDestinationByDefaultWithoutQuotingIt(String destination) {
        Destinations byDefault = new Destinations(List.of(), false);

        assertThatThrownBy(() -> byDefault.require(destination))
                .isInstanceOf(RequestRefusedException.class)
                .hasMessageContaining("HOOKFERRY_ALLOW_PRIVATE_DESTINATIONS")
                .hasMessageNotContaining(destination)
                .hasMessageNotContaining("127.0.0.1");
    }

    @Test
    void allowsAPrivateDestinationWithTheSetting() {
        Destinations allowingPrivate = new Destinations(List.of(), true);

        assertThat(allowingPrivate.require("http://127.0.0.1:8080/hook")).isEqualTo("http://127.0.0.1:8080/hook");
        assertThat(allowingPrivate.require("http://[fd00::5]/hook")).isEqualTo("http://[fd00::5]/hook");
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://169.254.169.254/latest/meta-data", "http://[fd00:ec2::254]/", "http://0.0.0.0/"})
    void neverAllowsAMetadataOrReservedAddress(String destination) {
        for (boolean allowPrivate : List.of(false, true)) {
            assertThatThrownBy(() -> new Destinations(List.of(), allowPrivate).require(destination))
                    .isInstanceOf(RequestRefusedException.class)
                    .hasMessageContaining("may never reach");
        }
    }

    @Test
    void refusesAHostWhoseAnswerHoldsAnyPrivateAddress() {
        Destinations mixed = withAnswer(false, "8.8.8.8", "10.0.0.7");

        assertThatThrownBy(() -> mixed.require("https://hooks.example.com/in"))
                .isInstanceOf(RequestRefusedException.class)
                .hasMessageNotContaining("hooks.example.com")
                .hasMessageNotContaining("10.0.0.7");
        assertThat(asked).containsExactly("hooks.example.com");
    }

    @Test
    void savesAPublicDestinationUnchanged() {
        String destination = "https://hooks.example.com:8443/in?key=test-only-secret";

        assertThat(withAnswer(false, "93.184.215.14").require(destination)).isEqualTo(destination);
    }

    @Test
    void savesAHostThatDoesNotResolveNowBecauseDeliveryChecksAgain() {
        Destinations unresolved = new Destinations(List.of(), false, host -> {
            throw new UnknownHostException(host);
        });

        assertThat(unresolved.require("http://not-yet-in-dns.example/hook"))
                .isEqualTo("http://not-yet-in-dns.example/hook");
    }

    @Test
    void appliesTheAllowListOnlyWhenItNamesHostsAndChecksListedHostsToo() {
        Destinations listed = new Destinations(List.of(" Test-Destination ", "localhost"), false, host -> {
            asked.add(host);
            return new InetAddress[] {address("test-destination".equals(host) ? "93.184.215.14" : "127.0.0.1")};
        });

        assertThat(listed.require("http://test-destination:8080/hook")).isEqualTo("http://test-destination:8080/hook");
        assertThatThrownBy(() -> listed.require("http://other.example/hook"))
                .isInstanceOf(RequestRefusedException.class)
                .hasMessageContaining("HOOKFERRY_DELIVERY_ALLOWED_HOSTS");
        assertThatThrownBy(() -> listed.require("http://localhost/hook"))
                .isInstanceOf(RequestRefusedException.class)
                .hasMessageContaining("HOOKFERRY_ALLOW_PRIVATE_DESTINATIONS");
        assertThat(asked).containsExactly("test-destination", "localhost");
    }

    @Test
    void checksTheShapeBeforeAskingDns() {
        Destinations destinations = withAnswer(false, "8.8.8.8");

        assertThatThrownBy(() -> destinations.require("ftp://hooks.example.com/"))
                .isInstanceOf(RequestRefusedException.class);
        assertThatThrownBy(() -> destinations.require("http://user:secret@hooks.example.com/"))
                .isInstanceOf(RequestRefusedException.class);
        assertThat(asked).isEmpty();
    }

    private Destinations withAnswer(boolean allowPrivate, String... answer) {
        return new Destinations(List.of(), allowPrivate, host -> {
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
