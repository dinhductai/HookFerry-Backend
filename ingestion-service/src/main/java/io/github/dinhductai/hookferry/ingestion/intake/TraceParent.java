package io.github.dinhductai.hookferry.ingestion.intake;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The W3C Trace Context {@code traceparent} of an incoming webhook, kept only when it is unambiguous and valid: exactly
 * one header line, version {@code 00}, lowercase hexadecimal, and neither the trace ID nor the parent ID all zeros.
 * Anything else becomes {@code null}; the webhook is still accepted.
 */
final class TraceParent {

    static final String HEADER = "traceparent";

    /** version-traceId-parentId-flags; 55 characters, the length of outbox_message.traceparent. */
    private static final Pattern VERSION_00 = Pattern.compile("00-([0-9a-f]{32})-([0-9a-f]{16})-[0-9a-f]{2}");

    private TraceParent() {}

    /** @param values every value of the header, one per header line, as the servlet container hands them over */
    static @Nullable String validOrNull(@Nullable Enumeration<String> values) {
        List<String> lines = values == null ? List.of() : new ArrayList<>(Collections.list(values));
        if (lines.size() != 1) {
            // None, or several lines: which one the sender meant is ambiguous.
            return null;
        }
        String value = lines.getFirst();
        Matcher parts = VERSION_00.matcher(value);
        if (!parts.matches() || isAllZeros(parts.group(1)) || isAllZeros(parts.group(2))) {
            return null;
        }
        return value;
    }

    private static boolean isAllZeros(String hex) {
        return hex.chars().allMatch(digit -> digit == '0');
    }
}
