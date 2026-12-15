package io.github.dinhductai.hookferry.delivery.inbox;

import static io.github.dinhductai.hookferry.delivery.inbox.TestMessages.utf8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.github.dinhductai.hookferry.contracts.Messaging;
import io.github.dinhductai.hookferry.delivery.TestBroker;
import io.github.dinhductai.hookferry.delivery.TestDatabase;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;

/**
 * The consumer across broker outages, with a real RabbitMQ whose application is stopped and started inside its
 * container, so its port and data stay.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "hookferry.consumer.auto-startup=true")
@Testcontainers
class ConsumerLifecycleIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @Container
    static final RabbitMQContainer BROKER = TestBroker.newContainer();

    @DynamicPropertySource
    static void connections(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
        TestBroker.registerConnection(BROKER, registry);
    }

    private static final Duration WAIT = Duration.ofSeconds(60);

    private final JdbcClient jdbc = TestDatabase.jdbcClient(POSTGRES);

    @Autowired
    private RabbitTemplate rabbit;

    @Autowired
    @Qualifier("eventAcceptedContainer") private SimpleMessageListenerContainer consumer;

    /** Runs before the service starts: the container is up, RabbitMQ inside it is not. */
    @BeforeAll
    static void stopRabbitMqBeforeTheServiceStarts() throws Exception {
        TestBroker.stopBrokerApp(BROKER);
    }

    @Test
    void startsWithoutRabbitMqAndKeepsPersistentMessagesAcrossBrokerRestarts() throws Exception {
        assertThat(consumer.isRunning()).as("started although RabbitMQ is down").isTrue();

        TestBroker.startBrokerApp(BROKER);
        publish(UUID.randomUUID());
        await().atMost(WAIT).until(() -> count() == 1);

        TestBroker.stopBrokerApp(BROKER);
        TestBroker.startBrokerApp(BROKER);
        publish(UUID.randomUUID());
        await().atMost(WAIT).alias("consumes again after a broker restart").until(() -> count() == 2);

        consumer.stop();
        publish(UUID.randomUUID());
        publish(UUID.randomUUID());
        assertThat(TestBroker.messages(BROKER, Messaging.DELIVERY_EVENTS_QUEUE)).isEqualTo(2);
        TestBroker.stopBrokerApp(BROKER);
        TestBroker.startBrokerApp(BROKER);
        assertThat(TestBroker.messages(BROKER, Messaging.DELIVERY_EVENTS_QUEUE))
                .as("durable queue, persistent messages")
                .isEqualTo(2);
        consumer.start();

        await().atMost(WAIT).until(() -> count() == 4);
        await().atMost(WAIT).until(() -> TestBroker.messages(BROKER, Messaging.DELIVERY_EVENTS_QUEUE) == 0);
    }

    private void publish(UUID eventId) {
        rabbit.send(
                Messaging.EVENTS_EXCHANGE,
                "event.accepted",
                TestMessages.valid(UUID.randomUUID(), eventId, utf8("{}")));
    }

    private long count() {
        return jdbc.sql("select count(*) from event").query(Long.class).single();
    }
}
