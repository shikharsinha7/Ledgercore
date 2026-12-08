package io.github.shikharsinha7.ledgercore.support;

import io.github.shikharsinha7.ledgercore.TestcontainersConfiguration;
import io.github.shikharsinha7.ledgercore.config.Transactions;
import io.github.shikharsinha7.ledgercore.idempotency.IdempotencyRepository;
import io.github.shikharsinha7.ledgercore.outbox.OutboxRepository;
import io.github.shikharsinha7.ledgercore.posting.AccountRepository;
import io.github.shikharsinha7.ledgercore.posting.JournalRepository;
import io.github.shikharsinha7.ledgercore.posting.PessimisticStrategy;
import io.github.shikharsinha7.ledgercore.posting.RetryPolicy;
import io.github.shikharsinha7.ledgercore.posting.TransferService;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Map;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;

/**
 * A PostgreSQL of one test class's own, migrated like the real one, for code that works across every tenant:
 * reconciliation checks the whole ledger, and the outbox publisher and the webhook consumer handle every tenant's
 * events. In the shared test database other tests' rows (and their deliberate damage) would be mixed in, so a statement
 * like "every event was sent once" couldn't be checked there. Here only one class writes, and {@link #empty} gives each
 * test an empty ledger.
 *
 * <p>The code under test connects as {@code ledger_app}, as in production, so a missing grant fails here too.
 */
public final class OwnDatabase implements AutoCloseable {

    private static final String APP_PASSWORD = "own_app_pw";

    private final PostgreSQLContainer container;
    private final DataSource app;

    private OwnDatabase(PostgreSQLContainer container) {
        this.container = container;
        this.app = new DriverManagerDataSource(container.getJdbcUrl(), "ledger_app", APP_PASSWORD);
    }

    /** Starts a container and applies the migrations as the owner, exactly as Flyway does in the app. */
    public static OwnDatabase start() {
        PostgreSQLContainer container = new PostgreSQLContainer(
                DockerImageName.parse(TestcontainersConfiguration.POSTGRES_IMAGE))
                .withDatabaseName("ledger").withUsername("ledger_owner").withPassword("ledger_owner_pw")
                .withCommand("postgres", "-c", "fsync=off");
        container.start();
        Flyway.configure()
                .dataSource(container.getJdbcUrl(), container.getUsername(), container.getPassword())
                .locations("classpath:db/migration")
                .placeholders(Map.of("ledger_app_password", APP_PASSWORD))
                .load().migrate();
        return new OwnDatabase(container);
    }

    /** Connections as {@code ledger_app}, the role the app uses. */
    public DataSource app() {
        return app;
    }

    /** One new connection as {@code ledger_app}, for code that keeps a connection of its own. */
    public Connection openAppConnection() throws SQLException {
        return DriverManager.getConnection(container.getJdbcUrl(), "ledger_app", APP_PASSWORD);
    }

    /** As the owner, for setup and for what only the owner may do. */
    public Db owner() {
        return Db.asOwner(container);
    }

    public PostgreSQLContainer container() {
        return container;
    }

    /**
     * Deletes every row of every table, with the journal's triggers off ({@code session_replication_role = replica}),
     * which only a throwaway database allows.
     */
    public void empty() {
        owner().transaction(tx -> {
            tx.sql("SET LOCAL session_replication_role = replica").update();
            tx.sql("""
                    TRUNCATE reconciliation_exceptions, reconciliation_runs, webhook_deliveries, processed_events,
                             webhook_endpoints, outbox_events, idempotency_records, entries, transactions, holds,
                             accounts, api_keys, tenants RESTART IDENTITY CASCADE
                    """).update();
        });
    }

    /** The real transfer code, PESSIMISTIC, connected as {@code ledger_app}: postings with their outbox events. */
    public TransferService transfers() {
        JdbcClient jdbc = JdbcClient.create(app);
        Transactions transactions = new Transactions(new DataSourceTransactionManager(app));
        return new TransferService(new PessimisticStrategy(transactions, jdbc, new IdempotencyRepository(jdbc),
                new AccountRepository(jdbc), new JournalRepository(jdbc), new OutboxRepository(jdbc),
                JsonMapper.builder().build()), new RetryPolicy());
    }

    @Override
    public void close() {
        container.stop();
    }
}
