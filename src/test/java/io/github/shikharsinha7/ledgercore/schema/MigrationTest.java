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
 * Flyway applied the migrations as the owner, the app connects as the restricted role, and the schema has every table
 * and trigger the design names. Whether each constraint and trigger actually rejects bad data, and what the restricted
 * role may and may not do, is tested separately, one rule at a time.
 */
@LedgerIntegrationTest
class MigrationTest {

    @Autowired
    Flyway flyway;

    /** The app's own connection: logged in as ledger_app. */
    @Autowired
    JdbcClient jdbc;

    @Test
    void everyMigrationIsAppliedByTheOwner() {
        MigrationInfo[] applied = flyway.info().applied();

        assertThat(applied).extracting(info -> info.getVersion().getVersion()).containsExactly("1", "2", "3", "4");
        assertThat(applied).allSatisfy(info -> {
            assertThat(info.getState().isFailed()).isFalse();
            assertThat(info.getInstalledBy()).isEqualTo("ledger_owner");
        });
        assertThat(flyway.info().pending()).isEmpty();
    }

    @Test
    void appConnectsAsTheRestrictedRole() {
        String user = jdbc.sql("SELECT current_user").query(String.class).single();

        assertThat(user).isEqualTo("ledger_app");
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

    @Test
    void journalTriggersAreInstalledAndEnabled() {
        record Trigger(String table, String name, String enabled) {}

        // tgisinternal excludes the triggers PostgreSQL creates for foreign keys. tgenabled 'O' means enabled.
        List<Trigger> triggers = jdbc.sql("""
                        SELECT tgrelid::regclass::text AS table, tgname AS name, tgenabled::text AS enabled
                        FROM pg_trigger WHERE NOT tgisinternal
                        """)
                .query(Trigger.class)
                .list();

        assertThat(triggers).extracting(t -> t.table() + "." + t.name()).containsExactlyInAnyOrder(
                "entries.entries_append_only", "entries.entries_no_truncate", "entries.entries_zero_sum",
                "transactions.transactions_append_only", "transactions.transactions_no_truncate",
                "transactions.transactions_min_lines");
        assertThat(triggers).extracting(Trigger::enabled).containsOnly("O");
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
