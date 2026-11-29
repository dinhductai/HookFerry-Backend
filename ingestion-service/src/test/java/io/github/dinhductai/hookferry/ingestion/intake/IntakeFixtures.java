package io.github.dinhductai.hookferry.ingestion.intake;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Endpoints in the replica and checks of what the intake stored, for the intake tests. */
final class IntakeFixtures {

    static final String ACTIVE_TOKEN = "test-only-active-token-0123456789-abcdefghijk";
    static final String DISABLED_TOKEN = "test-only-disabled-token-0123456789-abcdefgh";
    static final String DELETED_TOKEN = "test-only-deleted-token-0123456789-abcdefghi";
    static final String UNKNOWN_TOKEN = "test-only-unknown-token-0123456789-abcdefghi";

    static final UUID ACTIVE_ENDPOINT = UUID.fromString("2a000000-0000-4000-8000-000000000001");
    static final UUID DISABLED_ENDPOINT = UUID.fromString("2b000000-0000-4000-8000-000000000002");
    static final UUID DELETED_ENDPOINT = UUID.fromString("2c000000-0000-4000-8000-000000000003");

    private IntakeFixtures() {}

    /** An empty intake and a replica with one ACTIVE, one DISABLED and one DELETED endpoint. */
    static void resetWithThreeEndpoints(JdbcClient jdbc) {
        jdbc.sql("truncate outbox_message, intake_event, endpoint_replica").update();
        insertReplica(jdbc, ACTIVE_ENDPOINT, ACTIVE_TOKEN, "ACTIVE");
        insertReplica(jdbc, DISABLED_ENDPOINT, DISABLED_TOKEN, "DISABLED");
        insertReplica(jdbc, DELETED_ENDPOINT, DELETED_TOKEN, "DELETED");
    }

    static void insertReplica(JdbcClient jdbc, UUID endpointId, String token, String status) {
        jdbc.sql("""
                        insert into endpoint_replica (endpoint_id, ingest_token_sha256, source_type, status,
                                                      config_version, synced_at)
                        values (:endpointId, :hash, 'GENERIC', :status, 1, :syncedAt)""")
                .param("endpointId", endpointId)
                .param("hash", sha256(token.getBytes(StandardCharsets.UTF_8)))
                .param("status", status)
                .param("syncedAt", OffsetDateTime.ofInstant(Instant.parse("2026-11-29T09:00:00Z"), ZoneOffset.UTC))
                .update();
    }

    static long rows(JdbcClient jdbc, String table) {
        return jdbc.sql("select count(*) from " + table).query(Long.class).single();
    }

    static Map<String, Object> event(JdbcClient jdbc, UUID eventId) {
        return jdbc.sql("""
                        select endpoint_id, correlation_id, host(source_ip) as source_ip, query_string,
                               headers::text as headers, content_type, body, body_size, body_sha256
                        from intake_event where event_id = :eventId""").param("eventId", eventId).query().singleRow();
    }

    static Map<String, Object> outboxOf(JdbcClient jdbc, UUID eventId) {
        return jdbc.sql("""
                        select message_type, traceparent, status, publish_attempts
                        from outbox_message where event_id = :eventId""").param("eventId", eventId).query().singleRow();
    }

    static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
