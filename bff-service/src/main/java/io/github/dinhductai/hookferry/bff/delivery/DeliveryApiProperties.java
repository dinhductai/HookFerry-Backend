package io.github.dinhductai.hookferry.bff.delivery;

import java.net.URI;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Where Delivery's query API is, and how long a relayed request may take.
 *
 * @param url Delivery's base URL, from {@code HOOKFERRY_DELIVERY_URL}: scheme, host and port only
 * @param connectTimeout the longest wait for the connection
 * @param responseTimeout the longest wait for Delivery's whole answer, body included
 */
@ConfigurationProperties("hookferry.delivery")
public record DeliveryApiProperties(URI url, Duration connectTimeout, Duration responseTimeout) {

    private static final Set<String> SCHEMES = Set.of("http", "https");

    public DeliveryApiProperties {
        if (url == null || !isBaseUrl(url)) {
            throw new IllegalStateException(
                    "hookferry.delivery.url (HOOKFERRY_DELIVERY_URL) must be an absolute http or"
                            + " https URL with a host and nothing after the port, for example http://127.0.0.1:8093");
        }
        requirePositive(connectTimeout, "hookferry.delivery.connect-timeout");
        requirePositive(responseTimeout, "hookferry.delivery.response-timeout");
    }

    /** {@code http://host:port}, without the trailing slash a base URL may have. */
    String origin() {
        return url.getScheme().toLowerCase(Locale.ROOT) + "://" + url.getRawAuthority();
    }

    /** The route's URL is appended to it, so it may carry no path, query, fragment or credentials of its own. */
    private static boolean isBaseUrl(URI url) {
        return url.isAbsolute()
                && SCHEMES.contains(url.getScheme().toLowerCase(Locale.ROOT))
                && url.getHost() != null
                && url.getRawUserInfo() == null
                && (url.getRawPath() == null
                        || url.getRawPath().isEmpty()
                        || url.getRawPath().equals("/"))
                && url.getRawQuery() == null
                && url.getRawFragment() == null;
    }

    private static void requirePositive(@Nullable Duration duration, String property) {
        if (duration == null || duration.isNegative() || duration.isZero()) {
            throw new IllegalStateException(property + " must be a positive duration, for example 5s");
        }
    }
}
