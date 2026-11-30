package io.github.dinhductai.hookferry.delivery.inbox;

import static io.github.dinhductai.hookferry.delivery.inbox.TestMessages.utf8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;

import com.zaxxer.hikari.HikariDataSource;
import io.github.dinhductai.hookferry.contracts.Messaging;
import io.github.dinhductai.hookferry.delivery.TestBroker;
import io.github.dinhductai.hookferry.delivery.TestDatabase;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;

/**
 * What the consumer does when storing fails, against a real RabbitMQ and a real PostgreSQL: the failures are real
 * (triggers, a database that refuses connections, a broker that closes the connection), and only the pause between
 * retries is recorded instead of slept, so the backoff can be checked exactly.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "hookferry.consumer.auto-startup=true")
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class ConsumerFailureIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @Container
    static final RabbitMQContainer BROKER = TestBroker.newContainer();

    @DynamicPropertySource
    static void connections(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
        TestBroker.registerConnection(BROKER, registry);
    }

    /** Records each pause and what the database looked like during it, then waits only briefly. */
    static final class RecordingPause implements RetryPause {

        final List<Duration> pauses = new CopyOnWriteArrayList<>();
        final List<Long> connectionsInUse = new CopyOnWriteArrayList<>();
        volatile HikariDataSource pool;

        @Override
        public void pause(Duration duration) throws InterruptedException {
            pauses.add(duration);
            if (pool != null) {
                connectionsInUse.add((long) pool.getHikariPoolMXBean().getActiveConnections());
                connectionsInUse.add(openTransactions());
            }
            Thread.sleep(20);
        }
    }

    @TestConfiguration
    static class RecordedPauses {
        @Bean
        @Primary
        RecordingPause recordingPause() {
            return new RecordingPause();
        }
    }

    private static final Duration WAIT = Duration.ofSeconds(30);

    private final JdbcClient jdbc = TestDatabase.jdbcClient(POSTGRES);

    @Autowired
    private RabbitTemplate rabbit;

    @Autowired
    private RecordingPause pause;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private CachingConnectionFactory connections;

    @MockitoSpyBean
    private AcceptedEventStore store;

    @BeforeEach
    void emptyTablesNoTriggersNoPauses() throws Exception {
        restoreConnections();
        dropTriggers();
        jdbc.sql("truncate delivery_attempt, delivery_run, event, processed_message, endpoint_replica")
                .update();
        jdbc.sql("""
                        create or replace function test_only_fail() returns trigger language plpgsql as $$
                        begin raise exception 'test-only failure'; end $$""").update();
        purgeDeadLetters();
        pause.pauses.clear();
        pause.connectionsInUse.clear();
        pause.pool = (HikariDataSource) dataSource;
    }

    @AfterEach
    void removeFailures() {
        restoreConnections();
        dropTriggers();
    }

    @Test
    void requeuesWithBackoffWhileTheRunInsertFailsThenStoresTheMessageOnce(CapturedOutput output) throws Exception {
        jdbc.sql("""
                        create trigger test_only_fail before insert on delivery_run for each row
                        execute function test_only_fail()""").update();

        publish(TestMessages.valid(UUID.randomUUID(), UUID.randomUUID(), utf8("{}")));

        await().atMost(WAIT).until(() -> pause.pauses.size() >= 12);
        assertThat(List.copyOf(pause.pauses).subList(0, 12))
                .extracting(Duration::toSeconds)
                .as("1 s, doubling, at most 30 s, without end")
                .containsExactly(1L, 2L, 4L, 8L, 16L, 30L, 30L, 30L, 30L, 30L, 30L, 30L);
        assertThat(counts()).as("each attempt rolled back").isEqualTo(List.of(0L, 0L, 0L));
        assertThat(deadLetters()).isZero();

        jdbc.sql("drop trigger test_only_fail on delivery_run").update();

        await().atMost(WAIT).until(() -> count("delivery_run") == 1 && drained());
        assertThat(counts()).isEqualTo(List.of(1L, 1L, 1L));
        assertThat(output.getOut()).doesNotContain("test-only failure");
    }

    @Test
    void startsTheBackoffAgainAfterAMessageIsStored() throws Exception {
        jdbc.sql("""
                        create trigger test_only_fail before insert on delivery_run for each row
                        execute function test_only_fail()""").update();
        publish(TestMessages.valid(UUID.randomUUID(), UUID.randomUUID(), utf8("{}")));
        await().atMost(WAIT).until(() -> pause.pauses.size() >= 3);
        jdbc.sql("drop trigger test_only_fail on delivery_run").update();
        await().atMost(WAIT).until(() -> count("delivery_run") == 1);
        jdbc.sql("""
                        create trigger test_only_fail before insert on delivery_run for each row
                        execute function test_only_fail()""").update();
        int before = pause.pauses.size();

        publish(TestMessages.valid(UUID.randomUUID(), UUID.randomUUID(), utf8("{}")));

        await().atMost(WAIT).until(() -> pause.pauses.size() > before);
        assertThat(pause.pauses.get(before)).isEqualTo(Duration.ofSeconds(1));
    }

    @Test
    void neverAcknowledgesAMessageWhoseCommitFails() throws Exception {
        jdbc.sql("""
                        create constraint trigger test_only_fail_at_commit after insert on delivery_run
                        deferrable initially deferred for each row execute function test_only_fail()""").update();

        publish(TestMessages.valid(UUID.randomUUID(), UUID.randomUUID(), utf8("{}")));

        await().atMost(WAIT).until(() -> pause.pauses.size() >= 3);
        assertThat(counts()).isEqualTo(List.of(0L, 0L, 0L));
        assertThat(TestBroker.messages(BROKER, Messaging.DELIVERY_EVENTS_QUEUE))
                .as("still in the queue")
                .isEqualTo(1);
        jdbc.sql("drop trigger test_only_fail_at_commit on delivery_run").update();
        await().atMost(WAIT).until(() -> count("delivery_run") == 1 && drained());
        assertThat(deadLetters()).isZero();
    }

    @Test
    void retriesAValidMessageThatAWrongCheckConstraintRejectsUntilTheConstraintIsFixed() throws Exception {
        // A defect in the schema, not in the message: every insert violates it (SQLSTATE 23514, class 23).
        jdbc.sql("alter table event add constraint test_only_wrong_check check (body_size < 0) not valid")
                .update();

        publish(TestMessages.valid(UUID.randomUUID(), UUID.randomUUID(), utf8("{}")));

        await().atMost(WAIT).until(() -> pause.pauses.size() >= 3);
        assertThat(deadLetters()).as("not dead-lettered").isZero();
        assertThat(counts()).isEqualTo(List.of(0L, 0L, 0L));

        jdbc.sql("alter table event drop constraint test_only_wrong_check").update();

        await().atMost(WAIT).until(() -> count("delivery_run") == 1 && drained());
        assertThat(counts()).isEqualTo(List.of(1L, 1L, 1L));
        assertThat(deadLetters()).isZero();
    }

    @Test
    void retriesAValidMessageThatATooNarrowColumnRejectsUntilTheColumnIsWidened() throws Exception {
        // A defect in the schema: the content type no longer fits (SQLSTATE 22001, class 22).
        jdbc.sql("alter table event alter column content_type type varchar(5)").update();

        publish(TestMessages.valid(UUID.randomUUID(), UUID.randomUUID(), utf8("{}")));

        await().atMost(WAIT).until(() -> pause.pauses.size() >= 3);
        assertThat(deadLetters()).as("not dead-lettered").isZero();

        jdbc.sql("alter table event alter column content_type type text").update();

        await().atMost(WAIT).until(() -> count("delivery_run") == 1 && drained());
        assertThat(deadLetters()).isZero();
    }

    @Test
    void holdsNoDatabaseConnectionOrTransactionWhilePausing() throws Exception {
        jdbc.sql("""
                        create trigger test_only_fail before insert on delivery_run for each row
                        execute function test_only_fail()""").update();

        publish(TestMessages.valid(UUID.randomUUID(), UUID.randomUUID(), utf8("{}")));

        await().atMost(WAIT).until(() -> pause.pauses.size() >= 3);
        assertThat(pause.connectionsInUse)
                .as("pool connections in use, then open transactions")
                .containsOnly(0L);
    }

    @Test
    void waitsOutAPostgreSqlOutageWithoutDeadLetteringTheMessage() throws Exception {
        refuseConnections();

        publish(TestMessages.valid(UUID.randomUUID(), UUID.randomUUID(), utf8("{}")));

        await().atMost(WAIT).until(() -> pause.pauses.size() >= 2);
        restoreConnections();
        await().atMost(WAIT).until(() -> count("delivery_run") == 1 && drained());
        assertThat(counts()).isEqualTo(List.of(1L, 1L, 1L));
        assertThat(deadLetters()).isZero();
    }

    @Test
    void storesOnceWhenTheConnectionIsLostBetweenCommitAndAcknowledgement(CapturedOutput output) throws Exception {
        AtomicBoolean first = new AtomicBoolean(true);
        doAnswer(invocation -> {
                    Object outcome = invocation.callRealMethod();
                    if (first.getAndSet(false)) {
                        // Committed. The connection closes before the acknowledgement, which then fails; RabbitMQ
                        // returns the unacknowledged message to the queue.
                        connections.resetConnection();
                    }
                    return outcome;
                })
                .when(store)
                .store(any());

        publish(TestMessages.valid(UUID.randomUUID(), UUID.randomUUID(), utf8("{}")));

        await().atMost(WAIT).until(() -> output.getOut().contains("Message already processed; nothing changed"));
        await().atMost(WAIT).until(() -> drained());
        verify(store, atLeast(2)).store(any());
        assertThat(counts()).isEqualTo(List.of(1L, 1L, 1L));
        assertThat(deadLetters()).isZero();
        assertThat(output.getOut())
                .contains("Settling the message failed; the channel is closed, so RabbitMQ delivers the message again");
    }

    /** Left over by an earlier test only if it failed; once the consumer has declared the queue. */
    private static void purgeDeadLetters() throws Exception {
        await().atMost(WAIT).ignoreExceptions().until(() -> {
            TestBroker.rabbitmqctl(
                    BROKER, "purge_queue", "-p", TestBroker.VIRTUAL_HOST, Messaging.DELIVERY_EVENTS_DEAD_LETTER_QUEUE);
            return true;
        });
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

    private void dropTriggers() {
        jdbc.sql("drop trigger if exists test_only_fail on delivery_run").update();
        jdbc.sql("drop trigger if exists test_only_fail_at_commit on delivery_run")
                .update();
        jdbc.sql("alter table event drop constraint if exists test_only_wrong_check")
                .update();
        jdbc.sql("alter table event alter column content_type type text").update();
    }

    /** Sessions of the service's database in a transaction, other than this check's own. */
    private static long openTransactions() {
        return admin().sql("""
                        select count(*) from pg_stat_activity
                        where datname = :database and state like 'idle in transaction%'""")
                .param("database", POSTGRES.getDatabaseName())
                .query(Long.class)
                .single();
    }

    /** Stops new sessions to the service's database and ends the open ones, as a stopped server would. */
    private static void refuseConnections() {
        JdbcClient admin = admin();
        admin.sql("alter database " + POSTGRES.getDatabaseName() + " with allow_connections false")
                .update();
        admin.sql("select count(pg_terminate_backend(pid)) from pg_stat_activity"
                        + " where datname = :database and pid <> pg_backend_pid()")
                .param("database", POSTGRES.getDatabaseName())
                .query(Long.class)
                .single();
    }

    private static void restoreConnections() {
        admin().sql("alter database " + POSTGRES.getDatabaseName() + " with allow_connections true")
                .update();
    }

    /** A superuser session on the maintenance database, which stays open while the service's database is closed. */
    private static JdbcClient admin() {
        String url = POSTGRES.getJdbcUrl().replace("/" + POSTGRES.getDatabaseName() + "?", "/postgres?");
        return JdbcClient.create(new DriverManagerDataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword()));
    }
}
