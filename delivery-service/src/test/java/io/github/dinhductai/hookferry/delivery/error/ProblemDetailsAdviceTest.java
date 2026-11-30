package io.github.dinhductai.hookferry.delivery.error;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** Which failures are a 503 and which a 500, and that neither the answer nor the log repeats a message. */
@ExtendWith(OutputCaptureExtension.class)
class ProblemDetailsAdviceTest {

    private static final String SECRET = "test-only-secret-in-a-message";

    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new FailingController())
            .setControllerAdvice(new ProblemDetailsAdvice())
            .build();

    @ParameterizedTest
    @CsvSource({
        "no-connection, 503, storage-unavailable",
        "no-transaction, 503, storage-unavailable",
        "connection-lost, 503, storage-unavailable",
        "query-timeout, 503, storage-unavailable",
        "bad-sql, 500, internal-server-error",
        "constraint, 500, internal-server-error",
        "bug, 500, internal-server-error"
    })
    void answersAnUnavailableDatabaseWith503AndEverythingElseWith500(
            String failure, int status, String type, CapturedOutput output) throws Exception {
        mvc.perform(get("/test-only/fail/" + failure).accept(MediaType.APPLICATION_JSON))
                .andExpect(status().is(status))
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.type").value("urn:hookferry:problem:" + type))
                .andExpect(jsonPath("$.instance").value("/"))
                .andExpect(content().string(not(containsString(SECRET))));

        assertThat(output.getOut()).contains("\"errorType\"").doesNotContain(SECRET);
    }

    @Test
    void answersAClientThatAcceptsNoJsonWithTheProblemAnyway() throws Exception {
        mvc.perform(get("/test-only/fail/bug").accept(MediaType.TEXT_HTML))
                .andExpect(status().is(500))
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON));
    }

    @RestController
    static class FailingController {

        @GetMapping("/test-only/fail/{failure}")
        String fail(@PathVariable String failure) {
            throw switch (failure) {
                case "no-connection" -> new CannotGetJdbcConnectionException(SECRET, sqlFailure());
                case "no-transaction" -> new CannotCreateTransactionException(SECRET, sqlFailure());
                case "connection-lost" -> new TransientDataAccessResourceException(SECRET, sqlFailure());
                case "query-timeout" -> new QueryTimeoutException(SECRET, sqlFailure());
                case "bad-sql" -> new BadSqlGrammarException("test-only", "select " + SECRET, sqlFailure());
                case "constraint" -> new DataIntegrityViolationException(SECRET);
                default -> new IllegalStateException(SECRET);
            };
        }

        private static SQLException sqlFailure() {
            return new SQLException(SECRET, "08006");
        }
    }
}
