package io.github.dinhductai.hookferry.bff.session;

import static io.github.dinhductai.hookferry.bff.TestKeycloak.send;
import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import io.github.dinhductai.hookferry.bff.BffServiceApplication;
import io.github.dinhductai.hookferry.bff.TestKeycloak;
import io.github.dinhductai.hookferry.bff.TestRedis;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.containers.GenericContainer;

/**
 * Sessions live in Redis, not in the BFF (M1-3): they outlive a restart of the BFF, expire when idle, and when Redis is
 * down the BFF answers 503 or sends the browser to the sign-in page with a code, never a 500.
 *
 * <p>Each test starts its own BFF, so it can stop it or give it a short idle timeout; this class's Redis is its own,
 * so stopping it disturbs no other test class.
 */
class SessionStoreIntegrationTest {

    private static final GenericContainer<?> REDIS = TestRedis.create();

    @BeforeAll
    static void startRedis() {
        REDIS.start();
    }

    @AfterAll
    static void stopRedis() {
        REDIS.stop();
    }

    /** As command-line arguments: the builder's default properties would lose to the configuration files. */
    private static ConfigurableApplicationContext startBff(String idleTimeout) {
        return new SpringApplicationBuilder(BffServiceApplication.class)
                .run(
                        "--server.port=0",
                        "--hookferry.auth.issuer=" + TestKeycloak.issuer(),
                        "--hookferry.auth.client-secret=" + TestKeycloak.CLIENT_SECRET,
                        "--spring.data.redis.host=" + REDIS.getHost(),
                        "--spring.data.redis.port=" + REDIS.getMappedPort(6379),
                        "--spring.data.redis.password=" + TestRedis.PASSWORD,
                        "--spring.session.timeout=" + idleTimeout);
    }

    private static int port(ConfigurableApplicationContext bff) {
        return ((WebServerApplicationContext) bff).getWebServer().getPort();
    }

    @Test
    void aSessionOutlivesARestartOfTheBff() throws Exception {
        String session;
        try (ConfigurableApplicationContext first = startBff("30m")) {
            session = TestKeycloak.signIn(port(first));
        }
        try (ConfigurableApplicationContext second = startBff("30m")) {
            HttpResponse<String> view = send(port(second), "/api/session", session);

            assertThat(view.statusCode()).isEqualTo(200);
            assertThat(JsonPath.<String>read(view.body(), "$.username")).isEqualTo(TestKeycloak.USERNAME);
        }
    }

    @Test
    void anIdleSessionExpires() throws Exception {
        try (ConfigurableApplicationContext bff = startBff("2s")) {
            String session = TestKeycloak.signIn(port(bff));
            assertThat(send(port(bff), "/api/session", session).statusCode()).isEqualTo(200);

            Thread.sleep(3_000);

            assertThat(send(port(bff), "/api/session", session).statusCode()).isEqualTo(401);
        }
    }

    @Test
    void withRedisDownTheApiAnswers503AndTheLoginRedirectsWithACode() throws Exception {
        try (ConfigurableApplicationContext bff = startBff("30m")) {
            String session = TestKeycloak.signIn(port(bff));
            REDIS.getDockerClient().pauseContainerCmd(REDIS.getContainerId()).exec();
            try {
                HttpResponse<String> view = send(port(bff), "/api/session", session);
                assertThat(view.statusCode()).isEqualTo(503);
                assertThat(view.headers().firstValue("Content-Type")).hasValue("application/problem+json");
                assertThat(JsonPath.<String>read(view.body(), "$.type"))
                        .isEqualTo("urn:hookferry:problem:session-store-unavailable");

                HttpResponse<String> login = send(port(bff), "/api/auth/login?returnTo=/", null);
                assertThat(login.statusCode()).isEqualTo(302);
                assertThat(login.headers().firstValue("Location"))
                        .hasValue("http://hookferry.localhost:8080/login?error=session-store-unavailable");

                assertThat(send(port(bff), "/actuator/health/liveness", null).statusCode())
                        .as("Redis is not part of the BFF's liveness")
                        .isEqualTo(200);
                assertThat(send(port(bff), "/actuator/health/readiness", null).statusCode())
                        .as("but of its readiness")
                        .isEqualTo(503);
            } finally {
                REDIS.getDockerClient()
                        .unpauseContainerCmd(REDIS.getContainerId())
                        .exec();
            }
            assertThat(send(port(bff), "/api/session", session).statusCode())
                    .as("the session is back with Redis")
                    .isEqualTo(200);
        }
    }
}
