package io.github.dinhductai.hookferry.delivery;

import io.github.dinhductai.hookferry.delivery.event.AcceptedEvent;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Accepted events and replica rows for Delivery's tests. Every value is synthetic. */
public final class TestEvents {

    public static final UUID ENDPOINT = UUID.fromString("5a000000-0000-4000-8000-000000000001");
    public static final Instant RECEIVED = Instant.parse("2026-11-30T09:00:00.123456Z");

    private TestEvents() {}

    public static AcceptedEvent accepted(UUID eventId, byte[] body) {
        return new AcceptedEvent(
                eventId,
                ENDPOINT,
                RECEIVED,
                "test-correlation_1",
                address("2001:db8::7"),
                "q=1&q=2",
                List.of(
                        List.of("Content-Type", "application/octet-stream"),
                        List.of("X-Test-Only", "first"),
                        List.of("X-Test-Only", "second")),
                "application/octet-stream",
                body,
                sha256(body));
    }

    public static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static InetAddress address(String literal) {
        try {
            return InetAddress.getByName(literal);
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException(e);
        }
    }

    /** Puts an endpoint into Delivery's replica, as the reconciler would. */
    public static void replicate(JdbcClient jdbc, UUID endpointId, String status, String destinationUrl) {
        jdbc.sql("""
                        insert into endpoint_replica (endpoint_id, project_id, name, status, destination_url,
                                                      destination_digest, config_version, synced_at)
                        values (:endpointId, :projectId, 'test-only endpoint', :status, :destinationUrl, :digest, 1,
                                :syncedAt)""")
                .param("endpointId", endpointId)
                .param("projectId", UUID.fromString("5b000000-0000-4000-8000-000000000002"))
                .param("status", status)
                .param("destinationUrl", TestSecrets.replicaDestination(endpointId, destinationUrl))
                .param("digest", TestSecrets.digest(destinationUrl))
                .param("syncedAt", OffsetDateTime.of(2026, 11, 30, 8, 0, 0, 0, ZoneOffset.UTC))
                .update();
    }
}
