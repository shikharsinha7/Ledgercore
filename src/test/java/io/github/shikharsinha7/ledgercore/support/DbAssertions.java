package io.github.shikharsinha7.ledgercore.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.fail;

import java.sql.SQLException;
import org.assertj.core.api.AbstractStringAssert;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;

/**
 * Assertions for "the database refused this". Each one checks the SQLSTATE, not just that something failed, and
 * returns an assertion on PostgreSQL's own message, so a test can also check which constraint or trigger refused it.
 */
public final class DbAssertions {

    private DbAssertions() {
    }

    /** A statement was refused (not the COMMIT), with this SQLSTATE. */
    public static AbstractStringAssert<?> assertRefusedByStatement(ThrowingCallable call, String expectedSqlState) {
        Throwable thrown = catchThrowable(call);
        assertThat(thrown).as("the database should have refused this").isNotNull();
        assertThat(thrown).as("refused by a statement, not at COMMIT").isNotInstanceOf(Db.CommitFailed.class);
        return assertSqlState(thrown, expectedSqlState);
    }

    /** Every statement ran, and the COMMIT was refused, with this SQLSTATE. */
    public static AbstractStringAssert<?> assertRefusedAtCommit(ThrowingCallable call, String expectedSqlState) {
        Throwable thrown = catchThrowable(call);
        assertThat(thrown).as("the database should have refused this").isNotNull();
        assertThat(thrown).as("refused at COMMIT, after every statement ran").isInstanceOf(Db.CommitFailed.class);
        return assertSqlState(thrown, expectedSqlState);
    }

    private static AbstractStringAssert<?> assertSqlState(Throwable thrown, String expectedSqlState) {
        SQLException sqlException = findSqlException(thrown);
        if (sqlException == null) {
            // (Not assertThat(sqlException): SQLException is both a Throwable and an Iterable, so AssertJ can't pick.)
            fail("expected the database to refuse this with an SQLException, but got: " + thrown);
        }
        assertThat(sqlException.getSQLState()).as("SQLSTATE of: %s", sqlException.getMessage())
                .isEqualTo(expectedSqlState);
        return assertThat(sqlException.getMessage());
    }

    /** Spring wraps JDBC errors in its own exceptions; the SQLException with the SQLSTATE is further down. */
    private static SQLException findSqlException(Throwable thrown) {
        for (Throwable t = thrown; t != null; t = t.getCause()) {
            if (t instanceof SQLException sqlException) {
                return sqlException;
            }
        }
        return null;
    }
}
