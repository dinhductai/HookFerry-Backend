package io.github.dinhductai.hookferry.delivery.inbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.dinhductai.hookferry.delivery.TestDatabase;
import io.github.dinhductai.hookferry.delivery.TestEvents;
import io.github.dinhductai.hookferry.delivery.event.AcceptedEvent;
import io.github.dinhductai.hookferry.delivery.inbox.AcceptedEventStore.Outcome;
import io.github.dinhductai.hookferry.delivery.inbox.InvalidMessageException.Problem;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.TransactionSystemException;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** One transaction per message, and the three idempotency protections, against a real PostgreSQL. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
class AcceptedEventStoreIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @DynamicPropertySource
    static void dataSource(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
    }

    private static final String DESTINATION = "http://localhost:8099/test-only-destination";

    private final JdbcClient jdbc = TestDatabase.jdbcClient(POSTGRES);

    @Autowired
    private AcceptedEventStore store;

    @BeforeEach
    void emptyTablesAndNoTriggers() {
        jdbc.sql("drop trigger if exists test_only_fail on delivery_run").update();
        jdbc.sql("drop trigger if exists test_only_fail on event").update();
        jdbc.sql("drop trigger if exists test_only_fail_at_commit on delivery_run")
                .update();
        jdbc.sql("truncate delivery_attempt, delivery_run, event, processed_message, endpoint_replica")
                .update();
        jdbc.sql("""
                        create or replace function test_only_fail() returns trigger language plpgsql as $$
                        begin raise exception 'test-only failure'; end $$""").update();
    }

    @Test
    void isCalledThroughItsTransactionalProxy() {
        assertThat(AopUtils.isAopProxy(store)).isTrue();
    }

    @Test
    void storesOneMessageIdOneEventAndOneQueuedInitialRunWithoutAttempts() {
        AcceptedMessage message = message(UUID.randomUUID(), UUID.randomUUID(), new byte[] {1, 2, 3});

        assertThat(store.store(message)).isEqualTo(Outcome.STORED);

        assertThat(counts()).isEqualTo(counts(1, 1, 1, 0));
        assertThat(run(message)).containsEntry("kind", "INITIAL").containsEntry("status", "QUEUED");
    }

    @Test
    void leavesTheDestinationNullWhileTheReplicaLacksTheEndpoint() {
        AcceptedMessage message = message(UUID.randomUUID(), UUID.randomUUID(), new byte[] {1});

        store.store(message);

        assertThat(run(message)).containsEntry("destination_url", null);
    }

    @Test
    void snapshotsTheDestinationTheReplicaHolds() {
        TestEvents.replicate(jdbc, TestEvents.ENDPOINT, "ACTIVE", DESTINATION);
        AcceptedMessage message = message(UUID.randomUUID(), UUID.randomUUID(), new byte[] {1});

        store.store(message);
        jdbc.sql("update endpoint_replica set destination_url = 'http://localhost:8099/test-only-changed'")
                .update();

        assertThat(run(message)).as("a snapshot").containsEntry("destination_url", DESTINATION);
    }

    @Test
    void addsNothingForARepeatedMessage() {
        AcceptedMessage message = message(UUID.randomUUID(), UUID.randomUUID(), new byte[] {1});
        store.store(message);

        assertThat(store.store(message)).isEqualTo(Outcome.DUPLICATE);

        assertThat(counts()).isEqualTo(counts(1, 1, 1, 0));
    }

    @Test
    void refusesTheSameEventUnderAnotherMessageIdAndRollsBackItsId() {
        UUID eventId = UUID.randomUUID();
        store.store(message(UUID.randomUUID(), eventId, new byte[] {1}));

        assertConflict(message(UUID.randomUUID(), eventId, new byte[] {1}), "messageId");

        assertThat(counts()).as("the second message ID is not kept").isEqualTo(counts(1, 1, 1, 0));
    }

    @Test
    void refusesARepeatedMessageThatChangesItsEvent() {
        UUID messageId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        store.store(message(messageId, eventId, new byte[] {1}));

        assertConflict(message(messageId, eventId, new byte[] {2}), "event");

        assertThat(jdbc.sql("select body from event").query(byte[].class).single())
                .as("never overwritten")
                .isEqualTo(new byte[] {1});
    }

    @Test
    void refusesAKnownMessageIdCarryingAnotherEvent() {
        UUID messageId = UUID.randomUUID();
        store.store(message(messageId, UUID.randomUUID(), new byte[] {1}));

        assertConflict(message(messageId, UUID.randomUUID(), new byte[] {1}), "messageId");

        assertThat(counts()).isEqualTo(counts(1, 1, 1, 0));
    }

    @Test
    void rollsBackTheMessageIdAndTheEventWhenTheRunInsertFails() {
        jdbc.sql("""
                        create trigger test_only_fail before insert on delivery_run for each row
                        execute function test_only_fail()""").update();

        assertThatThrownBy(() -> store.store(message(UUID.randomUUID(), UUID.randomUUID(), new byte[] {1})))
                .isInstanceOf(DataAccessException.class);

        assertThat(counts()).isEqualTo(counts(0, 0, 0, 0));
    }

    @Test
    void rollsBackTheMessageIdWhenTheEventInsertFails() {
        jdbc.sql("""
                        create trigger test_only_fail before insert on event for each row
                        execute function test_only_fail()""").update();

        assertThatThrownBy(() -> store.store(message(UUID.randomUUID(), UUID.randomUUID(), new byte[] {1})))
                .isInstanceOf(DataAccessException.class);

        assertThat(counts()).isEqualTo(counts(0, 0, 0, 0));
    }

    @Test
    void storesNothingWhenTheCommitFails() {
        // A deferred constraint trigger runs at commit, after every statement has succeeded.
        jdbc.sql("""
                        create constraint trigger test_only_fail_at_commit after insert on delivery_run
                        deferrable initially deferred for each row execute function test_only_fail()""").update();

        assertThatThrownBy(() -> store.store(message(UUID.randomUUID(), UUID.randomUUID(), new byte[] {1})))
                .isInstanceOf(TransactionSystemException.class);

        assertThat(counts()).isEqualTo(counts(0, 0, 0, 0));
    }

    private void assertConflict(AcceptedMessage message, String field) {
        assertThatThrownBy(() -> store.store(message)).isInstanceOfSatisfying(InvalidMessageException.class, e -> {
            assertThat(e.problem()).isEqualTo(Problem.CONFLICTING_EVENT);
            assertThat(e.field()).isEqualTo(field);
        });
    }

    private static AcceptedMessage message(UUID messageId, UUID eventId, byte[] body) {
        AcceptedEvent event = TestEvents.accepted(eventId, body);
        return new AcceptedMessage(messageId, event);
    }

    private Map<String, Object> run(AcceptedMessage message) {
        return jdbc.sql("select kind, status, destination_url from delivery_run where event_id = :id")
                .param("id", message.event().eventId())
                .query()
                .singleRow();
    }

    private Map<String, Long> counts() {
        return counts(count("processed_message"), count("event"), count("delivery_run"), count("delivery_attempt"));
    }

    private static Map<String, Long> counts(long messages, long events, long runs, long attempts) {
        return Map.of(
                "processed_message", messages, "event", events, "delivery_run", runs, "delivery_attempt", attempts);
    }

    private long count(String table) {
        return jdbc.sql("select count(*) from " + table).query(Long.class).single();
    }
}
