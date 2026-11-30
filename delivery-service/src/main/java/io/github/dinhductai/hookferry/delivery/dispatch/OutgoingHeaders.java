package io.github.dinhductai.hookferry.delivery.dispatch;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * The headers an attempt sends: the webhook's stored headers in their order, duplicates kept, without the ones that
 * must not cross this hop, followed by exactly one value of each of HookFerry's four headers.
 *
 * <p>Removed, ignoring case:
 *
 * <ul>
 *   <li>hop-by-hop headers ({@code Connection}, {@code Keep-Alive}, {@code Proxy-Authenticate},
 *       {@code Proxy-Authorization}, {@code Proxy-Connection}, {@code TE}, {@code Trailer}, {@code Transfer-Encoding},
 *       {@code Upgrade}, {@code HTTP2-Settings}) and every header that a {@code Connection} header names;
 *   <li>{@code Host}, {@code Content-Length} and {@code Expect}, which the HTTP client sets or refuses itself;
 *   <li>correlation and tracing context ({@code X-Correlation-ID}, {@code traceparent}, {@code tracestate},
 *       {@code baggage}): Ingestion may have adopted the sender's value as its own, and internal context never reaches
 *       a destination;
 *   <li>{@code Cookie}, every line of it: a cookie belongs to a session with the host that set it, never to the
 *       destination, and may be a session credential, so none is passed on;
 *   <li>every incoming {@code X-HookFerry-*} header, so a sender cannot set HookFerry's.
 * </ul>
 *
 * <p>Nothing removed is added back: {@code Content-Type} is forwarded only as the stored header.
 */
final class OutgoingHeaders {

    static final String EVENT_ID = "X-HookFerry-Event-Id";
    static final String RUN_ID = "X-HookFerry-Run-Id";
    static final String ATTEMPT = "X-HookFerry-Attempt";
    static final String RUN_KIND = "X-HookFerry-Run-Kind";

    private static final String CONNECTION = "connection";
    private static final String HOOKFERRY_PREFIX = "x-hookferry-";

    private static final Set<String> NEVER_FORWARDED = Set.of(
            CONNECTION,
            "keep-alive",
            "proxy-authenticate",
            "proxy-authorization",
            "proxy-connection",
            "te",
            "trailer",
            "transfer-encoding",
            "upgrade",
            "http2-settings",
            "host",
            "content-length",
            "expect",
            "x-correlation-id",
            "traceparent",
            "tracestate",
            "baggage",
            "cookie");

    /** RFC 9110 token characters besides letters and digits. */
    private static final String TOKEN_SYMBOLS = "!#$%&'*+-.^_`|~";

    private OutgoingHeaders() {}

    /**
     * @param stored the event's header lines as {@code [name, value]}, in Ingestion's order
     * @throws UnsendableHeaderException if a header that would be forwarded cannot be sent unchanged
     */
    static List<Header> forAttempt(List<List<String>> stored, UUID eventId, UUID runId, int attempt, String runKind) {
        Set<String> nominated = nominatedByConnection(stored);
        List<Header> outgoing = new ArrayList<>(stored.size() + 4);
        for (List<String> line : stored) {
            String name = line.get(0);
            String lowerCase = name.toLowerCase(Locale.ROOT);
            if (NEVER_FORWARDED.contains(lowerCase)
                    || lowerCase.startsWith(HOOKFERRY_PREFIX)
                    || nominated.contains(lowerCase)) {
                continue;
            }
            String value = line.get(1);
            if (!isToken(name) || !isSendableValue(value)) {
                throw new UnsendableHeaderException();
            }
            outgoing.add(new Header(name, value));
        }
        outgoing.add(new Header(EVENT_ID, eventId.toString()));
        outgoing.add(new Header(RUN_ID, runId.toString()));
        outgoing.add(new Header(ATTEMPT, Integer.toString(attempt)));
        outgoing.add(new Header(RUN_KIND, runKind));
        return List.copyOf(outgoing);
    }

    /** Every header name that any {@code Connection} line lists, in lower case. */
    private static Set<String> nominatedByConnection(List<List<String>> stored) {
        Set<String> nominated = new HashSet<>();
        for (List<String> line : stored) {
            if (CONNECTION.equalsIgnoreCase(line.get(0))) {
                for (String option : line.get(1).split(",", -1)) {
                    String name = option.strip().toLowerCase(Locale.ROOT);
                    if (!name.isEmpty()) {
                        nominated.add(name);
                    }
                }
            }
        }
        return nominated;
    }

    private static boolean isToken(String name) {
        if (name.isEmpty()) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean tokenChar = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || TOKEN_SYMBOLS.indexOf(c) >= 0;
            if (!tokenChar) {
                return false;
            }
        }
        return true;
    }

    /**
     * Visible ASCII, spaces and tabs only. The JDK client writes header lines as ASCII, so any other character would
     * reach the destination changed; control characters would split the line.
     */
    private static boolean isSendableValue(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c != '\t' && (c < ' ' || c > '~')) {
                return false;
            }
        }
        return true;
    }

    /** One header line to send. */
    record Header(String name, String value) {

        /** Names the header only: its value may be a credential. */
        @Override
        public String toString() {
            return "Header[" + name + "]";
        }
    }

    /** A header that would be forwarded cannot be sent unchanged; the attempt is refused, nothing is sent. */
    static final class UnsendableHeaderException extends RuntimeException {

        UnsendableHeaderException() {
            super("A stored header cannot be sent unchanged", null, false, false);
        }
    }
}
