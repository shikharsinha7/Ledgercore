package io.github.shikharsinha7.ledgercore.support;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Another client's open transaction, on its own connection as the owner: it runs one statement (which takes some
 * locks) and then keeps the transaction open, so those locks stay held until {@link #close()} rolls it back. Used in
 * try-with-resources, so the locks are released even when an assertion fails.
 */
public final class HeldLock implements AutoCloseable {

    private final Connection connection;

    private HeldLock(Connection connection) {
        this.connection = connection;
    }

    /** Locks one account row with FOR UPDATE, as a posting does. */
    public static HeldLock onAccount(PostgreSQLContainer postgres, long accountId) {
        return run(postgres, "SELECT id FROM accounts WHERE id = ? FOR UPDATE", accountId);
    }

    /** Runs the statement in a transaction that stays open. */
    public static HeldLock run(PostgreSQLContainer postgres, String sql, Object... params) {
        try {
            Connection connection = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword());
            connection.setAutoCommit(false);
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                for (int i = 0; i < params.length; i++) {
                    statement.setObject(i + 1, params[i]);
                }
                statement.execute();
            }
            return new HeldLock(connection);
        } catch (SQLException e) {
            throw new IllegalStateException("could not take the lock: " + sql, e);
        }
    }

    /** Ends the transaction with COMMIT instead of a rollback: what it wrote becomes visible. */
    public void commit() {
        try {
            connection.commit();
        } catch (SQLException e) {
            throw new IllegalStateException("commit failed", e);
        }
    }

    /** Rolls back and closes: the locks are released. Safe to call twice (a test may release early). */
    @Override
    public void close() {
        try {
            if (connection.isClosed()) {
                return;
            }
            connection.rollback();
            connection.close();
        } catch (SQLException e) {
            throw new IllegalStateException("could not release the lock", e);
        }
    }
}
