package io.github.dinhductai.hookferry.bff.auth;

import io.github.dinhductai.hookferry.bff.error.ProblemWriter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code GET /api/session}: who is signed in, for the Shell's session context. The answer holds the username and the
 * realm roles only, never a token, an expiry or a session ID. Without a session it is a 401, which the Shell answers
 * with its sign-in page.
 *
 * <p>Reading the CSRF token here makes Spring Security write the {@code XSRF-TOKEN} cookie, which the Shell sends back
 * in the {@code X-XSRF-TOKEN} header with every request that changes state.
 */
@RestController
class SessionController {

    @GetMapping(path = "/api/session", produces = MediaType.APPLICATION_JSON_VALUE)
    @Nullable SessionView session(
            @AuthenticationPrincipal @Nullable OidcUser user,
            @Nullable CsrfToken csrf,
            HttpServletRequest request,
            HttpServletResponse response)
            throws IOException {
        if (csrf != null) {
            csrf.getToken();
        }
        if (user == null) {
            ProblemWriter.write(
                    request, response, HttpStatus.UNAUTHORIZED, "unauthenticated", "Sign in to use the dashboard.");
            return null;
        }
        return new SessionView(String.valueOf(user.getClaims().get("preferred_username")), realmRoles(user));
    }

    /** Keycloak's realm roles, when the ID token carries them; an empty list otherwise. */
    static List<String> realmRoles(OidcUser user) {
        if (user.getClaims().get("realm_access") instanceof Map<?, ?> access
                && access.get("roles") instanceof Collection<?> roles) {
            return roles.stream().map(String::valueOf).sorted().toList();
        }
        return List.of();
    }

    record SessionView(String username, List<String> roles) {}
}
