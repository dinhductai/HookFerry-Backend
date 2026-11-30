package io.github.dinhductai.hookferry.delivery.query;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Masks the values of sensitive parameters in a stored query string, keeping everything else exactly as received:
 * names, order, repeats, empty parameters and separators. The stored query string is never changed.
 *
 * <p>The query is split at {@code &} and {@code ;}, as either can separate parameters for some server. A parameter's
 * name is percent-decoded strictly, as UTF-8 with {@code +} as a space, only to classify it, and decoded again while it
 * still holds {@code %}, up to {@value #MAX_DEPTH} levels: a server or a later hop may decode it more than once. Its
 * value becomes {@value #MASK} when:
 *
 * <ul>
 *   <li>its name is sensitive at any of those levels: it contains a keyword of {@link SensitiveNames}, or it, or a part
 *       of it between {@code ?}, {@code #}, {@code &}, {@code ;} and {@code =}, is exactly {@code key}, {@code sig} or
 *       {@code code};
 *   <li>its value, decoded once or more, holds a parameter with such a name, as a URL in a redirect parameter can,
 *       or a URL with user information ({@code https://user:password@host}): the whole value is masked, never a
 *       decoded part of it;
 *   <li>its value cannot be decoded reliably at a deeper level.
 * </ul>
 *
 * <p>It fails closed: a name or value whose percent-encoding is malformed, or whose bytes are no UTF-8, makes the
 * whole query string {@value #MASK}, since its parameters could not be classified; so does a name that is malformed at
 * a deeper level, or still holds {@code %} after {@value #MAX_DEPTH} levels. An empty value stays empty.
 *
 * <p>This is a heuristic. A secret under an innocent name, in a format other than {@code name=value}, or encoded more
 * deeply than {@value #MAX_DEPTH} levels, is not recognised.
 */
final class QueryStringMasking {

    static final String MASK = "***";

    /** How many levels of percent-encoding a name or value is decoded to classify it. */
    static final int MAX_DEPTH = 3;

    /** A scheme, {@code ://}, then user information ending in {@code @} before the host. */
    private static final Pattern URL_WITH_USER_INFORMATION = Pattern.compile("[A-Za-z][A-Za-z0-9+.-]*://[^/?#]*@");

    private QueryStringMasking() {}

    /**
     * @param stored the query string as received, without {@code ?}; {@code null} when the request had none
     * @return the masked query string, {@code null} when the request had none, or {@value #MASK} if it could not be
     *     classified
     */
    static @Nullable String mask(@Nullable String stored) {
        if (stored == null || stored.isEmpty()) {
            return stored;
        }
        StringBuilder masked = new StringBuilder(stored.length());
        int start = 0;
        while (start <= stored.length()) {
            int end = nextSeparator(stored, start);
            String parameter = maskParameter(stored.substring(start, end));
            if (parameter == null) {
                return MASK;
            }
            masked.append(parameter);
            if (end < stored.length()) {
                masked.append(stored.charAt(end));
            }
            start = end + 1;
        }
        return masked.toString();
    }

    /** @return the parameter, masked if need be, or {@code null} if it cannot be classified */
    private static @Nullable String maskParameter(String parameter) {
        int equals = parameter.indexOf('=');
        String rawName = equals < 0 ? parameter : parameter.substring(0, equals);
        String name = decode(rawName);
        Classification classification = name == null ? Classification.UNCLASSIFIABLE : classifyName(name);
        if (classification == Classification.UNCLASSIFIABLE) {
            return null;
        }
        if (equals < 0) {
            return parameter;
        }
        String rawValue = parameter.substring(equals + 1);
        String value = decode(rawValue);
        if (value == null) {
            return null;
        }
        if (rawValue.isEmpty()) {
            return parameter;
        }
        if (classification == Classification.SENSITIVE || holdsSensitiveParameter(value, 1)) {
            return rawName + "=" + MASK;
        }
        return parameter;
    }

    private enum Classification {
        SENSITIVE,
        ORDINARY,
        UNCLASSIFIABLE
    }

    /**
     * Classifies a name decoded once, then again while it still holds {@code %}: sensitive if it is at any level,
     * unclassifiable if a level cannot be decoded or {@code %} remains after {@value #MAX_DEPTH} levels.
     */
    private static Classification classifyName(String decodedOnce) {
        String name = decodedOnce;
        for (int depth = 1; ; depth++) {
            if (isSensitiveName(name)) {
                return Classification.SENSITIVE;
            }
            if (name.indexOf('%') < 0) {
                return Classification.ORDINARY;
            }
            if (depth >= MAX_DEPTH) {
                return Classification.UNCLASSIFIABLE;
            }
            name = decode(name);
            if (name == null) {
                return Classification.UNCLASSIFIABLE;
            }
        }
    }

    /** The whole name, or a part of it that a server decoding before it splits would see as a name of its own. */
    private static boolean isSensitiveName(String name) {
        if (SensitiveNames.isSensitiveQueryParameter(name)) {
            return true;
        }
        for (String part : name.split("[?#&;=]", -1)) {
            if (SensitiveNames.isSensitiveQueryParameter(part.strip())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a decoded value holds a {@code name=} with a sensitive name, splitting it at {@code ?}, {@code #},
     * {@code &} and {@code ;}, or a URL with user information, then decoding it again while it still holds {@code %}.
     * A deeper level that cannot be decoded counts as sensitive.
     */
    private static boolean holdsSensitiveParameter(String value, int depth) {
        if (URL_WITH_USER_INFORMATION.matcher(value).find()) {
            return true;
        }
        for (String part : value.split("[?#&;]", -1)) {
            int equals = part.indexOf('=');
            if (equals >= 0
                    && SensitiveNames.isSensitiveQueryParameter(
                            part.substring(0, equals).strip())) {
                return true;
            }
        }
        if (value.indexOf('%') < 0) {
            return false;
        }
        if (depth >= MAX_DEPTH) {
            return true;
        }
        String deeper = decode(value);
        return deeper == null || holdsSensitiveParameter(deeper, depth + 1);
    }

    private static int nextSeparator(String query, int from) {
        for (int i = from; i < query.length(); i++) {
            char c = query.charAt(i);
            if (c == '&' || c == ';') {
                return i;
            }
        }
        return query.length();
    }

    /**
     * Strict percent-decoding as UTF-8, {@code +} as a space.
     *
     * @return the decoded text, or {@code null} if a {@code %} is not followed by two hexadecimal digits or the bytes
     *     are no UTF-8
     */
    static @Nullable String decode(String encoded) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(encoded.length());
        int i = 0;
        while (i < encoded.length()) {
            char c = encoded.charAt(i);
            if (c == '%') {
                int high = i + 1 < encoded.length() ? hexDigit(encoded.charAt(i + 1)) : -1;
                int low = i + 2 < encoded.length() ? hexDigit(encoded.charAt(i + 2)) : -1;
                if (high < 0 || low < 0) {
                    return null;
                }
                bytes.write(high << 4 | low);
                i += 3;
            } else if (c == '+') {
                bytes.write(' ');
                i++;
            } else {
                int codePoint = encoded.codePointAt(i);
                bytes.writeBytes(Character.toString(codePoint).getBytes(StandardCharsets.UTF_8));
                i += Character.charCount(codePoint);
            }
        }
        try {
            return StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes.toByteArray()))
                    .toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    /** ASCII hexadecimal digits only: {@link Character#digit} also accepts other scripts' digits. */
    private static int hexDigit(char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return c - 'a' + 10;
        }
        if (c >= 'A' && c <= 'F') {
            return c - 'A' + 10;
        }
        return -1;
    }
}
