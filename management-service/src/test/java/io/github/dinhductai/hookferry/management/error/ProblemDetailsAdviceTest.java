package io.github.dinhductai.hookferry.management.error;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.dinhductai.hookferry.management.correlation.CorrelationIdFilter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.http.ProblemDetail;

class ProblemDetailsAdviceTest {

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    void answersAnUnexpectedExceptionWithoutItsDetails() {
        MDC.put(CorrelationIdFilter.MDC_KEY, "unexpected-1");

        ProblemDetail problem = new ProblemDetailsAdvice()
                .unexpected(new IllegalStateException("Connection to db-host:5432 refused for select * from endpoint"));

        assertThat(problem.getStatus()).isEqualTo(500);
        assertThat(problem.getType()).hasToString("urn:hookferry:problem:internal-server-error");
        assertThat(problem.getDetail()).doesNotContain("db-host", "select");
        assertThat(problem.getProperties()).containsEntry("correlationId", "unexpected-1");
    }

    @Test
    void namesTheTypeOfAStandardErrorAfterItsStatus() {
        MDC.put(CorrelationIdFilter.MDC_KEY, "standard-1");

        ProblemDetail problem = Problems.complete(ProblemDetail.forStatus(405));

        assertThat(problem.getType()).hasToString("urn:hookferry:problem:method-not-allowed");
        assertThat(problem.getProperties()).containsEntry("correlationId", "standard-1");
    }
}
