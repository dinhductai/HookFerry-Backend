package io.github.dinhductai.hookferry.bff.error;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** An unexpected failure is a 500 whose answer and log repeat none of its messages. */
@ExtendWith(OutputCaptureExtension.class)
class ProblemDetailsAdviceTest {

    private static final String SECRET = "test-only-secret-in-a-message";

    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new FailingController())
            .setControllerAdvice(new ProblemDetailsAdvice())
            .build();

    @Test
    void answersAnUnexpectedFailureWith500AndRepeatsNoMessage(CapturedOutput output) throws Exception {
        mvc.perform(get("/test-only/fail").accept(MediaType.APPLICATION_JSON))
                .andExpect(status().is(500))
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.type").value("urn:hookferry:problem:internal-server-error"))
                .andExpect(jsonPath("$.instance").value("/"))
                .andExpect(content().string(not(containsString(SECRET))));

        assertThat(output.getOut()).contains("Request failed").doesNotContain(SECRET);
    }

    @Test
    void answersAClientThatAcceptsNoJsonWithTheProblemAnyway() throws Exception {
        mvc.perform(get("/test-only/fail").accept(MediaType.TEXT_HTML))
                .andExpect(status().is(500))
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON));
    }

    @RestController
    static class FailingController {

        @GetMapping("/test-only/fail")
        String fail() {
            throw new IllegalStateException(SECRET, new IllegalArgumentException(SECRET));
        }
    }
}
