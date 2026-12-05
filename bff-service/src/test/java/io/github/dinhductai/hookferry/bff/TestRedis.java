package io.github.dinhductai.hookferry.bff;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/**
 * Redis for the BFF's tests: the image of the Compose file, pinned by the same index digest, with a password and no
 * persistence, as the stack runs it (M1-3). One container is shared by every test class of the run; a test that stops
 * Redis starts its own with {@link #create()}.
 */
public final class TestRedis {

    /** redis:8.10.3-alpine. Testcontainers refuses a tag together with a digest, so the digest alone. */
    private static final DockerImageName REDIS_8_10_3_ALPINE =
            DockerImageName.parse("redis@sha256:7958cfbb9d152f87dadfbc89f1b0b15938f0b81ff8982feb327476f4911935c3");

    public static final String PASSWORD = "test-only-redis-password";

    private static final GenericContainer<?> SHARED = create();

    private TestRedis() {}

    @SuppressWarnings("resource") // stopped by Testcontainers' Ryuk when the JVM ends, or by the test that owns it
    public static GenericContainer<?> create() {
        return new GenericContainer<>(REDIS_8_10_3_ALPINE)
                .withCommand("redis-server", "--requirepass", PASSWORD, "--save", "", "--appendonly", "no")
                .withExposedPorts(6379)
                .waitingFor(Wait.forLogMessage(".*Ready to accept connections.*", 1));
    }

    /** Starts the shared container if needed and points the BFF at it. */
    public static void register(DynamicPropertyRegistry registry) {
        if (!SHARED.isRunning()) {
            SHARED.start();
        }
        register(registry, SHARED);
    }

    public static void register(DynamicPropertyRegistry registry, GenericContainer<?> redis) {
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
        registry.add("spring.data.redis.password", () -> PASSWORD);
    }
}
