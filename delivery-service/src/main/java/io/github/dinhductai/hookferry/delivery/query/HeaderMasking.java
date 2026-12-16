package io.github.dinhductai.hookferry.delivery.query;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Masks the values of stored request and response headers for the query API, keeping every line, its order and
 * duplicates. The stored headers are never changed: this works on the copy that is answered.
 *
 * <p>A value becomes {@value #MASK} when its header:
 *
 * <ul>
 *   <li>is {@code Authorization} or {@code Proxy-Authorization}: {@code Basic}, {@code Bearer}, {@code Digest} and
 *       {@code Negotiate} keep their scheme ({@code Bearer ***}), and nothing of what follows; any other value is
 *       masked whole;
 *   <li>carries cookies: {@code Cookie}, {@code Set-Cookie}, {@code Cookie2}, {@code Set-Cookie2};
 *   <li>holds a URL, which may carry credentials in its user information, path or query: {@code Location},
 *       {@code Content-Location}, {@code Referer}, {@code Link}, {@code Refresh};
 *   <li>has a name with a sensitive keyword ({@link SensitiveNames});
 *   <li>is one the administrator listed in {@code HOOKFERRY_MASKED_HEADERS} (M1-7).
 * </ul>
 *
 * <p>The operator sees the values only through the reveal action ({@code POST .../reveal}), which answers them unmasked.
 *
 * <p>An empty value stays empty: there is nothing to hide. Secrets in the values of other headers are not recognised.
 */
final class HeaderMasking {

    static final String MASK = "***";

    private static final Set<String> AUTHORIZATION = Set.of("authorization", "proxy-authorization");

    private static final Set<String> ALWAYS_MASKED = Set.of(
            "cookie",
            "set-cookie",
            "cookie2",
            "set-cookie2",
            "location",
            "content-location",
            "referer",
            "link",
            "refresh");

    private static final Set<String> KEPT_SCHEMES = Set.of("basic", "bearer", "digest", "negotiate");

    /** A scheme, then whitespace, then credentials or parameters. */
    private static final Pattern SCHEME_AND_CREDENTIALS = Pattern.compile("([A-Za-z]+)[ \\t]+\\S.*", Pattern.DOTALL);

    private HeaderMasking() {}

    /**
     * @param stored header lines as {@code [name, value]}, as stored
     * @param listed the administrator's header names, in lower case
     */
    static List<HeaderLine> mask(List<List<String>> stored, Set<String> listed) {
        List<HeaderLine> lines = new ArrayList<>(stored.size());
        for (List<String> line : stored) {
            String name = line.get(0);
            lines.add(new HeaderLine(name, maskValue(name, line.get(1), listed)));
        }
        return List.copyOf(lines);
    }

    /** The lines as stored, unmasked: for the reveal action only. */
    static List<HeaderLine> unmasked(List<List<String>> stored) {
        return stored.stream()
                .map(line -> new HeaderLine(line.get(0), line.get(1)))
                .toList();
    }

    static String maskValue(String name, String value) {
        return maskValue(name, value, Set.of());
    }

    static String maskValue(String name, String value, Set<String> listed) {
        if (value.isEmpty()) {
            return value;
        }
        String lowerCase = name.toLowerCase(Locale.ROOT);
        if (AUTHORIZATION.contains(lowerCase)) {
            return maskCredentials(value);
        }
        if (ALWAYS_MASKED.contains(lowerCase) || listed.contains(lowerCase) || SensitiveNames.isSensitiveHeader(name)) {
            return MASK;
        }
        return value;
    }

    private static String maskCredentials(String value) {
        Matcher matcher = SCHEME_AND_CREDENTIALS.matcher(value);
        if (matcher.matches() && KEPT_SCHEMES.contains(matcher.group(1).toLowerCase(Locale.ROOT))) {
            return matcher.group(1) + " " + MASK;
        }
        return MASK;
    }
}
