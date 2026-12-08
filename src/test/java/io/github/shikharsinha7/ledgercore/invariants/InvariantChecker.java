package io.github.shikharsinha7.ledgercore.invariants;

import io.github.shikharsinha7.ledgercore.support.Db;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The invariants of {@code docs/invariants.md} as queries over one tenant, one method per invariant. Each method
 * lists what is wrong, each message starting with the invariant's id, so an empty list means it holds.
 *
 * <p>Not here, because something stronger already guarantees them: L-INV-7 (append-only triggers and the app role's
 * privileges; the schema tests), L-INV-14 (a composite foreign key) and L-INV-15 (column types). L-INV-6 and the
 * "same answer" half of L-INV-5 are about what each request got back, so the randomized suite checks them from the
 * outcomes. L-INV-12 comes with webhooks.
 *
 * <p>Every query is limited to one tenant (each test has its own) and reaches entries through the tenant's accounts,
 * so it reads that tenant's rows only, however much the shared test database holds.
 */
public final class InvariantChecker {

    /** A transaction's description starts with this followed by the idempotency key, in the randomized suite. */
    public static final String KEY_TAG = "key:";

    private final Db owner;

    public InvariantChecker(Db owner) {
        this.owner = owner;
    }

    /**
     * Runs every check in one {@code REPEATABLE READ READ ONLY} transaction, so they all see the ledger at the same
     * moment. Checks run one after another as separate statements; at READ COMMITTED a posting landing in between
     * could make two of them disagree about a ledger that is fine.
     */
    public List<String> check(UUID tenant) {
        return owner.readOnlySnapshot(jdbc -> checkWith(jdbc, tenant));
    }

    /** Every check, run on this client: inside whatever transaction the caller has open. */
    public static List<String> checkWith(JdbcClient jdbc, UUID tenant) {
        List<String> found = new ArrayList<>();
        found.addAll(everyTransactionBalances(jdbc, tenant));
        found.addAll(journalSumsToZero(jdbc, tenant));
        found.addAll(balancesMatchTheJournal(jdbc, tenant));
        found.addAll(noCustomerIsOverdrawn(jdbc, tenant));
        found.addAll(noKeyPostedTwice(jdbc, tenant));
        found.addAll(sequencesRunWithoutGaps(jdbc, tenant));
        found.addAll(balanceAfterChainsHold(jdbc, tenant));
        found.addAll(heldMatchesActiveHolds(jdbc, tenant));
        found.addAll(holdsAreChargedOnceAndAsRecorded(jdbc, tenant));
        found.addAll(reversalsExactlyNegateTheirOriginals(jdbc, tenant));
        found.addAll(onePostedEventPerTransaction(jdbc, tenant));
        return found;
    }

    /** L-INV-1: each transaction has at least two entries, and they sum to zero in each currency. */
    static List<String> everyTransactionBalances(JdbcClient jdbc, UUID tenant) {
        return list(jdbc, tenant, """
                SELECT 'L-INV-1: transaction ' || t.id || ' has ' || count(e.id) || ' entries summing to '
                       || COALESCE(SUM(e.amount_minor), 0) || COALESCE(' ' || e.currency, '')
                FROM transactions t LEFT JOIN entries e ON e.transaction_id = t.id
                WHERE t.tenant_id = :tenant
                GROUP BY t.id, e.currency
                HAVING count(e.id) < 2 OR COALESCE(SUM(e.amount_minor), 0) <> 0
                """);
    }

    /** L-INV-2: the tenant's whole journal sums to zero, per currency. */
    static List<String> journalSumsToZero(JdbcClient jdbc, UUID tenant) {
        return list(jdbc, tenant, """
                SELECT 'L-INV-2: the journal sums to ' || SUM(e.amount_minor) || ' ' || e.currency || ', not 0'
                FROM entries e JOIN accounts a ON a.id = e.account_id
                WHERE a.tenant_id = :tenant
                GROUP BY e.currency
                HAVING SUM(e.amount_minor) <> 0
                """);
    }

    /** L-INV-3: each account's stored balance equals the sum of its entries. */
    static List<String> balancesMatchTheJournal(JdbcClient jdbc, UUID tenant) {
        return list(jdbc, tenant, """
                SELECT 'L-INV-3: balance differs from journal, account ' || a.id || ': stored ' || a.balance_minor
                       || ', journal ' || COALESCE(s.total, 0)
                FROM accounts a
                LEFT JOIN LATERAL (SELECT SUM(amount_minor) AS total FROM entries WHERE account_id = a.id) s ON true
                WHERE a.tenant_id = :tenant AND a.balance_minor <> COALESCE(s.total, 0)
                ORDER BY a.id
                """);
    }

    /** L-INV-4: no account that may not go negative has negative available money. */
    static List<String> noCustomerIsOverdrawn(JdbcClient jdbc, UUID tenant) {
        return list(jdbc, tenant, """
                SELECT 'L-INV-4: account ' || id || ' is overdrawn: balance ' || balance_minor || ', held ' || held_minor
                FROM accounts
                WHERE tenant_id = :tenant AND NOT allow_negative AND balance_minor - held_minor < 0
                ORDER BY id
                """);
    }

    /** L-INV-5, the "one effect" half: no idempotency key posted more than one transaction. */
    static List<String> noKeyPostedTwice(JdbcClient jdbc, UUID tenant) {
        return jdbc.sql("""
                        SELECT 'L-INV-5: ' || substr(description, length(:tag) + 1) || ' posted ' || count(*)
                               || ' transactions'
                        FROM transactions
                        WHERE tenant_id = :tenant AND starts_with(description, :tag)
                        GROUP BY description
                        HAVING count(*) > 1
                        ORDER BY description
                        """)
                .param("tenant", tenant).param("tag", KEY_TAG)
                .query(String.class).list();
    }

