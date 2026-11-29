package io.github.dinhductai.hookferry.management.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextHolderStrategy;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Authenticates a request that carries {@code Authorization: Bearer <HOOKFERRY_INTERNAL_TOKEN>} as the internal
 * service. Any other request stays anonymous, and authorization then refuses it with 401.
 *
 * <p>The presented token and the configured one are compared as SHA-256 digests with {@link MessageDigest#isEqual},
 * which takes the same time for any two 32-byte values. So neither the content nor the length of the configured token
 * shows in response times. M1-4 replaces this shared token with OAuth2 client credentials.
 */
final class InternalTokenAuthenticationFilter extends OncePerRequestFilter {

    static final String ROLE = "INTERNAL_SERVICE";

    private static final String BEARER_PREFIX = "Bearer ";

    /** An RFC 6750 token of at least 43 characters, the shortest encoding of 32 random bytes (base64url). */
    private static final Pattern VALID_TOKEN = Pattern.compile("[A-Za-z0-9._~+/-]{43,}=*");

    private final byte[] expectedDigest;
    private final SecurityContextHolderStrategy contextHolder = SecurityContextHolder.getContextHolderStrategy();

    /**
     * @throws IllegalStateException if the token is missing or malformed; the message names the variable, never the
     *     value
     */
    InternalTokenAuthenticationFilter(@Nullable String token) {
        this.expectedDigest = Sha256.digest(requireValidToken(token));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String authorization = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (presentsTheToken(authorization)) {
            SecurityContext context = contextHolder.createEmptyContext();
            context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                    "internal-service", null, AuthorityUtils.createAuthorityList("ROLE_" + ROLE)));
            contextHolder.setContext(context);
        }
        chain.doFilter(request, response);
    }

    private boolean presentsTheToken(@Nullable String authorization) {
        // The scheme name is case-insensitive (RFC 9110).
        if (authorization == null || !authorization.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            return false;
        }
        byte[] presentedDigest = Sha256.digest(authorization.substring(BEARER_PREFIX.length()));
        return MessageDigest.isEqual(expectedDigest, presentedDigest);
    }

    private static String requireValidToken(@Nullable String token) {
        if (token == null || token.isBlank()) {
            throw new IllegalStateException(
                    "HOOKFERRY_INTERNAL_TOKEN is required: Ingestion and Delivery authenticate with it");
        }
        if (!VALID_TOKEN.matcher(token).matches()) {
            throw new IllegalStateException("HOOKFERRY_INTERNAL_TOKEN must be at least 43 characters from A-Z, a-z,"
                    + " 0-9 and -._~+/, from at least 32 random bytes (for example openssl rand -hex 32)");
        }
        return token;
    }
}
