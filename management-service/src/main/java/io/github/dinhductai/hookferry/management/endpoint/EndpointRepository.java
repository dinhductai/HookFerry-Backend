package io.github.dinhductai.hookferry.management.endpoint;

import io.github.dinhductai.hookferry.management.secrets.SecretBox;
import io.github.dinhductai.hookferry.management.security.Sha256;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Endpoints in Management's database. The ingest token and the destination are stored encrypted with the installation
 * key (M1-8, ADR 0014), each bound to its column and row; this repository encrypts them on every write and decrypts
 * them on every read, so the rest of Management sees plain values. Lookups and comparisons use the token's SHA-256
 * and the destination's keyed digest, never the encrypted values, which differ on every write.
 */
@Repository
public class EndpointRepository {

    private static final String SELECT_ENDPOINT = """
            select id, project_id, name, source_type, status, ingest_token, destination_url,
                   max_attempts, timeout_seconds, max_concurrent_attempts, config_version
            from endpoint
            """;

    /*
     * One statement, so concurrent starts cannot both raise the version: on conflict, PostgreSQL locks the row and
     * compares against its latest committed values.
     */
    private static final String UPSERT_ENDPOINT = """
            insert into endpoint (id, project_id, name, source_type, status, ingest_token, ingest_token_sha256,
                                  destination_url, destination_digest, config_version)
            values (:id, :projectId, :name, :sourceType, :status, :ingestToken, :ingestTokenSha256, :destinationUrl,
                    :destinationDigest, 1)
            on conflict (id) do update
            set project_id      = excluded.project_id,
                name            = excluded.name,
                source_type     = excluded.source_type,
                status          = excluded.status,
                ingest_token        = excluded.ingest_token,
                ingest_token_sha256 = excluded.ingest_token_sha256,
                destination_url     = excluded.destination_url,
                destination_digest  = excluded.destination_digest,
                config_version      = endpoint.config_version + 1,
                updated_at          = now()
            where (endpoint.project_id, endpoint.name, endpoint.source_type, endpoint.status,
                   endpoint.ingest_token_sha256, endpoint.destination_digest)
                  is distinct from
                  (excluded.project_id, excluded.name, excluded.source_type, excluded.status,
                   excluded.ingest_token_sha256, excluded.destination_digest)
            returning config_version
            """;

    private final JdbcClient jdbc;
    private final SecretBox secretBox;

    public EndpointRepository(JdbcClient jdbc, SecretBox secretBox) {
        this.jdbc = jdbc;
        this.secretBox = secretBox;
    }

    /** Where an endpoint's ingest token is stored: the additional data its encrypted value is bound to. */
    static String ingestTokenContext(UUID endpointId) {
        return "endpoint.ingest_token:" + endpointId;
    }

    /** Where an endpoint's destination is stored: the additional data its encrypted value is bound to. */
    static String destinationContext(UUID endpointId) {
        return "endpoint.destination_url:" + endpointId;
    }

    /** Every endpoint, deleted ones included, ordered by ID. */
    public List<Endpoint> findAll() {
        return jdbc.sql(SELECT_ENDPOINT + "order by id")
                .query(this::mapEndpoint)
                .list();
    }

    public Optional<Endpoint> findById(UUID id) {
        return jdbc.sql(SELECT_ENDPOINT + "where id = :id")
                .param("id", id)
                .query(this::mapEndpoint)
                .optional();
    }

    /**
     * Whether an endpoint other than this one has this ingest token. A caller checks first and refuses a duplicate
     * itself: the unique constraint would refuse it too, but PostgreSQL then quotes the token in its own server log,
     * in the error's detail.
     */
    public boolean isIngestTokenUsedByAnotherEndpoint(UUID endpointId, String ingestToken) {
        return jdbc.sql(
                        "select exists (select 1 from endpoint where ingest_token_sha256 = :ingestTokenSha256 and id <> :id)")
                .param("ingestTokenSha256", Sha256.digest(ingestToken))
                .param("id", endpointId)
                .query(Boolean.class)
                .single();
    }

    /**
     * Stores the endpoint: a new one gets config_version 1; an existing one is updated, and its config_version raised
     * by 1, only if a value differs. The delivery settings are left out: a new endpoint gets the defaults, and an
     * existing one, such as the development seed at a restart, keeps what the operator set.
     *
     * @return the stored config_version if the endpoint was created or changed; empty if it already matched
     */
    public OptionalLong upsert(EndpointSettings settings) {
        return jdbc.sql(UPSERT_ENDPOINT)
                .param("id", settings.id())
                .param("projectId", settings.projectId())
                .param("name", settings.name())
                .param("sourceType", settings.sourceType().name())
                .param("status", settings.status().name())
                .params(secretParameters(settings))
                .query(Long.class)
                .optional()
                .map(OptionalLong::of)
                .orElseGet(OptionalLong::empty);
    }

