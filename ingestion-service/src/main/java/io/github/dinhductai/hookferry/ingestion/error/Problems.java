package io.github.dinhductai.hookferry.ingestion.error;

import io.github.dinhductai.hookferry.ingestion.correlation.CorrelationIdFilter;
import jakarta.servlet.http.HttpServletRequest;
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
import org.springframework.web.servlet.HandlerMapping;

/**
 * RFC 9457 Problem Details in HookFerry's form: a stable {@code type} of {@code urn:hookferry:problem:<code>}, the
 * status, title and detail, the request's {@code correlationId}, and a fixed {@code instance}.
 *
 * <p>The instance never comes from the request path. A webhook's path holds its ingest token, and Tomcat and Spring MVC
 * route encoded and non-canonical spellings of it ({@code /h%6Foks/…}, {@code /hooks;x=y/…}) to the webhook handler,
 * so no prefix check on the raw path can be trusted. It is {@code /hooks/***} for a request routed to the webhook
 * route, and {@code /} for anything else.
 *
 * <p>Every response sets its content type itself. Spring MVC then skips content negotiation, so a provider whose
 * {@code Accept} header excludes JSON still gets the answer rather than a 406.
 */
final class Problems {

    static final String CORRELATION_ID = "correlationId";

    /** The webhook controller's route, as Spring MVC records the pattern a request matched. */
    static final String WEBHOOK_ROUTE = "/hooks/{token}";

    static final URI WEBHOOK_INSTANCE = URI.create("/hooks/***");
    static final URI OTHER_INSTANCE = URI.create("/");

    private static final String TYPE_PREFIX = "urn:hookferry:problem:";
    private static final URI NO_TYPE = URI.create("about:blank");

    private Problems() {}

    static ResponseEntity<ProblemDetail> response(
            HttpStatusCode status, String code, @Nullable String detail, @Nullable HttpServletRequest request) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(URI.create(TYPE_PREFIX + code));
        return response(complete(problem, request), new HttpHeaders());
    }

    static ResponseEntity<ProblemDetail> response(ProblemDetail problem, HttpHeaders headers) {
        HttpHeaders withType = new HttpHeaders();
        withType.putAll(headers);
        withType.setContentType(MediaType.APPLICATION_PROBLEM_JSON);
        return new ResponseEntity<>(problem, withType, HttpStatusCode.valueOf(problem.getStatus()));
    }

    /**
     * Completes a problem: a type named after its status unless it has a specific one, the fixed instance, and the
     * correlation ID.
     */
    static ProblemDetail complete(ProblemDetail problem, @Nullable HttpServletRequest request) {
        if (problem.getType() == null || NO_TYPE.equals(problem.getType())) {
            problem.setType(URI.create(TYPE_PREFIX + codeOf(problem.getStatus())));
        }
        // Always set: otherwise Spring MVC fills in the raw request path, token included.
        problem.setInstance(instanceFor(request));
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

    /** Decided by the route Spring MVC matched, never by the path the client sent. */
    static URI instanceFor(@Nullable HttpServletRequest request) {
        Object route = request == null ? null : request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        return WEBHOOK_ROUTE.equals(route) ? WEBHOOK_INSTANCE : OTHER_INSTANCE;
    }
}
