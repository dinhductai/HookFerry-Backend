package io.github.dinhductai.hookferry.delivery.query;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Which header and query parameter names hold secrets, by name alone. A name is compared in lower case without
 * {@code -}, {@code _} and {@code .}, so {@code X-Api-Key}, {@code api_key} and {@code API.KEY} are all {@code apikey}.
 *
 * <p>This is a heuristic: a secret under an innocent name, or inside a value, is not recognised.
 */
final class SensitiveNames {

    /** Names that contain any of these, once normalised, are sensitive. */
    private static final List<String> KEYWORDS =
            List.of("token", "secret", "password", "signature", "apikey", "session", "auth");

    /** Query parameter names that are sensitive only exactly: {@code key}, but not {@code monkey} or {@code keys}. */
    private static final Set<String> EXACT_QUERY_NAMES = Set.of("key", "sig", "code");

    private SensitiveNames() {}

    static boolean isSensitiveHeader(String name) {
        return containsKeyword(normalise(name));
    }

    static boolean isSensitiveQueryParameter(String decodedName) {
        String normalised = normalise(decodedName);
        return containsKeyword(normalised) || EXACT_QUERY_NAMES.contains(normalised);
    }

    private static boolean containsKeyword(String normalised) {
        for (String keyword : KEYWORDS) {
            if (normalised.contains(keyword)) {
                return true;
            }
        }
        return false;
    }

    static String normalise(String name) {
        StringBuilder normalised = new StringBuilder(name.length());
        for (char c : name.toLowerCase(Locale.ROOT).toCharArray()) {
            if (c != '-' && c != '_' && c != '.') {
                normalised.append(c);
            }
        }
        return normalised.toString();
    }
}
