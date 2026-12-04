package io.github.shikharsinha7.ledgercore.support;

/** The PostgreSQL error codes (SQLSTATE) the schema tests expect. Appendix A of the notes lists what each means. */
public final class SqlStates {

    /** The append-only triggers raise this. */
    public static final String INTEGRITY_CONSTRAINT_VIOLATION = "23000";
    public static final String FOREIGN_KEY_VIOLATION = "23503";
    public static final String UNIQUE_VIOLATION = "23505";
    /** CHECK constraints, and the deferred zero-sum and two-line triggers at COMMIT. */
    public static final String CHECK_VIOLATION = "23514";
    /** Missing privilege, or an action that needs the table's owner. */
    public static final String INSUFFICIENT_PRIVILEGE = "42501";

    private SqlStates() {
    }
}
