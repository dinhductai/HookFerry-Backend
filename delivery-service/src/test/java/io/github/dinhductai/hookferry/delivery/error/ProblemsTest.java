package io.github.dinhductai.hookferry.delivery.error;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.dinhductai.hookferry.delivery.correlation.CorrelationIdFilter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.HandlerMapping;

class ProblemsTest {

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    void namesTheQueryApiOnlyWhenTheRequestWasRoutedThereAndNeverReflectsThePath() {
        MockHttpServletRequest list = routed("/api/delivery/%65vents", "/api/delivery/events");
        MockHttpServletRequest detail =
                routed("/api/delivery/events/test-only-not-an-id", "/api/delivery/events/{eventId}");
        MockHttpServletRequest unrouted = new MockHttpServletRequest("GET", "/api/delivery/events/test-only-path");
        MockHttpServletRequest actuator = routed("/actuator/health", "/actuator/health");

        assertThat(Problems.instanceFor(list)).hasToString("/api/delivery/events");
        assertThat(Problems.instanceFor(detail)).hasToString("/api/delivery/events");
        assertThat(Problems.instanceFor(unrouted)).hasToString("/");
        assertThat(Problems.instanceFor(actuator)).hasToString("/");
        assertThat(Problems.instanceFor(null)).hasToString("/");
    }

    @Test
    void answersWithItsOwnContentTypeTheCorrelationIdAndAStableType() {
        MDC.put(CorrelationIdFilter.MDC_KEY, "problem-1");

        ResponseEntity<ProblemDetail> response = Problems.response(
                HttpStatus.NOT_FOUND,
                "event-not-found",
                "No event with this ID is stored.",
                routed("/api/delivery/events/x", "/api/delivery/events/{eventId}"));

        assertThat(response.getStatusCode().value()).isEqualTo(404);
        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        ProblemDetail problem = response.getBody();
        assertThat(problem).isNotNull();
        assertThat(problem.getType()).hasToString("urn:hookferry:problem:event-not-found");
        assertThat(problem.getInstance()).hasToString("/api/delivery/events");
        assertThat(problem.getProperties()).containsEntry("correlationId", "problem-1");
    }

    @Test
    void namesTheTypeOfAStandardErrorAfterItsStatus() {
        ProblemDetail problem = Problems.complete(ProblemDetail.forStatus(405), null);

        assertThat(problem.getType()).hasToString("urn:hookferry:problem:method-not-allowed");
        assertThat(problem.getInstance()).hasToString("/");
    }

    private static MockHttpServletRequest routed(String path, String route) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, route);
        return request;
    }
}
