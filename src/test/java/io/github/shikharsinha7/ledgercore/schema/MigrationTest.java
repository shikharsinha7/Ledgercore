package io.github.shikharsinha7.ledgercore.schema;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.shikharsinha7.ledgercore.LedgerIntegrationTest;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Flyway applied the migrations at startup and the schema has every table the design names.
 * Whether each constraint actually rejects bad data is tested separately, constraint by constraint.
 */
@LedgerIntegrationTest
class MigrationTest {

    @Autowired
    Flyway flyway;

    @Autowired
    JdbcClient jdbc;

    @Test
    void everyMigrationIsApplied() {
        MigrationInfo[] applied = flyway.info().applied();

        assertThat(applied).extracting(info -> info.getVersion().getVersion()).containsExactly("1");
        assertThat(applied).allSatisfy(info -> assertThat(info.getState().isFailed()).isFalse());
        assertThat(flyway.info().pending()).isEmpty();
    }

    @Test
    void schemaHasEveryTableFromTheDesign() {
        List<String> tables = jdbc.sql("""
                        SELECT table_name FROM information_schema.tables
                        WHERE table_schema = 'public' AND table_type = 'BASE TABLE'
                          AND table_name <> 'flyway_schema_history'
                        """)
                .query(String.class)
                .list();

        assertThat(tables).containsExactlyInAnyOrder(
                "tenants", "api_keys", "accounts", "holds", "transactions", "entries", "idempotency_records",
                "outbox_events", "webhook_endpoints", "processed_events", "webhook_deliveries",
                "reconciliation_runs", "reconciliation_exceptions");
    }

    /** L-INV-15: money is a whole number of minor units. Every column named *_minor must be BIGINT. */
    @Test
    void everyMoneyColumnIsBigint() {
        record Column(String name, String type) {}

        List<Column> moneyColumns = jdbc.sql("""
                        SELECT table_name || '.' || column_name AS name, data_type AS type
                        FROM information_schema.columns
                        WHERE table_schema = 'public' AND column_name LIKE '%\\_minor' ESCAPE '\\'
                        """)
                .query(Column.class)
                .list();

        // Listed explicitly so the test can't pass by finding no columns at all.
        assertThat(moneyColumns).extracting(Column::name).containsExactlyInAnyOrder(
                "accounts.balance_minor", "accounts.held_minor",
                "holds.amount_minor", "holds.captured_minor",
                "entries.amount_minor", "entries.balance_after_minor");
        assertThat(moneyColumns).extracting(Column::type).containsOnly("bigint");
    }
}
