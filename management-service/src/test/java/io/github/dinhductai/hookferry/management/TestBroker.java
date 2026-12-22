package io.github.dinhductai.hookferry.management;

import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import java.io.IOException;
import java.util.concurrent.TimeoutException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * A throwaway RabbitMQ for one integration test class: the image of the local stack, {@code
 * rabbitmq:4.4.1-management-alpine}, pinned by the same digest as Ingestion's tests. The login is a fixed dummy, not
 * a secret. Tests never connect to the local Compose broker.
 */
public final class TestBroker {

    public static final String VIRTUAL_HOST = "hookferry-test";

    private static final DockerImageName RABBITMQ_4_4_1_MANAGEMENT_ALPINE =
            DockerImageName.parse("rabbitmq@sha256:b5a3e82ef53a56a0dc58584ccc9dac4bcf475078475fe023c13ed8abe26a7aae");
    private static final String USER = "test-only-broker-user";
    private static final String PASSWORD = "test-only-broker-password";

    private TestBroker() {}

    public static RabbitMQContainer newContainer() {
        return new RabbitMQContainer(RABBITMQ_4_4_1_MANAGEMENT_ALPINE)
                .withAdminUser(USER)
                .withAdminPassword(PASSWORD)
                .withEnv("RABBITMQ_DEFAULT_VHOST", VIRTUAL_HOST);
    }

    public static void registerConnection(RabbitMQContainer broker, DynamicPropertyRegistry registry) {
        registry.add("spring.rabbitmq.host", broker::getHost);
        registry.add("spring.rabbitmq.port", broker::getAmqpPort);
        registry.add("spring.rabbitmq.username", () -> USER);
        registry.add("spring.rabbitmq.password", () -> PASSWORD);
        registry.add("spring.rabbitmq.virtual-host", () -> VIRTUAL_HOST);
    }

    /** A plain client connection, outside Spring, to arrange queues and read messages as they are on the wire. */
    public static Connection directConnection(RabbitMQContainer broker) throws IOException, TimeoutException {
        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(broker.getHost());
        factory.setPort(broker.getAmqpPort());
        factory.setUsername(USER);
        factory.setPassword(PASSWORD);
        factory.setVirtualHost(VIRTUAL_HOST);
        return factory.newConnection();
    }
}
