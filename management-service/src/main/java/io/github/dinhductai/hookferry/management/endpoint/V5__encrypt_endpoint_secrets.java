package io.github.dinhductai.hookferry.management.endpoint;

import io.github.dinhductai.hookferry.management.secrets.SecretBox;
import io.github.dinhductai.hookferry.management.security.Sha256;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import org.springframework.stereotype.Component;

/**
 * Encrypts the ingest tokens and destinations already stored (M1-8, ADR 0014), in the same transaction as the schema
 * change. A Java migration, because it needs the installation key; Spring Boot hands Flyway every such bean.
 *
 * <ul>
 *   <li>{@code ingest_token} becomes text, and {@code ingest_token_sha256}, unique, replaces its unique constraint.
 *   <li>{@code destination_digest} is the destination's keyed digest, so a change is found without decrypting.
 *   <li>Both encrypted columns must hold encrypted values from then on.
 * </ul>
 *
 * <p>It cannot be undone: going back to an earlier version means restoring the backup taken before the upgrade.
 */
@Component
public class V5__encrypt_endpoint_secrets extends BaseJavaMigration {

    private final SecretBox secretBox;

    public V5__encrypt_endpoint_secrets(SecretBox secretBox) {
        this.secretBox = secretBox;
    }

    @Override
    public void migrate(Context context) throws SQLException {
        Connection connection = context.getConnection();
        try (Statement statement = connection.createStatement()) {
            statement.execute("""
                    alter table endpoint
                        drop constraint endpoint_ingest_token_key,
                        alter column ingest_token type text,
                        add column ingest_token_sha256 bytea,
                        add column destination_digest  bytea
                    """);
        }
        try (Statement select = connection.createStatement();
                ResultSet rows = select.executeQuery("select id, ingest_token, destination_url from endpoint");
                PreparedStatement update = connection.prepareStatement("""
                        update endpoint
                        set ingest_token = ?, ingest_token_sha256 = ?, destination_url = ?, destination_digest = ?
                        where id = ?
                        """)) {
            while (rows.next()) {
                UUID id = rows.getObject("id", UUID.class);
                String token = rows.getString("ingest_token");
                String destination = rows.getString("destination_url");
                update.setString(1, secretBox.encrypt(token, EndpointRepository.ingestTokenContext(id)));
                update.setBytes(2, Sha256.digest(token));
                update.setString(3, secretBox.encrypt(destination, EndpointRepository.destinationContext(id)));
                update.setBytes(4, secretBox.digest(destination));
                update.setObject(5, id);
                update.executeUpdate();
            }
        }
        try (Statement statement = connection.createStatement()) {
            statement.execute("""
                    alter table endpoint
                        alter column ingest_token_sha256 set not null,
                        alter column destination_digest  set not null,
                        add constraint endpoint_ingest_token_sha256_key unique (ingest_token_sha256),
                        add constraint endpoint_ingest_token_encrypted check (ingest_token like 'hfenc1:%'),
                        add constraint endpoint_destination_url_encrypted check (destination_url like 'hfenc1:%')
                    """);
        }
    }
}
