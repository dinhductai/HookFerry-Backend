package io.github.dinhductai.hookferry.management.notification;

import static org.assertj.core.api.Assertions.assertThat;

import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.GetResponse;
import io.github.dinhductai.hookferry.contracts.Messaging;
import io.github.dinhductai.hookferry.contracts.config.EndpointChangedV1;
import io.github.dinhductai.hookferry.management.TestBroker;
import io.github.dinhductai.hookferry.management.TestDatabase;
import io.github.dinhductai.hookferry.management.admin.DeliveryChange;
import io.github.dinhductai.hookferry.management.admin.EndpointService;
import io.github.dinhductai.hookferry.management.admin.ProjectService;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The endpoint.changed relay against a real PostgreSQL and RabbitMQ (M1-5). */
@SpringBootTest
@Testcontainers
class ChangeRelayIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @Container
    static final RabbitMQContainer BROKER = TestBroker.newContainer();

    @DynamicPropertySource
    static void dataSourceAndBroker(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
        TestBroker.registerConnection(BROKER, registry);
    }

    private static final String QUEUE = "test.config";

    @Autowired
    ChangeRelay relay;

    @Autowired
    ProjectService projects;

    @Autowired
    EndpointService endpoints;

    @Autowired
    JdbcClient jdbc;

    @Test
    void aChangeNoQueueTakesStaysAndIsPublishedOnceOneIsBound() throws Exception {
        UUID projectId = projects.create("Shop").id();
        UUID endpointId = endpoints
                .create(projectId, "Orders", "http://localhost/orders", DeliveryChange.NONE)
                .id();

        ChangeRelay.RelayRun unrouted = relay.runOnce();

        assertThat(unrouted.published()).isZero();
        assertThat(unrouted.failed()).isEqualTo(1);
        assertThat(jdbc.sql("select last_error || ' ' || publish_attempts from change_outbox")
                        .query(String.class)
                        .single())
                .isEqualTo("RETURNED 1");

        try (Connection connection = TestBroker.directConnection(BROKER);
                Channel channel = connection.createChannel()) {
            channel.queueDeclare(QUEUE, false, true, true, null);
            channel.queueBind(QUEUE, Messaging.CONFIG_EXCHANGE, Messaging.ENDPOINT_MESSAGES_BINDING_KEY);
            // A fixed past time, not now(): the database's clock runs in Docker's VM and may be ahead of the JVM's,
            // which the relay compares against.
            jdbc.sql("update change_outbox set next_attempt_at = timestamptz '2000-01-01 00:00:00Z'")
                    .update();

            ChangeRelay.RelayRun routed = relay.runOnce();

            assertThat(routed.published()).isEqualTo(1);
            assertThat(jdbc.sql("select count(*) from change_outbox")
                            .query(Long.class)
                            .single())
                    .isZero();
            GetResponse delivered = channel.basicGet(QUEUE, true);
            assertThat(delivered).isNotNull();
            assertThat(delivered.getProps().getType()).isEqualTo(EndpointChangedV1.MESSAGE_TYPE);
            assertThat(delivered.getProps().getDeliveryMode()).isEqualTo(2);
            assertThat(delivered.getEnvelope().getRoutingKey()).isEqualTo(EndpointChangedV1.ROUTING_KEY);
            JsonNode body =
                    JsonMapper.builder().build().readTree(new String(delivered.getBody(), StandardCharsets.UTF_8));
            assertThat(body.get("messageId").asString())
                    .isEqualTo(delivered.getProps().getMessageId());
            assertThat(body.get("endpointId").asString()).isEqualTo(endpointId.toString());
            assertThat(body.get("configVersion").asLong()).isEqualTo(1);
            assertThat(body.get("schemaVersion").asInt()).isEqualTo(1);
            assertThat(body.has("ingestToken")).isFalse();
            assertThat(body.has("destinationUrl")).isFalse();
        }
    }

    @Test
    void backsOffFromOneSecondToAMinute() {
        assertThat(ChangeRelay.delayAfter(1)).isEqualTo(Duration.ofSeconds(1));
        assertThat(ChangeRelay.delayAfter(2)).isEqualTo(Duration.ofSeconds(2));
        assertThat(ChangeRelay.delayAfter(6)).isEqualTo(Duration.ofSeconds(32));
        assertThat(ChangeRelay.delayAfter(7)).isEqualTo(Duration.ofSeconds(60));
        assertThat(ChangeRelay.delayAfter(Integer.MAX_VALUE)).isEqualTo(Duration.ofSeconds(60));
    }
}
