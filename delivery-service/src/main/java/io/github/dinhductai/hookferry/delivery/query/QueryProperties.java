package io.github.dinhductai.hookferry.delivery.query;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The query API's settings.
 *
 * @param maskedHeaders header names the administrator wants masked besides the built-in ones (FR-50), from {@code
 *     HOOKFERRY_MASKED_HEADERS}: exact names, compared without case; empty by default
 */
@ConfigurationProperties("hookferry.query")
public record QueryProperties(List<String> maskedHeaders) {

    /** An HTTP field name: a token of RFC 9110. */
    private static final Pattern FIELD_NAME = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+");

    public QueryProperties(@Nullable List<String> maskedHeaders) {
        Set<String> names = new LinkedHashSet<>();
        for (String name : maskedHeaders == null ? List.<String>of() : maskedHeaders) {
            String stripped = name == null ? "" : name.strip();
            if (stripped.isEmpty()) {
                continue;
            }
            if (!FIELD_NAME.matcher(stripped).matches()) {
                throw new IllegalArgumentException(
                        "HOOKFERRY_MASKED_HEADERS: an entry is not a header name; use names such as X-Shop-Secret,"
                                + " separated by commas");
            }
            names.add(stripped.toLowerCase(Locale.ROOT));
        }
        this.maskedHeaders = List.copyOf(names);
    }

    /** The listed names in lower case. */
    Set<String> maskedHeaderNames() {
        return Set.copyOf(maskedHeaders);
    }
}
