package io.github.dinhductai.hookferry.bff.auth;

import org.jspecify.annotations.Nullable;

/**
 * Where the browser goes after sign-in: a path of the dashboard, chosen by the Shell. Only a plain path is kept, and the
 * redirect is built from the configured dashboard address, so no value can send the browser to another site.
 */
final class ReturnTo {

    static final String SESSION_ATTRIBUTE = ReturnTo.class.getName();
    static final String HOME = "/";
    static final int MAX_LENGTH = 512;

    private ReturnTo() {}

    /**
     * The path itself when it is safe, otherwise {@value #HOME}: one leading slash, printable ASCII without a backslash,
     * at most {@value #MAX_LENGTH} characters, and never the BFF's or Keycloak's own paths.
     */
    static String sanitize(@Nullable String value) {
        if (value == null || value.isEmpty() || value.length() > MAX_LENGTH) {
            return HOME;
        }
        if (value.charAt(0) != '/' || value.startsWith("//")) {
            return HOME;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x21 || c > 0x7e || c == '\\') {
                return HOME;
            }
        }
        String lower = value.toLowerCase(java.util.Locale.ROOT);
        if (lower.equals("/api") || lower.startsWith("/api/") || lower.equals("/auth") || lower.startsWith("/auth/")) {
            return HOME;
        }
        return value;
    }
}
