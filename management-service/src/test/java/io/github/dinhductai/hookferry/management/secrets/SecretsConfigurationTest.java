package io.github.dinhductai.hookferry.management.secrets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class SecretsConfigurationTest {

    @Test
    void decodesA32ByteKeyInBase64AroundWhitespace() {
        assertThat(SecretsConfiguration.decode(" AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=\n"))
                .hasSize(32)
                .startsWith(0, 1, 2);
    }

    @Test
    void refusesAKeyThatIsNotBase64OrNot32BytesWithoutQuotingIt() {
        assertThatThrownBy(() -> SecretsConfiguration.decode("not base64 at all!"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("HOOKFERRY_INSTALLATION_KEY is not base64")
                .hasMessageNotContaining("not base64 at all!");
        assertThatThrownBy(() -> SecretsConfiguration.decode("c2hvcnQta2V5"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("must decode to 32 bytes, not 9")
                .hasMessageNotContaining("c2hvcnQta2V5");
    }
}
