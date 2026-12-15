package io.github.dinhductai.hookferry.management.admin;

import java.security.SecureRandom;
import java.util.Base64;

/**
 * New ingest tokens (FR-7): 32 random bytes from {@link SecureRandom}, base64url without padding, so 43 characters of
 * {@code [A-Za-z0-9_-]}, which fit a URL path segment. 256 bits make a repeat practically impossible; the database's
 * unique constraint refuses one anyway.
 */
final class IngestTokens {

    private static final int BYTES = 32;
    private static final SecureRandom RANDOM = new SecureRandom();

    private IngestTokens() {}

    static String next() {
        byte[] bytes = new byte[BYTES];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
