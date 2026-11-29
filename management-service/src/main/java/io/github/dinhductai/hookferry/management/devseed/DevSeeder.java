package io.github.dinhductai.hookferry.management.devseed;

import io.github.dinhductai.hookferry.management.endpoint.EndpointRepository;
import io.github.dinhductai.hookferry.management.endpoint.EndpointSettings;
import io.github.dinhductai.hookferry.management.endpoint.EndpointStatus;
import io.github.dinhductai.hookferry.management.endpoint.ProjectRepository;
import io.github.dinhductai.hookferry.management.endpoint.SourceType;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Creates or updates one Generic development endpoint at startup, when {@code HOOKFERRY_DEV_SEED_ENABLED=true}.
 *
 * <p>The project and endpoint have fixed IDs, so every start converges on the same rows. Running it again with the
 * same settings changes nothing; a changed token or destination raises the endpoint's config_version by 1. The
 * settings are checked when the application starts, and a missing or malformed value stops it.
 */
@Component
@ConditionalOnBooleanProperty("hookferry.dev-seed.enabled")
public class DevSeeder implements ApplicationRunner {

    public static final UUID PROJECT_ID = UUID.fromString("421da14a-2bca-4fd7-b7d5-954265e1f82b");
    public static final UUID ENDPOINT_ID = UUID.fromString("edc2df1c-cc35-4cef-a36d-48edc088de06");

    private static final String PROJECT_NAME = "Development";
    private static final String ENDPOINT_NAME = "Development endpoint";

    /** Fits ingest_token varchar(64) and a URL path segment; 43 characters is 32 random bytes in base64url. */
    private static final Pattern VALID_TOKEN = Pattern.compile("[A-Za-z0-9_-]{43,64}");

    private static final Set<String> DESTINATION_SCHEMES = Set.of("http", "https");

    private static final Logger log = LoggerFactory.getLogger(DevSeeder.class);

    private final ProjectRepository projects;
    private final EndpointRepository endpoints;
    private final EndpointSettings seed;

    public DevSeeder(DevSeedProperties properties, ProjectRepository projects, EndpointRepository endpoints) {
        this.projects = projects;
        this.endpoints = endpoints;
        this.seed = new EndpointSettings(
                ENDPOINT_ID,
                PROJECT_ID,
                ENDPOINT_NAME,
                SourceType.GENERIC,
                EndpointStatus.ACTIVE,
                requireValidToken(properties.token()),
                requireValidDestination(properties.destination()));
    }

    /**
     * Applies the seed in one transaction: the project and the endpoint are stored together or not at all. A token
     * that another endpoint already uses is refused here, before the insert, so that PostgreSQL never logs it.
     */
    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        projects.insertIfAbsent(PROJECT_ID, PROJECT_NAME);
        if (endpoints.isIngestTokenUsedByAnotherEndpoint(ENDPOINT_ID, seed.ingestToken())) {
            throw new IllegalStateException("HOOKFERRY_DEV_SEED_TOKEN is already the ingest token of another endpoint;"
                    + " choose another value");
        }
        OptionalLong storedVersion = endpoints.upsert(seed);
        if (storedVersion.isPresent()) {
            log.atInfo()
                    .addKeyValue("endpointId", ENDPOINT_ID)
                    .addKeyValue("configVersion", storedVersion.getAsLong())
                    .log("Development endpoint seeded");
        } else {
            log.atInfo().addKeyValue("endpointId", ENDPOINT_ID).log("Development endpoint already up to date");
        }
    }

    private static String requireValidToken(@Nullable String token) {
        if (token == null || token.isBlank()) {
            throw new IllegalStateException(
                    "HOOKFERRY_DEV_SEED_TOKEN is required when HOOKFERRY_DEV_SEED_ENABLED is true");
        }
        if (!VALID_TOKEN.matcher(token).matches()) {
            throw new IllegalStateException("HOOKFERRY_DEV_SEED_TOKEN must be 43 to 64 letters, digits, '-' or '_',"
                    + " from at least 32 random bytes (for example openssl rand -hex 32)");
        }
        return token;
    }

    private static String requireValidDestination(@Nullable String destination) {
        if (destination == null || destination.isBlank()) {
            throw new IllegalStateException(
                    "HOOKFERRY_DEV_SEED_DESTINATION is required when HOOKFERRY_DEV_SEED_ENABLED is true");
        }
        if (!isHttpUrl(destination)) {
            throw new IllegalStateException("HOOKFERRY_DEV_SEED_DESTINATION must be an absolute http or https URL");
        }
        return destination;
    }

    private static boolean isHttpUrl(String value) {
        URI uri;
        try {
            uri = new URI(value);
        } catch (URISyntaxException e) {
            // Dropped on purpose: its message repeats the URL, which may hold credentials.
            return false;
        }
        return uri.getScheme() != null
                && DESTINATION_SCHEMES.contains(uri.getScheme().toLowerCase(Locale.ROOT))
                && uri.getHost() != null;
    }
}
