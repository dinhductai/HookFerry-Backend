package io.github.dinhductai.hookferry.management.security;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.InsufficientAuthenticationException;

class ProblemDetailsSecurityHandlerTest {

    /** A resolver that cannot handle the exception, as when the problem cannot be written. */
    private final ProblemDetailsSecurityHandler handler =
            new ProblemDetailsSecurityHandler((request, response, handlerObject, exception) -> null);

    private final MockHttpServletRequest request = new MockHttpServletRequest("GET", "/internal/v1/delivery/endpoints");
    private final MockHttpServletResponse response = new MockHttpServletResponse();

    @Test
    void stillAnswers401WhenTheProblemCannotBeWritten() throws Exception {
        handler.commence(request, response, new InsufficientAuthenticationException("no token"));

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.isCommitted()).isTrue();
    }

    @Test
    void stillAnswers403WhenTheProblemCannotBeWritten() throws Exception {
        handler.handle(request, response, new AccessDeniedException("no rule"));

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.isCommitted()).isTrue();
    }
}
