package io.github.dinhductai.hookferry.management.internalapi;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Reads the configuration epoch (TD-18): a random ID created with Management's database, so a reset or restored
 * database has a new one. It is read inside each answer's transaction, never cached, so it always matches the
 * endpoints it is sent with.
 */
@Repository
class ConfigurationEpoch {

    private final JdbcClient jdbc;

    ConfigurationEpoch(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    UUID current() {
        return jdbc.sql("select epoch from configuration_epoch")
                .query(UUID.class)
                .single();
    }
}
