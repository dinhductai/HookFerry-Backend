package io.github.dinhductai.hookferry.management.secrets;

import java.security.SecureRandom;
import java.util.Base64;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The installation key (M1-8): 32 random bytes in base64, from {@code HOOKFERRY_INSTALLATION_KEY}. Management does not
 * start without a valid one ({@code RequiredSecrets} reports a missing one first). No message quotes the value.
 */
@Configuration(proxyBeanMethods = false)
class SecretsConfiguration {

    static final String VARIABLE = "HOOKFERRY_INSTALLATION_KEY";
    private static final String HOW_TO = "Generate one with: head -c 32 /dev/urandom | base64 (see README.md).";

    @Bean
    SecretBox secretBox(@Value("${hookferry.secrets.installation-key:}") String installationKey) {
        return new SecretBox(decode(installationKey), new SecureRandom());
    }

    static byte[] decode(String installationKey) {
        byte[] key;
        try {
            key = Base64.getDecoder().decode(installationKey.strip());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(VARIABLE + " is not base64. " + HOW_TO);
        }
        if (key.length != 32) {
            throw new IllegalStateException(VARIABLE + " must decode to 32 bytes, not " + key.length + ". " + HOW_TO);
        }
        return key;
    }
}
