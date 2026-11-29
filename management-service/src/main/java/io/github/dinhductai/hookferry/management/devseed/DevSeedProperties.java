package io.github.dinhductai.hookferry.management.devseed;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The development seed, from {@code HOOKFERRY_DEV_SEED_*}. {@link DevSeeder} checks the values itself rather than
 * through Bean Validation, whose startup error would print the rejected value, the token included.
 *
 * @param enabled seeds the development endpoint at startup; off unless set
 * @param token the development endpoint's ingest token
 * @param destination where the development endpoint delivers
 */
@ConfigurationProperties("hookferry.dev-seed")
public record DevSeedProperties(
        boolean enabled, @Nullable String token, @Nullable String destination) {

    @Override
    public String toString() {
        return "DevSeedProperties[enabled=" + enabled + ", token=***, destination=***]";
    }
}
