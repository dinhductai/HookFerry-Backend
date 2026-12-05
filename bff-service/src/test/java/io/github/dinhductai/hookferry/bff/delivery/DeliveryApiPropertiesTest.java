package io.github.dinhductai.hookferry.bff.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import java.net.URI;
import java.time.Duration;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class DeliveryApiPropertiesTest {

    private static final Duration TWO_SECONDS = Duration.ofSeconds(2);

    @ParameterizedTest
    @CsvSource({
        "http://127.0.0.1:8093, http://127.0.0.1:8093",
        "http://delivery-service:8080/, http://delivery-service:8080",
        "HTTPS://delivery.test, https://delivery.test"
    })
    void keepsOnlyTheSchemeHostAndPort(String url, String origin) {
        DeliveryApiProperties properties = new DeliveryApiProperties(URI.create(url), TWO_SECONDS, TWO_SECONDS);

        assertThat(properties.origin()).isEqualTo(origin);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "delivery-service:8080",
                "/api",
                "ftp://delivery-service",
                "http://delivery-service:8080/api",
                "http://delivery-service:8080?x=1",
                "http://delivery-service:8080#x",
                "http://test-only-user:test-only-password@delivery-service:8080"
            })
    void refusesAUrlThatIsNotAnHttpOrigin(String url) {
        assertThatIllegalStateException()
                .isThrownBy(() -> new DeliveryApiProperties(URI.create(url), TWO_SECONDS, TWO_SECONDS))
                .withMessageContaining("HOOKFERRY_DELIVERY_URL")
                .withMessageNotContaining("test-only-password");
    }

    @ParameterizedTest
    @ValueSource(strings = {"PT0S", "PT-1S"})
    void refusesATimeoutThatIsNotPositive(String timeout) {
        URI url = URI.create("http://127.0.0.1:8093");
        Duration invalid = Duration.parse(timeout);

        assertThatIllegalStateException()
                .isThrownBy(() -> new DeliveryApiProperties(url, invalid, TWO_SECONDS))
                .withMessageContaining("hookferry.delivery.connect-timeout");
        assertThatIllegalStateException()
                .isThrownBy(() -> new DeliveryApiProperties(url, TWO_SECONDS, invalid))
                .withMessageContaining("hookferry.delivery.response-timeout");
    }
}
