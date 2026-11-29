package io.github.dinhductai.hookferry.ingestion.error;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.dinhductai.hookferry.ingestion.correlation.CorrelationIdFilter;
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
    void namesTheWebhookRouteWithoutItsTokenOnlyWhenTheRequestWasRoutedThere() {
        MockHttpServletRequest routed = new MockHttpServletRequest("POST", "/h%6Foks/test-only-secret-token");
        routed.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/hooks/{token}");
        MockHttpServletRequest unrouted = new MockHttpServletRequest("POST", "/hooks/test-only-secret-token");
        MockHttpServletRequest actuator = new MockHttpServletRequest("GET", "/actuator/health");
        actuator.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/actuator/health");

        assertThat(Problems.instanceFor(routed)).hasToString("/hooks/***");
        assertThat(Problems.instanceFor(unrouted))
                .as("an unrouted path is never reflected, even when it looks like a webhook path")
                .hasToString("/");
        assertThat(Problems.instanceFor(actuator)).hasToString("/");
        assertThat(Problems.instanceFor(null)).hasToString("/");
    }

    @Test
    void answersWithItsOwnContentTypeTheCorrelationIdAndAStableType() {
        MDC.put(CorrelationIdFilter.MDC_KEY, "problem-1");

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/hooks/test-only-secret-token");
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/hooks/{token}");

        ResponseEntity<ProblemDetail> response =
                Problems.response(HttpStatus.PAYLOAD_TOO_LARGE, "payload-too-large", "Too large.", request);

        assertThat(response.getStatusCode().value()).isEqualTo(413);
        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        ProblemDetail problem = response.getBody();
        assertThat(problem).isNotNull();
        assertThat(problem.getType()).hasToString("urn:hookferry:problem:payload-too-large");
        assertThat(problem.getInstance()).hasToString("/hooks/***");
        assertThat(problem.getProperties()).containsEntry("correlationId", "problem-1");
    }

    @Test
    void namesTheTypeOfAStandardErrorAfterItsStatus() {
        ProblemDetail problem = Problems.complete(ProblemDetail.forStatus(405), null);

        assertThat(problem.getType()).hasToString("urn:hookferry:problem:method-not-allowed");
        assertThat(problem.getInstance()).hasToString("/");
    }
}
