package io.github.dinhductai.hookferry.bff.relay;

import java.net.URI;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/** Checks shared by the settings of each relayed service: its base URL and its timeouts. */
public final class UpstreamSettings {

    private static final Set<String> SCHEMES = Set.of("http", "https");

    private UpstreamSettings() {}

    /**
     * The route's URL is appended to the base URL, so it may carry no path, query, fragment or credentials of its own.
     *
     * @throws IllegalStateException naming {@code property} and an example, never the value
     */
    public static void requireBaseUrl(@Nullable URI url, String property, String example) {
        boolean valid = url != null
                && url.isAbsolute()
                && SCHEMES.contains(url.getScheme().toLowerCase(Locale.ROOT))
                && url.getHost() != null
                && url.getRawUserInfo() == null
                && (url.getRawPath() == null
                        || url.getRawPath().isEmpty()
                        || url.getRawPath().equals("/"))
                && url.getRawQuery() == null
                && url.getRawFragment() == null;
        if (!valid) {
            throw new IllegalStateException(property + " must be an absolute http or https URL with a host and nothing"
                    + " after the port, for example " + example);
        }
    }

    /** {@code http://host:port}, without the trailing slash a base URL may have. */
    public static String origin(URI url) {
        return url.getScheme().toLowerCase(Locale.ROOT) + "://" + url.getRawAuthority();
    }

    public static void requirePositive(@Nullable Duration duration, String property) {
        if (duration == null || duration.isNegative() || duration.isZero()) {
            throw new IllegalStateException(property + " must be a positive duration, for example 5s");
        }
    }
}
