package io.github.shikharsinha7.ledgercore;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * A real PostgreSQL 16 for every test that needs a database. Spring starts the container once and shares it between
 * test classes that use the same context, and {@link ServiceConnection} points the app's DataSource at it.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    /** Same tag as docker-compose.yml, so tests and the local stack run the same server. */
    public static final String POSTGRES_IMAGE = "postgres:16.16";

    @Bean
    @ServiceConnection
    PostgreSQLContainer postgres() {
        return new PostgreSQLContainer(DockerImageName.parse(POSTGRES_IMAGE))
                // fsync off only because test data is thrown away; deadlock_timeout as in docker-compose.yml
                .withCommand("postgres", "-c", "fsync=off", "-c", "deadlock_timeout=200ms", "-c", "max_connections=200");
    }
}
