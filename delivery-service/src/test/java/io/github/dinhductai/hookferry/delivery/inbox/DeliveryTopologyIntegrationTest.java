package io.github.dinhductai.hookferry.delivery.inbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.GetResponse;
import io.github.dinhductai.hookferry.contracts.Messaging;
import io.github.dinhductai.hookferry.delivery.TestBroker;
import io.github.dinhductai.hookferry.delivery.TestDatabase;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;

/** Delivery's topology on a broker where Ingestion has never run, declared when Delivery's first connection opens. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
class DeliveryTopologyIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @Container
    static final RabbitMQContainer BROKER = TestBroker.newContainer();

    @DynamicPropertySource
    static void connections(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
        TestBroker.registerConnection(BROKER, registry);
    }

    @Autowired
    private RabbitTemplate rabbit;

    @BeforeEach
    void openAConnection() {
        rabbit.execute(channel -> null);
    }

    @Test
    void declaresDurableExchangesAndClassicQueuesWithTheirDeadLetterSettings() throws Exception {
        String exchanges = rabbitmqctl("list_exchanges", "name", "type", "durable");
        String queues = rabbitmqctl("list_queues", "name", "durable", "arguments");
        String bindings = rabbitmqctl("list_bindings", "source_name", "destination_name", "routing_key");

        assertThat(exchanges.lines()).contains("hookferry.events\ttopic\ttrue").contains("hookferry.dlx\tdirect\ttrue");
        assertThat(queues.lines().filter(line -> line.startsWith("delivery.events\t")))
                .singleElement()
                .satisfies(line -> assertThat(line)
                        .contains("\ttrue\t")
                        .contains("{\"x-dead-letter-exchange\",\"hookferry.dlx\"}")
                        .contains("{\"x-dead-letter-routing-key\",\"delivery.events\"}")
                        .contains("{\"x-queue-type\",\"classic\"}"));
        assertThat(queues.lines().filter(line -> line.startsWith("delivery.events.dlq\t")))
                .singleElement()
                .satisfies(line -> assertThat(line).contains("\ttrue\t").contains("{\"x-queue-type\",\"classic\"}"));
        assertThat(bindings.lines())
                .contains("hookferry.events\tdelivery.events\tevent.*")
                .contains("hookferry.dlx\tdelivery.events.dlq\tdelivery.events");
    }

    @Test
    void declaresTheEventsExchangeExactlyAsIngestionDoes() throws Exception {
        try (Connection direct = TestBroker.directConnection(BROKER)) {
            Channel channel = direct.createChannel();

            // Ingestion's declaration: a different one would close the channel with 406 PRECONDITION_FAILED.
            channel.exchangeDeclare(Messaging.EVENTS_EXCHANGE, "topic", true);

            assertThat(channel.isOpen()).isTrue();
        }
    }

    @Test
    void deadLettersARefusedMessageToTheDeadLetterQueue() throws Exception {
        try (Connection direct = TestBroker.directConnection(BROKER)) {
            Channel channel = direct.createChannel();
            channel.queuePurge(Messaging.DELIVERY_EVENTS_QUEUE);
            channel.queuePurge(Messaging.DELIVERY_EVENTS_DEAD_LETTER_QUEUE);
            AMQP.BasicProperties persistent = new AMQP.BasicProperties.Builder()
                    .messageId("test-only-message")
                    .deliveryMode(2)
                    .build();
            channel.basicPublish(
                    Messaging.EVENTS_EXCHANGE,
                    "event.accepted",
                    persistent,
                    "test-only".getBytes(StandardCharsets.UTF_8));
            GetResponse delivered = awaitMessage(channel, Messaging.DELIVERY_EVENTS_QUEUE);

            channel.basicNack(delivered.getEnvelope().getDeliveryTag(), false, false);

            GetResponse deadLetter = awaitMessage(channel, Messaging.DELIVERY_EVENTS_DEAD_LETTER_QUEUE);
            assertThat(deadLetter.getProps().getMessageId()).isEqualTo("test-only-message");
            assertThat(deadLetter.getProps().getDeliveryMode()).isEqualTo(2);
            assertThat(deadLetter.getEnvelope().getRoutingKey()).isEqualTo(Messaging.DELIVERY_EVENTS_QUEUE);
            assertThat(deadLetter.getProps().getHeaders()).containsKey("x-death");
        }
    }

    private static GetResponse awaitMessage(Channel channel, String queue) throws Exception {
        for (int attempt = 0; attempt < 100; attempt++) {
            GetResponse response = channel.basicGet(queue, false);
            if (response != null) {
                return response;
            }
            Thread.onSpinWait();
        }
        throw new AssertionError("No message in " + queue);
    }

    private static String rabbitmqctl(String command, String... columns) throws Exception {
        String[] arguments = new String[columns.length + 5];
        arguments[0] = command;
        arguments[1] = "-p";
        arguments[2] = TestBroker.VIRTUAL_HOST;
        arguments[3] = "--quiet";
        arguments[4] = "--no-table-headers";
        System.arraycopy(columns, 0, arguments, 5, columns.length);
        return TestBroker.rabbitmqctl(BROKER, arguments);
    }
}
