package io.github.dinhductai.hookferry.delivery.secrets;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import java.util.function.Function;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import org.springframework.stereotype.Component;

/**
 * Encrypts the destinations already stored (M1-8, ADR 0014), in the replica and in the runs' snapshots, in the same
 * transaction as the schema change. A Java migration, because it needs the installation key; Spring Boot hands Flyway
 * every such bean.
 *
 * <ul>
 *   <li>{@code destination_digest} is each destination's keyed digest: a changed destination cancels queued runs by
 *       comparing digests (M1-5), without decrypting.
 *   <li>Both columns must hold encrypted values from then on. A run's snapshot stays null until Delivery has the
 *       endpoint, with its digest.
 * </ul>
 *
 * <p>It cannot be undone: going back to an earlier version means restoring the backup taken before the upgrade.
 */
@Component
public class V7__encrypt_destinations extends BaseJavaMigration {

    private final SecretBox secretBox;

    public V7__encrypt_destinations(SecretBox secretBox) {
        this.secretBox = secretBox;
    }

    @Override
    public void migrate(Context context) throws SQLException {
        Connection connection = context.getConnection();
        execute(connection, """
                alter table endpoint_replica add column destination_digest bytea;
                alter table delivery_run add column destination_digest bytea
                """);
        encrypt(connection, "endpoint_replica", "endpoint_id", DestinationContexts::replica);
        encrypt(connection, "delivery_run", "run_id", DestinationContexts::run);
        execute(connection, """
                alter table endpoint_replica
                    alter column destination_digest set not null,
                    add constraint endpoint_replica_destination_url_encrypted check (destination_url like 'hfenc1:%');
                alter table delivery_run
                    add constraint delivery_run_destination_url_encrypted
                        check (destination_url is null or destination_url like 'hfenc1:%'),
                    add constraint delivery_run_destination_digest_with_url
                        check ((destination_url is null) = (destination_digest is null))
                """);
    }

    private void encrypt(Connection connection, String table, String idColumn, Function<UUID, String> where)
            throws SQLException {
        try (Statement select = connection.createStatement()) {
            select.setFetchSize(500);
            try (ResultSet rows = select.executeQuery("select " + idColumn + ", destination_url from " + table
                            + " where destination_url is not null");
                    PreparedStatement update = connection.prepareStatement("update " + table
                            + " set destination_url = ?, destination_digest = ? where " + idColumn + " = ?")) {
                while (rows.next()) {
                    UUID id = rows.getObject(1, UUID.class);
                    String destination = rows.getString(2);
                    update.setString(1, secretBox.encrypt(destination, where.apply(id)));
                    update.setBytes(2, secretBox.digest(destination));
                    update.setObject(3, id);
                    update.executeUpdate();
                }
            }
        }
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
