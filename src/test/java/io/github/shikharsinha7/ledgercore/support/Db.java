package io.github.shikharsinha7.ledgercore.support;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.function.Consumer;
import java.util.function.Function;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Runs SQL as one database role, with explicit transactions, so a test can tell exactly where PostgreSQL refused
 * something: at a statement, or at COMMIT (where the deferred zero-sum and two-line triggers run).
 */
public final class Db {

    private final DataSource dataSource;

    private Db(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /** Connects as ledger_app, through the app's own connection pool: exactly what the service can do. */
    public static Db asApp(DataSource appDataSource) {
        return new Db(appDataSource);
    }

    /** Connects with these credentials, outside any container the tests started (the crash test's Compose stack). */
    public static Db connect(String url, String user, String password) {
        return new Db(new DriverManagerDataSource(url, user, password));
    }

    /** Connects as ledger_owner, the role that owns the schema. For test setup, and for what only the owner may do. */
    public static Db asOwner(PostgreSQLContainer postgres) {
        return new Db(new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
    }

    /** Each statement is its own transaction (auto-commit). */
    public JdbcClient jdbc() {
        return JdbcClient.create(dataSource);
    }

    /** Runs the work in one transaction, then COMMITs. See {@link #transactionReturning}. */
    public void transaction(Consumer<JdbcClient> work) {
        transactionReturning(jdbc -> {
            work.accept(jdbc);
            return null;
        });
    }

    /**
     * Runs the work in one transaction, then COMMITs, and returns what the work returned. If a statement fails, its
     * exception is rethrown. If the COMMIT itself is refused, {@link CommitFailed} is thrown. Either way nothing is
     * kept.
     */
    public <T> T transactionReturning(Function<JdbcClient, T> work) {
        return run(work, true);
    }

    /**
     * Runs the work in one transaction and always rolls it back. For trying things the database should refuse: if a
     * rule were missing and the statement succeeded, the test fails and the damage is still undone.
     */
    public void rolledBack(Consumer<JdbcClient> work) {
        run(jdbc -> {
            work.accept(jdbc);
            return null;
        }, false);
    }

    /**
     * Runs the work in one {@code REPEATABLE READ READ ONLY} transaction: every statement sees the database as it was at
     * the first one, and nothing can be written. For checks that must look at one consistent moment.
     */
    public <T> T readOnlySnapshot(Function<JdbcClient, T> work) {
        return run(jdbc -> {
            jdbc.sql("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY").update();
            return work.apply(jdbc);
        }, false);
    }

    /**
     * Runs the work in one transaction at this isolation level, written as SQL ("READ COMMITTED",
     * "REPEATABLE READ READ ONLY"), and always rolls it back. For showing what an isolation level does.
     */
    public <T> T rolledBackAt(String isolation, Function<JdbcClient, T> work) {
        return run(jdbc -> {
            jdbc.sql("SET TRANSACTION ISOLATION LEVEL " + isolation).update();
            return work.apply(jdbc);
        }, false);
    }

    private <T> T run(Function<JdbcClient, T> work, boolean commit) {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            T result;
            try {
                // Every statement of the work runs on this one connection, so they all share one transaction.
                result = work.apply(JdbcClient.create(new SingleConnectionDataSource(connection, true)));
            } catch (RuntimeException statementFailed) {
                connection.rollback();
                throw statementFailed;
            }
            if (!commit) {
                connection.rollback();
                return result;
            }
            try {
                connection.commit();
            } catch (SQLException commitRefused) {
                connection.rollback();
                throw new CommitFailed(commitRefused);
            }
            return result;
        } catch (SQLException connectionProblem) {
            throw new IllegalStateException("could not open, commit or roll back a connection", connectionProblem);
        }
    }

    /** Every statement ran, but PostgreSQL refused the COMMIT: a deferred check failed, and nothing was kept. */
    public static final class CommitFailed extends RuntimeException {
        CommitFailed(SQLException cause) {
            super(cause.getMessage(), cause);
        }
    }
}
