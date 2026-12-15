package io.github.dinhductai.hookferry.management.admin;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Versions as HTTP entity tags: a project's or endpoint's version {@code 7} is the strong ETag {@code "7"}. A change
 * sends it back in If-Match; anything else there (several tags, a weak tag, {@code *}) matches no version.
 */
final class Versions {

    private static final Pattern STRONG_TAG = Pattern.compile("\"([1-9][0-9]{0,17})\"");

    private Versions() {}

    static String etag(long version) {
        return "\"" + version + "\"";
    }

    /**
     * The version an If-Match header names.
     *
     * @throws RequestRefusedException 428 without the header, 412 when it names no single version
     */
    static long expected(@Nullable String ifMatch) {
        if (ifMatch == null || ifMatch.isBlank()) {
            throw RequestRefusedException.versionRequired();
        }
        Matcher tag = STRONG_TAG.matcher(ifMatch.strip());
        if (!tag.matches()) {
            throw RequestRefusedException.versionMismatch();
        }
        return Long.parseLong(tag.group(1));
    }
}
