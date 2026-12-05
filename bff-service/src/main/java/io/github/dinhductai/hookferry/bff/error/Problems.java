package io.github.dinhductai.hookferry.bff.error;

import io.github.dinhductai.hookferry.bff.correlation.CorrelationIdFilter;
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
 * RFC 9457 Problem Details in HookFerry's form, as Delivery writes them: a stable {@code type} of
 * {@code urn:hookferry:problem:<code>}, the status, title and detail, the request's {@code correlationId}, and a fixed
 * {@code instance}.
 *
 * <p>Nothing in a problem comes from the request: the detail never repeats a parameter, and the instance is chosen by
 * the route Spring MVC matched, never taken from the path the client sent. It is {@value #EVENTS_PATH} for the routes
 * relayed to Delivery's query API, as Delivery itself would answer, and {@code /} for anything else.
 *
 * <p>Every response sets its content type itself. Spring MVC then skips content negotiation, so a client whose
 * {@code Accept} header excludes JSON still gets the problem rather than a second error.
 */
final class Problems {

    static final String CORRELATION_ID = "correlationId";

    static final String EVENTS_PATH = "/api/delivery/events";

    private static final URI EVENTS_INSTANCE = URI.create(EVENTS_PATH);
    private static final URI OTHER_INSTANCE = URI.create("/");

    private static final String TYPE_PREFIX = "urn:hookferry:problem:";
    private static final URI NO_TYPE = URI.create("about:blank");

    private Problems() {}

    /**
     * A problem with HookFerry's type {@code urn:hookferry:problem:<code>}.
     *
     * @param detail a fixed sentence; never a value taken from the request or an exception
     */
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
        // Always set: otherwise Spring MVC fills in the raw request path.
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

    /**
     * Decided by the route Spring MVC matched, never by the path the client sent: the list's route, or the event's
     * route under it, whatever its variable's pattern.
     */
    static URI instanceFor(@Nullable HttpServletRequest request) {
        Object route = request == null ? null : request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        return route instanceof String pattern && (pattern.equals(EVENTS_PATH) || pattern.startsWith(EVENTS_PATH + "/"))
                ? EVENTS_INSTANCE
                : OTHER_INSTANCE;
    }
}
