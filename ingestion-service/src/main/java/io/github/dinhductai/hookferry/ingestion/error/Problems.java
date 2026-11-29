package io.github.dinhductai.hookferry.ingestion.error;

import io.github.dinhductai.hookferry.ingestion.correlation.CorrelationIdFilter;
import java.net.URI;
import java.util.Locale;
import org.jspecify.annotations.Nullable;
import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;

/**
 * RFC 9457 Problem Details in HookFerry's form: a stable {@code type} of {@code urn:hookferry:problem:<code>}, the
 * status, title and detail, the request's {@code correlationId}, and the path as {@code instance} with any webhook
 * token replaced by {@code ***}.
 *
 * <p>Every response sets its content type itself. Spring MVC then skips content negotiation, so a provider whose
 * {@code Accept} header excludes JSON still gets the answer rather than a 406.
 */
final class Problems {

    static final String CORRELATION_ID = "correlationId";

    private static final String TYPE_PREFIX = "urn:hookferry:problem:";
    private static final URI NO_TYPE = URI.create("about:blank");

    /** A webhook's path holds its ingest token, the secret that authorizes it: it never leaves in a response. */
    private static final String WEBHOOK_PATH_PREFIX = "/hooks/";

    private static final URI REDACTED_WEBHOOK_PATH = URI.create("/hooks/***");

    private Problems() {}

    /**
     * @param requestUri the path of the failed request, as {@code HttpServletRequest#getRequestURI} gives it
     */
    static ResponseEntity<ProblemDetail> response(
            HttpStatusCode status, String code, @Nullable String detail, @Nullable String requestUri) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(URI.create(TYPE_PREFIX + code));
        return response(complete(problem, requestUri), new HttpHeaders());
    }

    static ResponseEntity<ProblemDetail> response(ProblemDetail problem, HttpHeaders headers) {
        HttpHeaders withType = new HttpHeaders();
        withType.putAll(headers);
        withType.setContentType(MediaType.APPLICATION_PROBLEM_JSON);
        return new ResponseEntity<>(problem, withType, HttpStatusCode.valueOf(problem.getStatus()));
    }

    /**
     * Completes a problem: a type named after its status unless it has a specific one, the redacted path as its
     * instance, and the correlation ID.
     */
    static ProblemDetail complete(ProblemDetail problem, @Nullable String requestUri) {
        if (problem.getType() == null || NO_TYPE.equals(problem.getType())) {
            problem.setType(URI.create(TYPE_PREFIX + codeOf(problem.getStatus())));
        }
        // Always set: otherwise Spring MVC fills in the raw request path, token included.
        problem.setInstance(instanceFor(requestUri));
        String correlationId = MDC.get(CorrelationIdFilter.MDC_KEY);
        if (correlationId != null) {
            problem.setProperty(CORRELATION_ID, correlationId);
        }
        return problem;
    }

    /** {@code not-found} for 404, {@code method-not-allowed} for 405, and so on. */
    static String codeOf(int status) {
        HttpStatus known = HttpStatus.resolve(status);
        return known == null
                ? "http-" + status
                : known.name().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    /** The path as the problem's instance, with a webhook token redacted; the root path when there is none. */
    static URI instanceFor(@Nullable String requestUri) {
        if (requestUri == null) {
            return URI.create("/");
        }
        if (requestUri.startsWith(WEBHOOK_PATH_PREFIX)) {
            return REDACTED_WEBHOOK_PATH;
        }
        try {
            return URI.create(requestUri);
        } catch (IllegalArgumentException malformed) {
            return URI.create("/");
        }
    }
}
