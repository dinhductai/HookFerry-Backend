package io.github.dinhductai.hookferry.management;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * A throwaway PostgreSQL for one integration test class. Tests never connect to the local Compose databases.
 *
 * <p>It is the image of the local stack in {@code deploy/docker-compose.yml}, {@code postgres:18.7-alpine}, pinned by
 * the same multi-platform digest. Testcontainers accepts the digest only without the tag.
 */
public final class TestDatabase {

    private static final DockerImageName POSTGRES_18_7_ALPINE =
            DockerImageName.parse("postgres@sha256:0115267ab5a509022df9319c77be365cef335adb71556c75f60f5360ee247e71");

    private TestDatabase() {}

    public static PostgreSQLContainer newContainer() {
        return new PostgreSQLContainer(POSTGRES_18_7_ALPINE);
    }

    public static void registerDataSource(PostgreSQLContainer postgres, DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    /** Command-line arguments that point an application started by a test at this database. */
    public static String[] dataSourceArguments(PostgreSQLContainer postgres) {
        return new String[] {
            "--spring.datasource.url=" + postgres.getJdbcUrl(),
            "--spring.datasource.username=" + postgres.getUsername(),
            "--spring.datasource.password=" + postgres.getPassword()
        };
    }

    /** Direct access, for arranging and checking rows outside the application. */
    public static JdbcClient jdbcClient(PostgreSQLContainer postgres) {
        return JdbcClient.create(
                new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
    }
}
