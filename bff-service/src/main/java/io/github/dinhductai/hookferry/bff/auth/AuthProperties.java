package io.github.dinhductai.hookferry.bff.auth;

import java.net.URI;
import java.time.Duration;
import java.util.Locale;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * How the BFF signs the operator in through Keycloak (M1-3). Checked at start, so a missing secret or a malformed
 * address stops the BFF with a message that names the variable, never its value.
 *
 * @param issuer the realm's issuer, as the browser and the containers both see it (ADR 0008); Keycloak's endpoints are
 *     built from it, so the BFF needs no discovery request and starts while Keycloak is down
 * @param clientId the BFF's confidential client in the realm
 * @param clientSecret its secret, which install.sh also sets in Keycloak; never logged
 * @param dashboardUrl the dashboard's address: the callback and every redirect after sign-in are built from it, never
 *     from the request's {@code Host}
 * @param absoluteTimeout how long a session may last however active it is; the idle timeout is
 *     {@code spring.session.timeout}
 * @param logoutTimeout how long sign-out waits for Keycloak to end its session
 */
@ConfigurationProperties("hookferry.auth")
public record AuthProperties(
        URI issuer,
        String clientId,
        String clientSecret,
        URI dashboardUrl,
        Duration absoluteTimeout,
        Duration logoutTimeout) {

    /** The registration's ID: the provider the operator signs in with. */
    public static final String REGISTRATION_ID = "keycloak";

    public AuthProperties {
        requireHttpUrl(issuer, "hookferry.auth.issuer (HOOKFERRY_ISSUER_URI)");
        requireHttpUrl(dashboardUrl, "hookferry.auth.dashboard-url (HOOKFERRY_DASHBOARD_URL)");
        if (clientId == null || clientId.isBlank()) {
            throw new IllegalStateException("hookferry.auth.client-id must be set");
        }
        if (clientSecret == null || clientSecret.isBlank()) {
            throw new IllegalStateException(
                    "hookferry.auth.client-secret (HOOKFERRY_BFF_CLIENT_SECRET) must be set: see README.md, \"Keycloak\"");
        }
        requirePositive(absoluteTimeout, "hookferry.auth.absolute-timeout (HOOKFERRY_SESSION_ABSOLUTE_TIMEOUT)");
        requirePositive(logoutTimeout, "hookferry.auth.logout-timeout");
        issuer = withoutTrailingSlash(issuer);
        dashboardUrl = withoutTrailingSlash(dashboardUrl);
    }

    /** One of Keycloak's OpenID Connect endpoints of the realm, such as {@code token}. */
    public URI endpoint(String name) {
        return URI.create(issuer + "/protocol/openid-connect/" + name);
    }

    /** The dashboard's address followed by a path that starts with a slash. */
    public String dashboard(String path) {
        return dashboardUrl + path;
    }

    @Override
    public String toString() {
        return "AuthProperties[issuer=" + issuer + ", clientId=" + clientId + ", dashboardUrl=" + dashboardUrl + "]";
    }

    private static void requireHttpUrl(@Nullable URI url, String property) {
        String scheme =
                url == null || url.getScheme() == null ? "" : url.getScheme().toLowerCase(Locale.ROOT);
        if (url == null
                || !(scheme.equals("http") || scheme.equals("https"))
                || url.getHost() == null
                || url.getRawUserInfo() != null
                || url.getRawQuery() != null
                || url.getRawFragment() != null) {
            throw new IllegalStateException(property + " must be an absolute http or https URL without a query");
        }
    }

    private static void requirePositive(@Nullable Duration duration, String property) {
        if (duration == null || duration.isNegative() || duration.isZero()) {
            throw new IllegalStateException(property + " must be a positive duration, for example 30m");
        }
    }

    private static URI withoutTrailingSlash(URI url) {
        String text = url.toString();
        return text.endsWith("/") ? URI.create(text.substring(0, text.length() - 1)) : url;
    }
}
