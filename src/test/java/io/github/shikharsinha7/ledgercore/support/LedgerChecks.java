package io.github.shikharsinha7.ledgercore.support;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Consistency checks over one tenant's part of the ledger, run as the owner. Each query lists what is wrong, so an
 * empty result means the rule holds. They are the reference's reconciliation queries (section 2.7), limited to one
 * tenant because every test has its own tenant.
 */
public final class LedgerChecks {

    private final Db owner;

    public LedgerChecks(Db owner) {
        this.owner = owner;
    }

    /** Every broken rule found, described in words. Empty means consistent. */
    public List<String> inconsistencies(UUID tenant) {
        JdbcClient jdbc = owner.jdbc();
        List<String> found = new ArrayList<>();

        // L-INV-1: each transaction has at least two entries, summing to zero per currency
        jdbc.sql("""
                        SELECT t.id::text FROM transactions t LEFT JOIN entries e ON e.transaction_id = t.id
                        WHERE t.tenant_id = :tenant GROUP BY t.id, e.currency
                        HAVING count(e.id) < 2 OR COALESCE(SUM(e.amount_minor), 0) <> 0
                        """)
                .param("tenant", tenant).query(String.class).list()
                .forEach(id -> found.add("transaction " + id + " is unbalanced or has fewer than two entries"));

        // L-INV-3: balance_minor equals the sum of the account's entries
        jdbc.sql("""
                        SELECT a.id || ': stored ' || a.balance_minor || ', journal ' || COALESCE(s.total, 0)
                        FROM accounts a
                        LEFT JOIN (SELECT account_id, SUM(amount_minor) AS total FROM entries GROUP BY account_id) s
                               ON s.account_id = a.id
                        WHERE a.tenant_id = :tenant AND a.balance_minor <> COALESCE(s.total, 0)
                        """)
                .param("tenant", tenant).query(String.class).list()
                .forEach(row -> found.add("balance differs from journal, account " + row));

        // L-INV-8: account_seq runs 1..n, version = n, and balance_after follows the previous balance_after
        jdbc.sql("""
                        SELECT a.id || ': version ' || a.version || ', entries ' || COALESCE(s.n, 0)
                               || ', max seq ' || COALESCE(s.max_seq, 0)
                        FROM accounts a
                        LEFT JOIN (SELECT account_id, count(*) AS n, max(account_seq) AS max_seq
                                   FROM entries GROUP BY account_id) s ON s.account_id = a.id
                        WHERE a.tenant_id = :tenant
                          AND (a.version <> COALESCE(s.max_seq, 0) OR COALESCE(s.n, 0) <> COALESCE(s.max_seq, 0))
                        """)
                .param("tenant", tenant).query(String.class).list()
                .forEach(row -> found.add("sequence gap or version mismatch, account " + row));
        jdbc.sql("""
                        SELECT account_id || ' at seq ' || account_seq FROM (
                          SELECT e.account_id, e.account_seq, e.balance_after_minor,
                                 LAG(e.balance_after_minor, 1, 0::bigint)
                                   OVER (PARTITION BY e.account_id ORDER BY e.account_seq) + e.amount_minor AS expected
                          FROM entries e JOIN accounts a ON a.id = e.account_id WHERE a.tenant_id = :tenant) t
                        WHERE balance_after_minor <> expected
                        """)
                .param("tenant", tenant).query(String.class).list()
                .forEach(row -> found.add("balance_after chain broken, account " + row));

        // L-INV-11: each transaction has exactly one transaction.posted event
        jdbc.sql("""
                        SELECT t.id::text || ' has ' || count(o.id) || ' events' FROM transactions t
                        LEFT JOIN outbox_events o ON o.aggregate_id = t.id::text AND o.event_type = 'transaction.posted'
                        WHERE t.tenant_id = :tenant GROUP BY t.id HAVING count(o.id) <> 1
                        """)
                .param("tenant", tenant).query(String.class).list()
                .forEach(row -> found.add("transaction " + row));
        return found;
    }

    /** Everything a rejected request must leave untouched: row counts, and each account's balance, held and version. */
    public Snapshot snapshot(UUID tenant) {
        JdbcClient jdbc = owner.jdbc();
        long transactions = count(jdbc, "SELECT count(*) FROM transactions WHERE tenant_id = :tenant", tenant);
        long entries = count(jdbc,
                "SELECT count(*) FROM entries e JOIN accounts a ON a.id = e.account_id WHERE a.tenant_id = :tenant", tenant);
        long events = count(jdbc, "SELECT count(*) FROM outbox_events WHERE tenant_id = :tenant", tenant);
        List<String> accounts = jdbc.sql("""
                        SELECT id || ': balance ' || balance_minor || ', held ' || held_minor || ', version ' || version
                        FROM accounts WHERE tenant_id = :tenant ORDER BY id
                        """)
                .param("tenant", tenant).query(String.class).list();
        return new Snapshot(transactions, entries, events, accounts);
    }

    public record Snapshot(long transactions, long entries, long outboxEvents, List<String> accounts) {
    }

    private static long count(JdbcClient jdbc, String sql, UUID tenant) {
        return jdbc.sql(sql).param("tenant", tenant).query(Long.class).single();
    }
}
