package io.github.dinhductai.hookferry.management.error;

import io.github.dinhductai.hookferry.management.correlation.CorrelationIdFilter;
import java.net.URI;
import java.util.Locale;
import org.jspecify.annotations.Nullable;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;

/**
 * RFC 9457 Problem Details in HookFerry's form: a stable {@code type} of {@code urn:hookferry:problem:<code>}, the
 * status, title and detail, and the request's {@code correlationId}.
 */
final class Problems {

    static final String CORRELATION_ID = "correlationId";

    private static final String TYPE_PREFIX = "urn:hookferry:problem:";
    private static final URI NO_TYPE = URI.create("about:blank");

    private Problems() {}

    static ProblemDetail of(HttpStatusCode status, String code, @Nullable String detail) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(URI.create(TYPE_PREFIX + code));
        return withCorrelationId(problem);
    }

    /**
     * Completes a problem that Spring MVC built: a type named after its status, unless it has a specific one, and the
     * correlation ID.
     */
    static ProblemDetail complete(ProblemDetail problem) {
        if (problem.getType() == null || NO_TYPE.equals(problem.getType())) {
            problem.setType(URI.create(TYPE_PREFIX + codeOf(problem.getStatus())));
        }
        return withCorrelationId(problem);
    }

    /** {@code not-found} for 404, {@code method-not-allowed} for 405, and so on. */
    static String codeOf(int status) {
        HttpStatus known = HttpStatus.resolve(status);
        return known == null
                ? "http-" + status
                : known.name().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    private static ProblemDetail withCorrelationId(ProblemDetail problem) {
        String correlationId = MDC.get(CorrelationIdFilter.MDC_KEY);
        if (correlationId != null) {
            problem.setProperty(CORRELATION_ID, correlationId);
        }
        return problem;
    }
}
