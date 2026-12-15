package io.github.dinhductai.hookferry.delivery.inbox;

import static io.github.dinhductai.hookferry.delivery.inbox.TestMessages.utf8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.rabbitmq.client.Channel;
import com.zaxxer.hikari.HikariDataSource;
import io.github.dinhductai.hookferry.contracts.Messaging;
import io.github.dinhductai.hookferry.delivery.TestBroker;
import io.github.dinhductai.hookferry.delivery.TestDatabase;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.AdditionalAnswers;
import org.mockito.stubbing.Answer;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.connection.ChannelProxy;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.amqp.rabbit.listener.api.ChannelAwareMessageListener;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;

/**
 * Settlements that fail while the channel stays open, and a consumer stopped during a retry pause, against a real
 * RabbitMQ and PostgreSQL. To make one acknowledgement or refusal fail, the test hands the listener Spring's real
 * cached channel wrapped in a Mockito mock of {@link ChannelProxy} that passes every call through and throws on the
 * first matching settlement: the broker, the channel the listener aborts and the redelivery stay real.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "hookferry.consumer.auto-startup=true")
@Testcontainers
class ConsumerRecoveryIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @Container
    static final RabbitMQContainer BROKER = TestBroker.newContainer();

    @DynamicPropertySource
    static void connections(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
        TestBroker.registerConnection(BROKER, registry);
    }

    /** Records each pause; while {@link #hold} is set, a pause waits for it, as a long backoff would. */
    static final class HeldPause implements RetryPause {

        final List<Duration> pauses = new CopyOnWriteArrayList<>();
        final List<Integer> connectionsInUse = new CopyOnWriteArrayList<>();
        volatile CountDownLatch hold;
        volatile boolean interrupted;
        volatile HikariDataSource pool;

        @Override
        public void pause(Duration duration) throws InterruptedException {
            pauses.add(duration);
            if (pool != null) {
                connectionsInUse.add(pool.getHikariPoolMXBean().getActiveConnections());
            }
            CountDownLatch held = hold;
            if (held == null) {
                Thread.sleep(20);
                return;
            }
            try {
                held.await();
            } catch (InterruptedException e) {
                interrupted = true;
                throw e;
            }
        }
    }

    @TestConfiguration
    static class HeldPauses {
        @Bean
        @Primary
        HeldPause heldPause() {
            return new HeldPause();
        }
    }

    private enum Settlement {
        ACKNOWLEDGE,
        REQUEUE,
        DEAD_LETTER
    }

    private static final Duration WAIT = Duration.ofSeconds(60);

    private final JdbcClient jdbc = TestDatabase.jdbcClient(POSTGRES);
    private final List<ChannelProxy> handedChannels = new CopyOnWriteArrayList<>();
    private final List<Channel> realTargets = new CopyOnWriteArrayList<>();

    @Autowired
    private RabbitTemplate rabbit;

    @Autowired
    @Qualifier("eventAcceptedContainer") private SimpleMessageListenerContainer consumer;

    @Autowired
    private EventAcceptedListener listener;

    @Autowired
    private HeldPause pause;

    @Autowired
    private DataSource dataSource;

    @BeforeEach
    void cleanStart() throws Exception {
        pause.hold = null;
        pause.interrupted = false;
        pause.pauses.clear();
        pause.connectionsInUse.clear();
        pause.pool = (HikariDataSource) dataSource;
        jdbc.sql("drop trigger if exists test_only_fail on delivery_run").update();
        jdbc.sql("truncate delivery_attempt, delivery_run, event, processed_message")
                .update();
        jdbc.sql("""
                        create or replace function test_only_fail() returns trigger language plpgsql as $$
                        begin raise exception 'test-only failure'; end $$""").update();
        await().atMost(WAIT).ignoreExceptions().until(() -> {
            TestBroker.rabbitmqctl(
                    BROKER, "purge_queue", "-p", TestBroker.VIRTUAL_HOST, Messaging.DELIVERY_EVENTS_DEAD_LETTER_QUEUE);
            return true;
        });
    }

    @AfterEach
    void plainListenerAgain() {
        CountDownLatch held = pause.hold;
        pause.hold = null;
        if (held != null) {
            held.countDown();
        }
        jdbc.sql("drop trigger if exists test_only_fail on delivery_run").update();
        consumer.stop();
        consumer.setMessageListener(listener);
        consumer.start();
    }

    @Test
    void closesTheChannelWhenAnAcknowledgementFailsSoTheMessageComesBackAsADuplicate() throws Exception {
        failTheFirst(Settlement.ACKNOWLEDGE);

        publish(TestMessages.valid(UUID.randomUUID(), UUID.randomUUID(), utf8("{}")));

        await().atMost(WAIT).until(() -> handedChannels.size() >= 2 && drained());
        assertThat(counts()).isEqualTo(List.of(1L, 1L, 1L));
        assertThat(deadLetters()).isZero();
        ChannelProxy failed = handedChannels.getFirst();
        verify(failed).basicAck(anyLong(), eq(false));
        verify(failed, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
        verify(failed, never()).basicReject(anyLong(), anyBoolean());
        verify(failed).getTargetChannel();
        assertThat(realTargets.getFirst().isOpen())
                .as("the real underlying channel was aborted")
                .isFalse();
    }

    @Test
    void closesTheChannelWhenARequeueFailsSoTheMessageIsRetriedAndStoredOnceFixed() throws Exception {
        jdbc.sql("""
                        create trigger test_only_fail before insert on delivery_run for each row
                        execute function test_only_fail()""").update();
        failTheFirst(Settlement.REQUEUE);

        publish(TestMessages.valid(UUID.randomUUID(), UUID.randomUUID(), utf8("{}")));

        await().atMost(WAIT).alias("retried after the failed requeue").until(() -> pause.pauses.size() >= 3);
        jdbc.sql("drop trigger test_only_fail on delivery_run").update();
        await().atMost(WAIT).until(() -> count("delivery_run") == 1 && drained());
        assertThat(counts()).isEqualTo(List.of(1L, 1L, 1L));
        assertThat(deadLetters()).isZero();
        ChannelProxy failed = handedChannels.getFirst();
        verify(failed).basicNack(anyLong(), eq(false), eq(true));
        verify(failed, never()).basicAck(anyLong(), anyBoolean());
        assertThat(realTargets.getFirst().isOpen()).isFalse();
    }

    @Test
    void closesTheChannelWhenARefusalFailsSoTheMessageIsRefusedAgain() throws Exception {
        failTheFirst(Settlement.DEAD_LETTER);

        publish(TestMessages.message(UUID.randomUUID(), utf8("test-only, not JSON")));

        await().atMost(WAIT).until(() -> deadLetters() == 1 && drained());
        assertThat(counts()).isEqualTo(List.of(0L, 0L, 0L));
        ChannelProxy failed = handedChannels.getFirst();
        verify(failed).basicNack(anyLong(), eq(false), eq(false));
        verify(failed, never()).basicAck(anyLong(), anyBoolean());
        assertThat(realTargets.getFirst().isOpen()).isFalse();
    }

    @Test
    void returnsTheMessageToTheQueueWhenTheConsumerStopsDuringAPause() throws Exception {
        jdbc.sql("""
                        create trigger test_only_fail before insert on delivery_run for each row
                        execute function test_only_fail()""").update();
        pause.hold = new CountDownLatch(1);

        publish(TestMessages.valid(UUID.randomUUID(), UUID.randomUUID(), utf8("{}")));
        await().atMost(WAIT).until(() -> pause.pauses.size() == 1);

        consumer.stop();

        assertThat(pause.interrupted)
                .as("the container interrupts a pause that outlasts its shutdown timeout")
                .isTrue();
        assertThat(pause.connectionsInUse)
                .as("pool connections in use during the pause")
                .containsOnly(0);
        assertThat(counts()).as("nothing stored").isEqualTo(List.of(0L, 0L, 0L));
        assertThat(deadLetters()).as("not dead-lettered").isZero();
        assertThat(TestBroker.messages(BROKER, Messaging.DELIVERY_EVENTS_QUEUE))
                .as("back in the queue, not acknowledged")
                .isEqualTo(1);

        pause.hold = null;
        jdbc.sql("drop trigger test_only_fail on delivery_run").update();
        consumer.start();

        await().atMost(WAIT).until(() -> count("delivery_run") == 1 && drained());
        assertThat(counts()).isEqualTo(List.of(1L, 1L, 1L));
        assertThat(deadLetters()).isZero();
    }

    /** Hands the listener each delivery's real channel, wrapped so that the first such settlement fails. */
    private void failTheFirst(Settlement settlement) {
        AtomicBoolean failNext = new AtomicBoolean(true);
        consumer.stop();
        consumer.setMessageListener((ChannelAwareMessageListener) (message, channel) -> {
            // The container hands the listener Spring's cached channel; the wrapper keeps that type, so the listener
            // takes its real ChannelProxy path and aborts the real underlying channel.
            ChannelProxy real = (ChannelProxy) channel;
            realTargets.add(real.getTargetChannel());
            ChannelProxy handed = mock(ChannelProxy.class, AdditionalAnswers.delegatesTo(real));
            Answer<Object> failOnce = invocation -> {
                if (failNext.getAndSet(false)) {
                    throw new IOException("test-only settlement failure");
                }
                try {
                    return invocation.getMethod().invoke(channel, invocation.getArguments());
                } catch (InvocationTargetException e) {
                    throw e.getCause();
                }
            };
            switch (settlement) {
                case ACKNOWLEDGE -> doAnswer(failOnce).when(handed).basicAck(anyLong(), anyBoolean());
                case REQUEUE -> doAnswer(failOnce).when(handed).basicNack(anyLong(), anyBoolean(), eq(true));
                case DEAD_LETTER -> doAnswer(failOnce).when(handed).basicNack(anyLong(), anyBoolean(), eq(false));
            }
            handedChannels.add(handed);
            listener.onMessage(message, handed);
        });
        consumer.start();
    }

    private void publish(Message message) {
        rabbit.send(Messaging.EVENTS_EXCHANGE, "event.accepted", message);
    }

    private boolean drained() throws Exception {
        return TestBroker.messages(BROKER, Messaging.DELIVERY_EVENTS_QUEUE) == 0;
    }

    private long deadLetters() throws Exception {
        return TestBroker.messages(BROKER, Messaging.DELIVERY_EVENTS_DEAD_LETTER_QUEUE);
    }

    private List<Long> counts() {
        return List.of(count("processed_message"), count("event"), count("delivery_run"));
    }

    private long count(String table) {
        return jdbc.sql("select count(*) from " + table).query(Long.class).single();
    }
}
