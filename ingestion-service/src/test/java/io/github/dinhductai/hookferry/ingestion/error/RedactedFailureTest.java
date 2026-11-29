package io.github.dinhductai.hookferry.ingestion.error;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.PrintWriter;
import java.io.StringWriter;
import org.junit.jupiter.api.Test;

class RedactedFailureTest {

    @Test
    void keepsEveryClassAndFrameOfTheChainButNoMessage() {
        IllegalStateException original = new IllegalStateException(
                "token test-only-secret-token",
                new IllegalArgumentException("body test-only-secret-body", new RuntimeException("test-only-db-value")));
        original.addSuppressed(new IllegalStateException("test-only-suppressed"));

        RedactedFailure redacted = RedactedFailure.of(original);

        String printed = printed(redacted);
        assertThat(printed)
                .startsWith("java.lang.IllegalStateException" + System.lineSeparator())
                .contains(
                        "Caused by: java.lang.IllegalArgumentException",
                        "Caused by: java.lang.RuntimeException",
                        "RedactedFailureTest.keepsEveryClassAndFrameOfTheChainButNoMessage")
                .doesNotContain("test-only");
        assertThat(redacted.getMessage()).isNull();
        assertThat(redacted.originalType()).isEqualTo("java.lang.IllegalStateException");
        assertThat(redacted.getStackTrace()).isEqualTo(original.getStackTrace());
        assertThat(redacted.getSuppressed()).isEmpty();
    }

    @Test
    void endsAChainThatLoops() {
        RuntimeException first = new RuntimeException("test-only-first");
        RuntimeException second = new RuntimeException("test-only-second", first);
        first.initCause(second);

        RedactedFailure redacted = RedactedFailure.of(first);

        assertThat(redacted.getCause()).isNotNull();
        assertThat(redacted.getCause().getCause()).isNull();
        assertThat(printed(redacted)).doesNotContain("test-only");
    }

    private static String printed(Throwable throwable) {
        StringWriter out = new StringWriter();
        throwable.printStackTrace(new PrintWriter(out));
        return out.toString();
    }
}
