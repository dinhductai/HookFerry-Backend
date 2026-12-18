package io.github.dinhductai.hookferry.ingestion.status;

import java.time.OffsetDateTime;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Reads the outbox's PENDING records, through the partial index {@code outbox_pending}. */
@Repository
class IngestionStatusRepository {

    private static final String PENDING = """
            select count(*) as pending_count, min(created_at) as oldest_created_at
            from outbox_message
            where status = 'PENDING'
            """;

    private final JdbcClient jdbc;

    IngestionStatusRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    IngestionStatus pending() {
        return jdbc.sql(PENDING)
                .query((row, rowNumber) -> {
                    OffsetDateTime oldest = row.getObject("oldest_created_at", OffsetDateTime.class);
                    return new IngestionStatus(
                            row.getLong("pending_count"), oldest == null ? null : oldest.toInstant());
                })
                .single();
    }
}
