package io.github.shikharsinha7.ledgercore.reconcile;

import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The seven checks of the reference's {@code recon_*} statements, over the whole ledger, each turning what it finds
 * into {@link Finding}s. Run on the caller's transaction: the job runs them all in one read-only snapshot.
 *
 * <p>These are the same questions the tests' {@code InvariantChecker} asks of one tenant. This version asks them of
 * every tenant at once, and keeps what it finds instead of failing.
 */
final class ReconciliationChecks {

    private ReconciliationChecks() {
    }

    static List<Finding> all(JdbcClient jdbc) {
        List<Finding> found = new ArrayList<>();
        found.addAll(journalSumsToZero(jdbc));
        found.addAll(balancesMatchTheJournal(jdbc));
        found.addAll(heldMatchesActiveHolds(jdbc));
        found.addAll(sequencesHaveNoGaps(jdbc));
        found.addAll(versionsMatchTheLastEntry(jdbc));
        found.addAll(balanceAfterChainsHold(jdbc));
        found.addAll(everyTransactionHasItsEvent(jdbc));
        return found;
    }

    /** {@code recon_global_sum}, per currency: the whole journal sums to zero. */
    static List<Finding> journalSumsToZero(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT currency, SUM(amount_minor) AS total FROM entries
                        GROUP BY currency HAVING SUM(amount_minor) <> 0 ORDER BY currency
                        """)
                .query((rs, row) -> new Finding("JOURNAL_UNBALANCED", null, null, rs.getLong("total"), 0L,
                        rs.getString("currency") + " entries sum to " + rs.getLong("total")))
                .list();
    }

    /** {@code recon_balance}: each account's stored balance against the sum of its entries. */
    static List<Finding> balancesMatchTheJournal(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT a.id AS account_id, a.balance_minor AS stored, COALESCE(s.total, 0) AS derived
                        FROM accounts a
                        LEFT JOIN (SELECT account_id, SUM(amount_minor) AS total FROM entries GROUP BY account_id) s
                          ON s.account_id = a.id
                        WHERE a.balance_minor <> COALESCE(s.total, 0)
                        ORDER BY a.id
                        """)
                .query((rs, row) -> accountFinding("BALANCE_MISMATCH", rs.getLong("account_id"), rs.getLong("stored"),
                        rs.getLong("derived"), "balance_minor differs from the sum of the account's entries"))
                .list();
    }

    /** {@code recon_held}: each account's held_minor against the sum of its ACTIVE holds. */
    static List<Finding> heldMatchesActiveHolds(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT a.id AS account_id, a.held_minor AS stored, COALESCE(h.total, 0) AS derived
                        FROM accounts a
                        LEFT JOIN (SELECT account_id, SUM(amount_minor) AS total FROM holds
                                   WHERE status = 'ACTIVE' GROUP BY account_id) h ON h.account_id = a.id
                        WHERE a.held_minor <> COALESCE(h.total, 0)
                        ORDER BY a.id
                        """)
                .query((rs, row) -> accountFinding("HELD_MISMATCH", rs.getLong("account_id"), rs.getLong("stored"),
                        rs.getLong("derived"), "held_minor differs from the sum of the account's ACTIVE holds"))
                .list();
    }

    /** {@code recon_sequence}: per account, n entries must be numbered 1..n. */
    static List<Finding> sequencesHaveNoGaps(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT account_id, count(*) AS entries, max(account_seq) AS max_seq FROM entries
                        GROUP BY account_id HAVING count(*) <> max(account_seq)
                        ORDER BY account_id
                        """)
                .query((rs, row) -> accountFinding("SEQUENCE_GAP", rs.getLong("account_id"), rs.getLong("max_seq"),
                        rs.getLong("entries"), rs.getLong("entries") + " entries, but the highest account_seq is "
                                + rs.getLong("max_seq")))
                .list();
    }

    /** {@code recon_version}: an account's version equals its highest account_seq (0 with no entries). */
    static List<Finding> versionsMatchTheLastEntry(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT a.id AS account_id, a.version AS stored, COALESCE(s.m, 0) AS derived
                        FROM accounts a
                        LEFT JOIN (SELECT account_id, max(account_seq) AS m FROM entries GROUP BY account_id) s
                          ON s.account_id = a.id
                        WHERE a.version <> COALESCE(s.m, 0)
                        ORDER BY a.id
                        """)
                .query((rs, row) -> accountFinding("VERSION_MISMATCH", rs.getLong("account_id"), rs.getLong("stored"),
                        rs.getLong("derived"), "version differs from the account's highest account_seq"))
                .list();
    }

    /** {@code recon_chain}: each balance_after is the previous one plus the entry's amount. */
    static List<Finding> balanceAfterChainsHold(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT account_id, account_seq, balance_after_minor, expected FROM (
                          SELECT account_id, account_seq, balance_after_minor,
                                 LAG(balance_after_minor, 1, 0::bigint) OVER (PARTITION BY account_id ORDER BY account_seq)
                                   + amount_minor AS expected
                          FROM entries) t
                        WHERE balance_after_minor <> expected
                        ORDER BY account_id, account_seq
                        """)
                .query((rs, row) -> accountFinding("CHAIN_BREAK", rs.getLong("account_id"),
                        rs.getLong("balance_after_minor"), rs.getLong("expected"),
                        "balance_after_minor at account_seq " + rs.getLong("account_seq")
                                + " isn't the previous one plus the amount"))
                .list();
    }

    /** {@code recon_outbox}: every transaction has its transaction.posted event. */
    static List<Finding> everyTransactionHasItsEvent(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT t.id AS transaction_id FROM transactions t
                        LEFT JOIN outbox_events o ON o.aggregate_id = t.id::text AND o.event_type = 'transaction.posted'
                        WHERE o.id IS NULL
                        ORDER BY t.id
                        """)
                .query((rs, row) -> new Finding("MISSING_OUTBOX_EVENT", null,
                        rs.getObject("transaction_id", java.util.UUID.class), null, null,
                        "no transaction.posted event in the outbox"))
                .list();
    }

    private static Finding accountFinding(String kind, long accountId, long stored, long derived, String detail) {
        return new Finding(kind, accountId, null, stored, derived, detail);
    }
}