    /** L-INV-8: per account, account_seq runs 1..n with no gap or repeat, and version equals n. */
    static List<String> sequencesRunWithoutGaps(JdbcClient jdbc, UUID tenant) {
        return list(jdbc, tenant, """
                SELECT 'L-INV-8: sequence gap or version mismatch, account ' || a.id || ': version ' || a.version
                       || ', entries ' || s.n || ', distinct seq ' || s.distinct_seq || ', max seq ' || s.max_seq
                FROM accounts a
                CROSS JOIN LATERAL (SELECT count(*) AS n, count(DISTINCT account_seq) AS distinct_seq,
                                           COALESCE(max(account_seq), 0) AS max_seq
                                    FROM entries WHERE account_id = a.id) s
                WHERE a.tenant_id = :tenant
                  AND (a.version <> s.max_seq OR s.n <> s.max_seq OR s.distinct_seq <> s.n)
                ORDER BY a.id
                """);
    }

    /** L-INV-8: each entry's balance_after is the previous entry's balance_after plus its amount. */
    static List<String> balanceAfterChainsHold(JdbcClient jdbc, UUID tenant) {
        return list(jdbc, tenant, """
                SELECT 'L-INV-8: balance_after chain broken, account ' || account_id || ' at seq ' || account_seq
                FROM (SELECT e.account_id, e.account_seq, e.balance_after_minor,
                             LAG(e.balance_after_minor, 1, 0::bigint)
                               OVER (PARTITION BY e.account_id ORDER BY e.account_seq) + e.amount_minor AS expected
                      FROM entries e JOIN accounts a ON a.id = e.account_id
                      WHERE a.tenant_id = :tenant) t
                WHERE balance_after_minor <> expected
                ORDER BY account_id, account_seq
                """);
    }

    /** L-INV-9: an account's held_minor equals the sum of its ACTIVE holds. */
    static List<String> heldMatchesActiveHolds(JdbcClient jdbc, UUID tenant) {
        return list(jdbc, tenant, """
                SELECT 'L-INV-9: held differs from active holds, account ' || a.id || ': held ' || a.held_minor
                       || ', active holds ' || COALESCE(h.total, 0)
                FROM accounts a
                LEFT JOIN LATERAL (SELECT SUM(amount_minor) AS total FROM holds
                                   WHERE account_id = a.id AND status = 'ACTIVE') h ON true
                WHERE a.tenant_id = :tenant AND a.held_minor <> COALESCE(h.total, 0)
                ORDER BY a.id
                """);
    }

    /**
     * L-INV-10: a CAPTURED hold has exactly one capture transaction, any other hold none, and the capture debited the
     * hold's account exactly the {@code captured_minor} the hold records.
     */
    static List<String> holdsAreChargedOnceAndAsRecorded(JdbcClient jdbc, UUID tenant) {
        List<String> found = new ArrayList<>(list(jdbc, tenant, """
                SELECT 'L-INV-10: hold ' || h.id || ' is ' || h.status || ' with ' || count(t.id) || ' capture transactions'
                FROM holds h LEFT JOIN transactions t ON t.hold_id = h.id
                WHERE h.tenant_id = :tenant
                GROUP BY h.id, h.status
                HAVING count(t.id) <> CASE WHEN h.status = 'CAPTURED' THEN 1 ELSE 0 END
                """));
        found.addAll(list(jdbc, tenant, """
                SELECT 'L-INV-10: hold ' || h.id || ' records ' || COALESCE(h.captured_minor::text, 'nothing')
                       || ' captured, but its account was debited ' || COALESCE((-e.amount_minor)::text, 'nothing')
                FROM holds h
                JOIN transactions t ON t.hold_id = h.id
                LEFT JOIN entries e ON e.transaction_id = t.id AND e.account_id = h.account_id
                WHERE h.tenant_id = :tenant AND e.amount_minor IS DISTINCT FROM -h.captured_minor
                """));
        return found;
    }

    /**
     * L-INV-13: per account, a reversal's entries and its original's add up to zero, so the pair together moved
     * nothing. (At most one reversal per original is {@code UNIQUE (reverses_transaction_id)}'s job; the schema tests
     * show it refusing a second.)
     */
    static List<String> reversalsExactlyNegateTheirOriginals(JdbcClient jdbc, UUID tenant) {
        return list(jdbc, tenant, """
                SELECT 'L-INV-13: reversal ' || r.id || ' and its original ' || r.reverses_transaction_id
                       || ' leave ' || s.total || ' on account ' || s.account_id
                FROM transactions r
                CROSS JOIN LATERAL (SELECT account_id, SUM(amount_minor) AS total FROM entries
                                    WHERE transaction_id IN (r.id, r.reverses_transaction_id)
                                    GROUP BY account_id HAVING SUM(amount_minor) <> 0) s
                WHERE r.tenant_id = :tenant AND r.kind = 'REVERSAL'
                ORDER BY r.id, s.account_id
                """);
    }

    /** L-INV-11: each transaction has exactly one transaction.posted event in the outbox. */
    static List<String> onePostedEventPerTransaction(JdbcClient jdbc, UUID tenant) {
        return list(jdbc, tenant, """
                SELECT 'L-INV-11: transaction ' || t.id || ' has ' || count(o.id) || ' transaction.posted events'
                FROM transactions t
                LEFT JOIN outbox_events o ON o.aggregate_id = t.id::text AND o.event_type = 'transaction.posted'
                WHERE t.tenant_id = :tenant
                GROUP BY t.id
                HAVING count(o.id) <> 1
                """);
    }

    private static List<String> list(JdbcClient jdbc, UUID tenant, String sql) {
        return jdbc.sql(sql).param("tenant", tenant).query(String.class).list();
    }
}
