package io.github.dinhductai.hookferry.delivery;

import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import java.io.IOException;
import java.util.concurrent.TimeoutException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * A throwaway RabbitMQ for one integration test class, as in Ingestion's tests. Tests never connect to the local
 * Compose broker.
 *
 * <p>It is the image of the local stack in {@code deploy/docker-compose.yml}, {@code rabbitmq:4.4.1-management-alpine},
 * pinned by the same multi-platform digest, with its own user and virtual host as in Compose. The login is a fixed
 * dummy, not a secret.
 */
public final class TestBroker {

    public static final String VIRTUAL_HOST = "hookferry-test";

    private static final DockerImageName RABBITMQ_4_4_1_MANAGEMENT_ALPINE =
            DockerImageName.parse("rabbitmq@sha256:ad4bab5e9f3a2651ef2e0533721e5a52864e884e27986c4e02967ebd7e96f387");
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

    /** Command-line arguments that point an application started by a test at this broker. */
    public static String[] connectionArguments(RabbitMQContainer broker) {
        return new String[] {
            "--spring.rabbitmq.host=" + broker.getHost(),
            "--spring.rabbitmq.port=" + broker.getAmqpPort(),
            "--spring.rabbitmq.username=" + USER,
            "--spring.rabbitmq.password=" + PASSWORD,
            "--spring.rabbitmq.virtual-host=" + VIRTUAL_HOST
        };
    }

    /** A plain client connection, outside Spring, to arrange the topology and read messages as they are on the wire. */
    public static Connection directConnection(RabbitMQContainer broker) throws IOException, TimeoutException {
        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(broker.getHost());
        factory.setPort(broker.getAmqpPort());
        factory.setUsername(USER);
        factory.setPassword(PASSWORD);
        factory.setVirtualHost(VIRTUAL_HOST);
        return factory.newConnection("test");
    }

    /**
     * All of a queue's messages, ready and unacknowledged, as RabbitMQ counts them; 0 means every message was
     * acknowledged or refused.
     */
    public static long messages(RabbitMQContainer broker, String queue) throws IOException, InterruptedException {
        String rows = rabbitmqctl(
                broker, "list_queues", "-p", VIRTUAL_HOST, "--quiet", "--no-table-headers", "name", "messages");
        return rows.lines()
                .map(line -> line.trim().split("\\s+"))
                .filter(columns -> columns.length == 2 && columns[0].equals(queue))
                .mapToLong(columns -> Long.parseLong(columns[1]))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("No queue " + queue));
    }

    /** Closes every client connection, as a network failure would; clients see their channels closed. */
    public static void closeAllConnections(RabbitMQContainer broker) throws IOException, InterruptedException {
        rabbitmqctl(broker, "close_all_connections", "test-only: connection lost");
    }

    /**
     * Stops RabbitMQ inside the running container: it closes every connection, and its port refuses new ones until
     * {@link #startBrokerApp}. The container, its port and its data stay.
     */
    public static void stopBrokerApp(RabbitMQContainer broker) throws IOException, InterruptedException {
        rabbitmqctl(broker, "stop_app");
    }

    /** Starts RabbitMQ again after {@link #stopBrokerApp}; it returns once the broker accepts connections. */
    public static void startBrokerApp(RabbitMQContainer broker) throws IOException, InterruptedException {
        rabbitmqctl(broker, "start_app");
        rabbitmqctl(broker, "await_startup");
    }

    /** rabbitmqctl's standard output; fails if the command does. */
    public static String rabbitmqctl(RabbitMQContainer broker, String... arguments)
            throws IOException, InterruptedException {
        String[] command = new String[arguments.length + 1];
        command[0] = "rabbitmqctl";
        System.arraycopy(arguments, 0, command, 1, arguments.length);
        ExecResult result = broker.execInContainer(command);
        if (result.getExitCode() != 0) {
            throw new IllegalStateException("rabbitmqctl " + arguments[0] + " failed: " + result.getStderr());
        }
        return result.getStdout();
    }
}
