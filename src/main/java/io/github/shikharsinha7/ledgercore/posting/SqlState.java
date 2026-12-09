package io.github.shikharsinha7.ledgercore.posting;

import java.sql.SQLException;
import java.util.Optional;

/**
 * PostgreSQL error codes (SQLSTATE) the posting code acts on. Spring wraps JDBC errors in its own exception types, and
 * which type it picks for a code can change between versions, so the code reads the SQLSTATE itself.
 */
public final class SqlState {

    /** SERIALIZABLE found a dangerous conflict and aborted this transaction. Retry. */
    public static final String SERIALIZATION_FAILURE = "40001";
    /** PostgreSQL broke a deadlock by aborting this transaction. Retry. */
    public static final String DEADLOCK_DETECTED = "40P01";
    /** A lock wait passed {@code lock_timeout}. */
    public static final String LOCK_NOT_AVAILABLE = "55P03";
    /** A CHECK constraint refused a write. Never retried: the code missed a rule the database enforces. */
    public static final String CHECK_VIOLATION = "23514";
    /** A statement passed {@code statement_timeout} (or was cancelled). */
    public static final String QUERY_CANCELED = "57014";
    /** Class 08: the connection failed or couldn't be made. */
    public static final String CONNECTION_EXCEPTION_CLASS = "08";

    private SqlState() {
    }

    /** The SQLSTATE of the first SQLException in the cause chain, if there is one. */
    public static Optional<String> of(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof SQLException sqlException && sqlException.getSQLState() != null) {
                return Optional.of(sqlException.getSQLState());
            }
        }
        return Optional.empty();
    }

    public static boolean is(Throwable failure, String sqlState) {
        return of(failure).filter(sqlState::equals).isPresent();
    }
}
