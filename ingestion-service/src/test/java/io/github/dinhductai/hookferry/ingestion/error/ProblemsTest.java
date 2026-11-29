package io.github.dinhductai.hookferry.ingestion.error;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.dinhductai.hookferry.ingestion.correlation.CorrelationIdFilter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;

class ProblemsTest {

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @ParameterizedTest
    @CsvSource({
        "/hooks/test-only-secret-token, /hooks/***",
        "/hooks/test-only-secret-token/extra, /hooks/***",
        "/hooks/, /hooks/***",
        "/actuator/health, /actuator/health",
        "/hooks, /hooks"
    })
    void redactsTheTokenOfAWebhookPath(String requestUri, String instance) {
        assertThat(Problems.instanceFor(requestUri)).hasToString(instance);
    }

    @Test
    void answersWithItsOwnContentTypeTheCorrelationIdAndAStableType() {
        MDC.put(CorrelationIdFilter.MDC_KEY, "problem-1");

        ResponseEntity<ProblemDetail> response = Problems.response(
                HttpStatus.PAYLOAD_TOO_LARGE, "payload-too-large", "Too large.", "/hooks/test-only-secret-token");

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
        ProblemDetail problem = Problems.complete(ProblemDetail.forStatus(405), "/hooks/test-only-secret-token");

        assertThat(problem.getType()).hasToString("urn:hookferry:problem:method-not-allowed");
        assertThat(problem.getInstance()).hasToString("/hooks/***");
    }
}
