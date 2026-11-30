package io.github.dinhductai.hookferry.delivery.inbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import io.github.dinhductai.hookferry.contracts.Messaging;
import io.github.dinhductai.hookferry.delivery.DeliveryServiceApplication;
import io.github.dinhductai.hookferry.delivery.TestBroker;
import io.github.dinhductai.hookferry.delivery.TestDatabase;
import java.nio.charset.StandardCharsets;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.NestedExceptionUtils;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;

/**
 * A {@code delivery.events} that already exists with other arguments, here declared by hand without its dead-letter
 * settings: the consumer must not consume from it, and the queue must stay as it is, messages included.
 */
@Testcontainers
class IncompatibleQueueIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @Container
    static final RabbitMQContainer BROKER = TestBroker.newContainer();

    @Test
    void refusesToStartAndLeavesTheQueueAndItsMessagesAlone() throws Exception {
        try (Connection direct = TestBroker.directConnection(BROKER)) {
            Channel channel = direct.createChannel();
            channel.queueDeclare(Messaging.DELIVERY_EVENTS_QUEUE, true, false, false, null);
            channel.basicPublish(
                    "",
                    Messaging.DELIVERY_EVENTS_QUEUE,
                    new AMQP.BasicProperties.Builder().deliveryMode(2).build(),
                    "test-only".getBytes(StandardCharsets.UTF_8));
        }

        assertThatThrownBy(this::startAndStop)
                .extracting(NestedExceptionUtils::getMostSpecificCause)
                .extracting(Throwable::getMessage)
                .asString()
                .contains("PRECONDITION_FAILED", "x-dead-letter-exchange");

        String queues = TestBroker.rabbitmqctl(
                BROKER,
                "list_queues",
                "-p",
                TestBroker.VIRTUAL_HOST,
                "--quiet",
                "--no-table-headers",
                "name",
                "messages",
                "arguments");
        assertThat(queues.lines().filter(line -> line.startsWith(Messaging.DELIVERY_EVENTS_QUEUE + "\t")))
                .as("not deleted, purged or declared again")
                .singleElement()
                .satisfies(line -> assertThat(line)
                        .startsWith(Messaging.DELIVERY_EVENTS_QUEUE + "\t1\t")
                        .doesNotContain("x-dead-letter-exchange"));
    }

    private void startAndStop() {
        String[] arguments = Stream.of(
                        TestDatabase.dataSourceArguments(POSTGRES),
                        TestBroker.connectionArguments(BROKER),
                        new String[] {"--server.port=0", "--hookferry.consumer.auto-startup=true"})
                .flatMap(Stream::of)
                .toArray(String[]::new);
        try (ConfigurableApplicationContext ignored =
                new SpringApplicationBuilder(DeliveryServiceApplication.class).run(arguments)) {
            // Started; closing it ends the test's run.
        }
    }
}
