package io.github.dinhductai.hookferry.ingestion.config;

import java.net.URI;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Where Management's internal configuration API is, and how long a call may take.
 *
 * @param url Management's base URL, from {@code HOOKFERRY_MANAGEMENT_URL}
 * @param connectTimeout the longest wait for the connection
 * @param readTimeout the longest wait for the whole response, once connected
 */
@ConfigurationProperties("hookferry.management")
public record ManagementClientProperties(URI url, Duration connectTimeout, Duration readTimeout) {

    private static final Set<String> SCHEMES = Set.of("http", "https");

    public ManagementClientProperties {
        if (url == null || !isHttpUrl(url)) {
            throw new IllegalStateException(
                    "hookferry.management.url (HOOKFERRY_MANAGEMENT_URL) must be an absolute http or https URL");
        }
        requirePositive(connectTimeout, "hookferry.management.connect-timeout");
        requirePositive(readTimeout, "hookferry.management.read-timeout");
    }

    private static boolean isHttpUrl(URI url) {
        return url.getScheme() != null
                && SCHEMES.contains(url.getScheme().toLowerCase(Locale.ROOT))
                && url.getHost() != null;
    }

    static void requirePositive(@Nullable Duration duration, String property) {
        if (duration == null || duration.isNegative() || duration.isZero()) {
            throw new IllegalStateException(property + " must be a positive duration, for example 5s");
        }
    }
}
