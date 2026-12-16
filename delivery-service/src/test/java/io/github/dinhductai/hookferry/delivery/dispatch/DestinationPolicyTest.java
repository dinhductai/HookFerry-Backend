package io.github.dinhductai.hookferry.delivery.dispatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.dinhductai.hookferry.delivery.dispatch.DestinationPolicy.Allowed;
import io.github.dinhductai.hookferry.delivery.dispatch.DestinationPolicy.Refused;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class DestinationPolicyTest {

    private final DestinationPolicy policy = new DestinationPolicy(List.of("localhost", "test-destination"));

    @ParameterizedTest
    @ValueSource(
            strings = {
                "http://localhost:8099/hook",
                "https://localhost/hook",
                "HTTP://LOCALHOST:8099/hook",
                "http://LocalHost/",
                "http://localhost",
                "http://test-destination:8080/a/b?token=x&y=1",
                "http://localhost:8099/hook#fragment-never-sent"
            })
    void allowsAnHttpOrHttpsUriOnAListedHostOnAnyPort(String destination) {
        assertThat(policy.check(destination)).isInstanceOf(Allowed.class);
    }

    @Test
    void keepsTheDestinationsOwnPathAndQueryExactly() {
        Allowed allowed = (Allowed) policy.check("http://localhost:8099/hooks/a%20b?token=t%2B1&x=1");

        assertThat(allowed.uri().getRawPath()).isEqualTo("/hooks/a%20b");
        assertThat(allowed.uri().getRawQuery()).isEqualTo("token=t%2B1&x=1");
    }

    @ParameterizedTest
    @CsvSource(
            delimiterString = " -> ",
            value = {
                // Similar names are no match: exact hosts only.
                "http://localhost.example.com/ -> HOST_NOT_ALLOWED",
                "http://example-localhost/ -> HOST_NOT_ALLOWED",
                "http://localhost./ -> HOST_NOT_ALLOWED",
                "http://evil.example/localhost -> HOST_NOT_ALLOWED",
                "http://evil.example/?h=localhost -> HOST_NOT_ALLOWED",
                "http://evil.example/#@localhost -> HOST_NOT_ALLOWED",
                "http://127.0.0.1:8099/ -> HOST_NOT_ALLOWED",
                "http://[::1]:8099/ -> HOST_NOT_ALLOWED",
                "http://0x7f000001/ -> HOST_NOT_ALLOWED",
                "http://xn--localhost-0ma/ -> HOST_NOT_ALLOWED",
                // User information is refused, whichever side names the listed host.
                "http://localhost@evil.example/ -> USER_INFO_NOT_ALLOWED",
                "http://user:secret@localhost/ -> USER_INFO_NOT_ALLOWED",
                "http://evil.example@localhost/ -> USER_INFO_NOT_ALLOWED",
                // An authority that is no server name has no host.
                "http://local%68ost/ -> INVALID_DESTINATION",
                "http://local_host/ -> INVALID_DESTINATION",
                "http://a@b@localhost/ -> INVALID_DESTINATION",
                "http://localhost:0/ -> INVALID_DESTINATION",
                "http://localhost:65536/ -> INVALID_DESTINATION",
                "http:///hook -> INVALID_DESTINATION",
                "http:localhost/hook -> INVALID_DESTINATION",
                "//localhost/hook -> INVALID_DESTINATION",
                "localhost:8099/hook -> UNSUPPORTED_SCHEME",
                "/hook -> INVALID_DESTINATION",
                "http://local host/ -> INVALID_DESTINATION",
                "http://localhost\\@evil.example/ -> INVALID_DESTINATION",
                // Only http and https.
                "ftp://localhost/ -> UNSUPPORTED_SCHEME",
                "file://localhost/etc/passwd -> UNSUPPORTED_SCHEME",
                "ws://localhost/ -> UNSUPPORTED_SCHEME",
                "mailto:someone@localhost -> UNSUPPORTED_SCHEME"
            })
    void refusesEverythingElseWithAFixedReason(String destination, ErrorDetail reason) {
        assertThat(policy.check(destination)).isEqualTo(new Refused(reason));
    }

    @Test
    void matchesAnIpLiteralOnlyWhenItIsListedItself() {
        DestinationPolicy literals = new DestinationPolicy(List.of("127.0.0.1", "[::1]"));

        assertThat(literals.check("http://127.0.0.1:8099/")).isInstanceOf(Allowed.class);
        assertThat(literals.check("http://[::1]:8099/")).isInstanceOf(Allowed.class);
        assertThat(literals.check("http://localhost:8099/")).isEqualTo(new Refused(ErrorDetail.HOST_NOT_ALLOWED));
        assertThat(literals.check("http://[0:0:0:0:0:0:0:1]/")).isEqualTo(new Refused(ErrorDetail.HOST_NOT_ALLOWED));
    }

    @Test
    void ignoresTheCaseAndSurroundingSpacesOfAListedHost() {
        DestinationPolicy listed = new DestinationPolicy(List.of(" Test-Destination "));

        assertThat(listed.check("http://test-destination/")).isInstanceOf(Allowed.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "*.example.com", "*", "localhost:8099", "http://localhost", "localhost/path"})
    void refusesAnAllowListEntryThatIsNoPlainHost(String entry) {
        assertThatThrownBy(() -> new DestinationPolicy(List.of("localhost", entry)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("HOOKFERRY_DELIVERY_ALLOWED_HOSTS");
    }

    @Test
    void allowsAnyHostWithAnEmptyListButStillChecksTheShape() {
        DestinationPolicy anyHost = new DestinationPolicy(List.of());

        assertThat(anyHost.check("https://hooks.example.com/in?x=1")).isInstanceOf(Allowed.class);
        assertThat(anyHost.check("http://127.0.0.1:8099/")).isInstanceOf(Allowed.class);
        assertThat(anyHost.check("ftp://hooks.example.com/")).isEqualTo(new Refused(ErrorDetail.UNSUPPORTED_SCHEME));
        assertThat(anyHost.check("http://user:secret@hooks.example.com/"))
                .isEqualTo(new Refused(ErrorDetail.USER_INFO_NOT_ALLOWED));
    }

    @Test
    void namesNoPartOfAnAllowedUri() {
        assertThat(policy.check("http://localhost/secret-path?token=secret").toString())
                .doesNotContain("secret");
    }
}
