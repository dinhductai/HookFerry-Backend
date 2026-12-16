package io.github.dinhductai.hookferry.delivery.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** HOOKFERRY_MASKED_HEADERS (M1-7): header names, compared without case. */
class QueryPropertiesTest {

    @Test
    void keepsNamesInLowerCaseOnceEachAndSkipsEmptyEntries() {
        QueryProperties properties = new QueryProperties(List.of(" X-Shop-Id ", "x-shop-id", "", "X-Customer-Email"));

        assertThat(properties.maskedHeaders()).containsExactly("x-shop-id", "x-customer-email");
        assertThat(properties.maskedHeaderNames()).containsExactlyInAnyOrder("x-shop-id", "x-customer-email");
    }

    @Test
    void masksNothingMoreWhenUnset() {
        assertThat(new QueryProperties(null).maskedHeaders()).isEmpty();
        assertThat(new QueryProperties(List.of()).maskedHeaderNames()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"X Shop", "X-Shop:", "X-Shop;", "Ünicode", "(x)"})
    void refusesAnEntryThatIsNotAHeaderNameWithoutQuotingIt(String entry) {
        assertThatThrownBy(() -> new QueryProperties(Arrays.asList("X-Fine", entry)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("HOOKFERRY_MASKED_HEADERS")
                .hasMessageNotContaining(entry);
    }
}
