package io.github.shikharsinha7.ledgercore;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * A real PostgreSQL 16 for every test that needs a database, set up the way Compose sets up the real one.
 *
 * <p>The container's superuser is {@code ledger_owner}, so Flyway migrates as the owner, exactly as in Compose. The
 * app itself connects as {@code ledger_app}, the restricted role that {@code V2__roles.sql} creates. That's why
 * this class registers only the URL and the owner's credentials instead of using {@code @ServiceConnection}:
 * {@code @ServiceConnection} would hand the app the container's superuser, and a missing grant would only show up in
 * production.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    /** Same tag as docker-compose.yml, so tests and the local stack run the same server. */
    public static final String POSTGRES_IMAGE = "postgres:16.16";

    /** Same tag as docker-compose.yml's Kafka, for the tests that need a broker (support/Kafka). */
    public static final String KAFKA_IMAGE = "apache/kafka:4.4.0";

    @Bean
    PostgreSQLContainer postgres() {
        return new PostgreSQLContainer(DockerImageName.parse(POSTGRES_IMAGE))
                .withDatabaseName("ledger")
                .withUsername("ledger_owner")
                .withPassword("ledger_owner_pw")
                // fsync off only because test data is thrown away; deadlock_timeout as in docker-compose.yml
                .withCommand("postgres", "-c", "fsync=off", "-c", "deadlock_timeout=200ms", "-c", "max_connections=200");
    }

    /**
     * Points the app and Flyway at the container. The container picks a random port, so the URL is only known once
     * it has started; the suppliers are read after that. The app's username and password stay as application.yml
     * sets them (ledger_app).
     */
    @Bean
    DynamicPropertyRegistrar postgresProperties(PostgreSQLContainer postgres) {
        return registry -> {
            registry.add("spring.datasource.url", postgres::getJdbcUrl);
            registry.add("spring.flyway.user", postgres::getUsername);
            registry.add("spring.flyway.password", postgres::getPassword);
        };
    }
}
