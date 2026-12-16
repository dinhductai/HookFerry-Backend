package io.github.dinhductai.hookferry.management.secrets;

import java.security.SecureRandom;
import java.util.HexFormat;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The installation key (M1-8): 32 random bytes as 64 hexadecimal characters, from {@code HOOKFERRY_INSTALLATION_KEY},
 * the format of every generated secret in {@code deploy/.env} ({@code openssl rand -hex 32}). Management does not
 * start without a valid one ({@code RequiredSecrets} reports a missing one first). No message quotes the value.
 */
@Configuration(proxyBeanMethods = false)
class SecretsConfiguration {

    static final String VARIABLE = "HOOKFERRY_INSTALLATION_KEY";
    private static final String HOW_TO = "Generate one with: openssl rand -hex 32 (see README.md).";

    @Bean
    SecretBox secretBox(@Value("${hookferry.secrets.installation-key:}") String installationKey) {
        return new SecretBox(decode(installationKey), new SecureRandom());
    }

    static byte[] decode(String installationKey) {
        String hex = installationKey.strip();
        if (hex.length() != 64) {
            throw new IllegalStateException(
                    VARIABLE + " must be 64 hexadecimal characters (32 bytes), not " + hex.length() + ". " + HOW_TO);
        }
        try {
            return HexFormat.of().parseHex(hex);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(VARIABLE + " must be 64 hexadecimal characters (32 bytes). " + HOW_TO);
        }
    }
}
