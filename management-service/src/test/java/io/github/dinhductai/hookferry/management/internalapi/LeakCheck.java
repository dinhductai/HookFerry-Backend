package io.github.dinhductai.hookferry.management.internalapi;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The internal API tests' check that a response or a log holds nothing it must not: the secrets a test names, and
 * any destination of the test endpoints.
 *
 * <p>A destination is recognised by its host, a reserved name (RFC 2606) that no log line, timestamp or ID holds by
 * chance. A port number is not a marker: a timestamp such as {@code 2026-12-03T17:54:11.274809901Z} contains
 * {@code 8099}.
 */
final class LeakCheck {

    static final String DESTINATION_HOST = "destination.leak-check.invalid";
    static final String ACTIVE_DESTINATION = "http://" + DESTINATION_HOST + "/hook";
    static final String DELETED_DESTINATION = "http://" + DESTINATION_HOST + "/deleted";

    private LeakCheck() {}

    /** Fails if the text holds one of the secrets or a test endpoint's destination. */
    static void assertLeaksNothing(CharSequence text, String... secrets) {
        assertThat(text).doesNotContain(secrets).doesNotContain(DESTINATION_HOST);
    }
}
