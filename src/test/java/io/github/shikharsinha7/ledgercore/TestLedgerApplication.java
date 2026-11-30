package io.github.shikharsinha7.ledgercore;

import org.springframework.boot.SpringApplication;

/**
 * Runs the app locally against a throwaway PostgreSQL container, with no Compose needed:
 * {@code ./mvnw spring-boot:test-run}
 */
public class TestLedgerApplication {

    public static void main(String[] args) {
        SpringApplication.from(LedgerApplication::main)
                .with(TestcontainersConfiguration.class)
                .run(args);
    }
}
