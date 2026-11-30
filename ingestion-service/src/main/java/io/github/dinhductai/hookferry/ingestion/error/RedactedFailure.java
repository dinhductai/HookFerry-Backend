package io.github.dinhductai.hookferry.ingestion.error;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * A copy of a failure for the log: each exception in its cause chain keeps its class name and stack frames, and loses
 * its message. Messages are untrusted: a library's exception can quote a token, a body, a query string, a header or
 * a database value. Suppressed exceptions are dropped for the same reason.
 *
 * <p>Printed, the copy reads like the original without messages: {@code java.lang.IllegalStateException}, its frames,
 * then {@code Caused by: ...} for each cause.
 */
public final class RedactedFailure extends RuntimeException {

    /** Deep enough for any real chain, and an end to a chain that loops. */
    private static final int MAX_CAUSES = 16;

    private final String originalType;

    private RedactedFailure(Throwable original, @Nullable RedactedFailure cause) {
        super(null, cause, false, true);
        this.originalType = original.getClass().getName();
        setStackTrace(original.getStackTrace());
    }

    /** The failure's chain, messages removed. */
    public static RedactedFailure of(Throwable failure) {
        return copy(failure, Collections.newSetFromMap(new IdentityHashMap<>()), 0);
    }

    private static RedactedFailure copy(Throwable failure, Set<Throwable> seen, int depth) {
        seen.add(failure);
        Throwable cause = failure.getCause();
        boolean copyCause = cause != null && depth < MAX_CAUSES && !seen.contains(cause);
        return new RedactedFailure(failure, copyCause ? copy(cause, seen, depth + 1) : null);
    }

    /** The class of the exception this copies. */
    String originalType() {
        return originalType;
    }

    @Override
    public @Nullable String getMessage() {
        return null;
    }

    /** What a printed stack trace shows for this exception: the original class, never a message. */
    @Override
    public String toString() {
        return originalType;
    }
}