    /** The project's endpoints that are not deleted, by name, then ID. */
    public List<Endpoint> findLiveInProject(UUID projectId) {
        return jdbc.sql(SELECT_ENDPOINT
                        + "where project_id = :projectId and status <> 'DELETED' order by lower(name), id")
                .param("projectId", projectId)
                .query(this::mapEndpoint)
                .list();
    }

    /** Creates an endpoint at config_version 1. */
    public Endpoint insert(EndpointSettings settings) {
        return jdbc.sql("""
                        insert into endpoint (id, project_id, name, source_type, status, ingest_token,
                                              ingest_token_sha256, destination_url, destination_digest,
                                              max_attempts, timeout_seconds, max_concurrent_attempts, config_version)
                        values (:id, :projectId, :name, :sourceType, :status, :ingestToken, :ingestTokenSha256,
                                :destinationUrl, :destinationDigest, :maxAttempts, :timeoutSeconds, :maxConcurrentAttempts,
                                1)
                        returning id, project_id, name, source_type, status, ingest_token, destination_url,
                                  max_attempts, timeout_seconds, max_concurrent_attempts, config_version
                        """)
                .param("id", settings.id())
                .param("projectId", settings.projectId())
                .param("name", settings.name())
                .param("sourceType", settings.sourceType().name())
                .param("status", settings.status().name())
                .params(secretParameters(settings))
                .params(deliveryParameters(settings.delivery()))
                .query(this::mapEndpoint)
                .single();
    }

    /**
     * Replaces the endpoint's settings if it is still at {@code expectedVersion} and not deleted, raising its
     * config_version by 1. Its project and source type never change.
     *
     * @return the stored endpoint; empty if it does not exist, was deleted, or is at another version
     */
    public Optional<Endpoint> update(EndpointSettings settings, long expectedVersion) {
        return jdbc.sql("""
                        update endpoint
                        set name = :name, status = :status, ingest_token = :ingestToken,
                            ingest_token_sha256 = :ingestTokenSha256, destination_url = :destinationUrl,
                            destination_digest = :destinationDigest, max_attempts = :maxAttempts,
                            timeout_seconds = :timeoutSeconds, max_concurrent_attempts = :maxConcurrentAttempts,
                            config_version = config_version + 1, updated_at = now()
                        where id = :id and config_version = :expectedVersion and status <> 'DELETED'
                        returning id, project_id, name, source_type, status, ingest_token, destination_url,
                                  max_attempts, timeout_seconds, max_concurrent_attempts, config_version
                        """)
                .param("id", settings.id())
                .param("expectedVersion", expectedVersion)
                .param("name", settings.name())
                .param("status", settings.status().name())
                .params(secretParameters(settings))
                .params(deliveryParameters(settings.delivery()))
                .query(this::mapEndpoint)
                .optional();
    }

    /**
     * Turns every endpoint of the project that is not deleted yet into a tombstone, raising each one's version, so the
     * services' copies learn of it. The ingest tokens stay, so no other endpoint can take one.
     *
     * @return the endpoints deleted, with their new versions
     */
    public List<Endpoint> markAllDeletedInProject(UUID projectId) {
        return jdbc.sql("""
                        update endpoint
                        set status = 'DELETED', config_version = config_version + 1, updated_at = now()
                        where project_id = :projectId and status <> 'DELETED'
                        returning id, project_id, name, source_type, status, ingest_token, destination_url,
                                  max_attempts, timeout_seconds, max_concurrent_attempts, config_version
                        """)
                .param("projectId", projectId)
                .query(this::mapEndpoint)
                .list();
    }

    /** The encrypted token and destination of these settings, with the token's SHA-256 and the destination's digest. */
    private Map<String, Object> secretParameters(EndpointSettings settings) {
        return Map.of(
                "ingestToken", secretBox.encrypt(settings.ingestToken(), ingestTokenContext(settings.id())),
                "ingestTokenSha256", Sha256.digest(settings.ingestToken()),
                "destinationUrl", secretBox.encrypt(settings.destinationUrl(), destinationContext(settings.id())),
                "destinationDigest", secretBox.digest(settings.destinationUrl()));
    }

    private static Map<String, Object> deliveryParameters(DeliverySettings delivery) {
        return Map.of(
                "maxAttempts", delivery.maxAttempts(),
                "timeoutSeconds", delivery.timeoutSeconds(),
                "maxConcurrentAttempts", delivery.maxConcurrentAttempts());
    }

    private Endpoint mapEndpoint(ResultSet row, int rowNumber) throws SQLException {
        UUID id = row.getObject("id", UUID.class);
        return new Endpoint(
                id,
                row.getObject("project_id", UUID.class),
                row.getString("name"),
                SourceType.valueOf(row.getString("source_type")),
                EndpointStatus.valueOf(row.getString("status")),
                secretBox.decrypt(row.getString("ingest_token"), ingestTokenContext(id)),
                secretBox.decrypt(row.getString("destination_url"), destinationContext(id)),
                new DeliverySettings(
                        row.getInt("max_attempts"),
                        row.getInt("timeout_seconds"),
                        row.getInt("max_concurrent_attempts")),
                row.getLong("config_version"));
    }
}
