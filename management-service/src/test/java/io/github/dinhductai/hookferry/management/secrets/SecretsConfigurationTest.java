package io.github.dinhductai.hookferry.management.secrets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class SecretsConfigurationTest {

    private static final String KEY = "000102030405060708090a0b0c0d0e0f101112131415161718191A1B1C1D1E1F";

    @Test
    void decodes64HexadecimalCharactersAroundWhitespace() {
        assertThat(SecretsConfiguration.decode(" " + KEY + "\n"))
                .hasSize(32)
                .startsWith(0, 1, 2)
                .endsWith(31);
    }

    @Test
    void refusesAKeyOfAnotherLengthOrNotHexadecimalWithoutQuotingIt() {
        String notHex = "zz" + KEY.substring(2);
        assertThatThrownBy(() -> SecretsConfiguration.decode(notHex))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("HOOKFERRY_INSTALLATION_KEY must be 64 hexadecimal characters")
                .hasMessageNotContaining(notHex);
        assertThatThrownBy(() -> SecretsConfiguration.decode("abcdef0123"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not 10")
                .hasMessageNotContaining("abcdef0123");
    }
}
