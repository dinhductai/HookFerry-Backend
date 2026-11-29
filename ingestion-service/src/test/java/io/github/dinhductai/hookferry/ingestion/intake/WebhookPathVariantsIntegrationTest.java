package io.github.dinhductai.hookferry.ingestion.intake;

import static io.github.dinhductai.hookferry.ingestion.intake.IntakeFixtures.rows;
import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import io.github.dinhductai.hookferry.ingestion.TestDatabase;
import java.util.Locale;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Encoded and non-canonical spellings of the webhook path, sent byte for byte over a socket. Tomcat and Spring MVC
 * decode and normalise some of them to the webhook route, so no answer may be built from the raw path.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class WebhookPathVariantsIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @DynamicPropertySource
    static void dataSource(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
    }

    /** A synthetic token no endpoint has: every variant is answered with an error. */
    private static final String TOKEN = "test-only-variant-token-0123456789-abcdefghij";

    private final JdbcClient jdbc = TestDatabase.jdbcClient(POSTGRES);

    @LocalServerPort
    private int port;

    @BeforeEach
    void threeEndpoints() {
        IntakeFixtures.resetWithThreeEndpoints(jdbc);
    }

    @AfterEach
    void nothingWasStored() {
        assertThat(rows(jdbc, "intake_event")).isZero();
        assertThat(rows(jdbc, "outbox_message")).isZero();
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource(delimiter = '|', textBlock = """
            POST | /h%6Foks/{token}
            GET  | /h%6Foks/{token}
            POST | /%68%6F%6F%6B%73/{token}
            POST | /hooks;param=value/{token}
            GET  | /hooks;param=value/{token}
            POST | /hooks/{token};param=value
            POST | //hooks/{token}
            POST | /hooks//{token}
            POST | /./hooks/{token}
            POST | /x/../hooks/{token}
            POST | /HOOKS/{token}
            POST | /hooks/{token}/
            POST | /hooks%2F{token}
            POST | /hooks/{token}%00
            POST | http://localhost/hooks/{token}
            """)
    void neverShowsTheTokenOfAnyPathSpelling(String method, String target, CapturedOutput output) throws Exception {
        String requestTarget = target.replace("{token}", TOKEN);

        RawHttp.Response response = RawHttp.exchange(
                port,
                method + " " + requestTarget + " HTTP/1.1\r\nHost: localhost\r\nContent-Length: 0\r\n"
                        + "Connection: close\r\n",
                new byte[0]);

        assertThat(response.status()).isIn(400, 404, 405);
        if ("application/problem+json".equals(response.header("Content-Type"))) {
            assertThat(JsonPath.<String>read(response.body(), "$.instance")).isIn("/hooks/***", "/");
        } else {
            // Tomcat refuses an encoded slash or a NUL before any servlet runs, with its own fixed HTML page.
            assertThat(response.status()).isEqualTo(400);
        }
        assertThat(response.body()).doesNotContain(TOKEN, TOKEN.toUpperCase(Locale.ROOT));
        assertThat(String.join("\n", response.headerLines())).doesNotContain(TOKEN);
        assertThat(output).doesNotContain(TOKEN);
    }
}
