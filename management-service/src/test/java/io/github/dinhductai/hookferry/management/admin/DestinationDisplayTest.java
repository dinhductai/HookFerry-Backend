package io.github.dinhductai.hookferry.management.admin;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** What the admin API shows of a saved destination (FR-51, M1-7): never a path or a query. */
class DestinationDisplayTest {

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "https://hooks.example.com/services/T0/B0/test-only-secret | hooks.example.com | https://hooks.example.com/…",
                "http://test-destination:8080/orders?key=test-only-secret | test-destination:8080 | http://test-destination:8080/…",
                "https://Hooks.Example.COM:443/a | hooks.example.com | https://hooks.example.com/…",
                "http://hooks.example.com:80 | hooks.example.com | http://hooks.example.com/",
                "HTTPS://hooks.example.com/ | hooks.example.com | https://hooks.example.com/",
                "https://hooks.example.com?token=test-only-secret | hooks.example.com | https://hooks.example.com/…",
                "https://hooks.example.com/#test-only-secret | hooks.example.com | https://hooks.example.com/…",
                "https://[2001:db8::1]:8443/hook | [2001:db8::1]:8443 | https://[2001:db8::1]:8443/…",
                "https://localhost:443 | localhost | https://localhost/",
                "http://localhost:443/x | localhost:443 | http://localhost:443/…",
            })
    void showsTheHostWithAnyPortThatIsNotTheDefaultAndNeverThePathOrQuery(String url, String host, String display) {
        DestinationDisplay shown = DestinationDisplay.of(url);

        assertThat(shown.host()).isEqualTo(host);
        assertThat(shown.display()).isEqualTo(display);
        assertThat(shown.toString()).doesNotContain("test-only");
    }

    @ParameterizedTest
    @CsvSource({"not a url with spaces", "/relative/path?key=test-only-secret", "mailto:test-only@example.com"})
    void showsNothingOfAValueThatIsNotAnHttpUrl(String stored) {
        assertThat(DestinationDisplay.of(stored)).isEqualTo(new DestinationDisplay("…", "…"));
    }
}
