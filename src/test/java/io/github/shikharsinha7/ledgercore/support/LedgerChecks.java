package io.github.shikharsinha7.ledgercore.support;

import io.github.shikharsinha7.ledgercore.invariants.InvariantChecker;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Consistency checks over one tenant's part of the ledger, run as the owner: the invariant checks, and a snapshot of
 * what a rejected request must leave untouched. Every test has its own tenant, so the checks are limited to it.
 */
public final class LedgerChecks {

    private final Db owner;

    public LedgerChecks(Db owner) {
        this.owner = owner;
    }

    /**
     * Every broken invariant found, each message starting with the invariant's id. Empty means consistent. All the
     * checks run in one read-only snapshot ({@link InvariantChecker}).
     */
    public List<String> inconsistencies(UUID tenant) {
        return new InvariantChecker(owner).check(tenant);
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
