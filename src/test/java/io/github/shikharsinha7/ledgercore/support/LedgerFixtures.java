package io.github.shikharsinha7.ledgercore.support;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Test data, created as the owner. Every test gets its own tenant, so tests never see each other's rows and never need
 * to delete anything (the journal can't be deleted anyway).
 *
 * <p>Balances only ever come from complete, correct postings: lock the accounts in ascending id order, change each
 * balance relative to itself, and write the matching entries. Setting {@code balance_minor} directly would leave the
 * journal and the balances disagreeing, and every later reconciliation check would report it. The SQL here follows
 * the verified statements in the reference (section 2.7).
 */
public final class LedgerFixtures {

    public static final String INR = "INR";

    private final Db owner;
    private final Map<UUID, String> keys = new HashMap<>();

    public LedgerFixtures(Db owner) {
        this.owner = owner;
    }

    /** A new API key for the tenant, made by {@code ops/new-api-key.sql} as written. */
    public String newApiKey(UUID tenant) {
        return (String) OpsScripts.run(owner, "new-api-key.sql", Map.of("tenant", tenant.toString())).getFirst()
                .get("api_key");
    }

    /** {@code Authorization} header value for the tenant: {@code Bearer} and a key made for it once. */
    public String bearer(UUID tenant) {
        return "Bearer " + keys.computeIfAbsent(tenant, this::newApiKey);
    }

    public UUID newTenant() {
        return owner.jdbc().sql("INSERT INTO tenants (name) VALUES ('test') RETURNING id").query(UUID.class).single();
    }

    public long newAccount(UUID tenant, String currency, boolean allowNegative) {
        return owner.jdbc()
                .sql("INSERT INTO accounts (tenant_id, currency, allow_negative) VALUES (:tenant, :currency, :neg) RETURNING id")
                .param("tenant", tenant)
                .param("currency", currency)
                .param("neg", allowNegative)
                .query(Long.class)
                .single();
    }

    /** {@code count} customer accounts in INR, in one statement. Returns their ids, lowest first. */
    public List<Long> newCustomers(UUID tenant, int count) {
        return owner.jdbc()
                .sql("""
                        INSERT INTO accounts (tenant_id, currency, allow_negative)
                        SELECT :tenant, :currency, false FROM generate_series(1, :count)
                        RETURNING id
                        """)
                .param("tenant", tenant).param("currency", INR).param("count", count)
                .query(Long.class).list().stream().sorted().toList();
    }

    /** A customer account in INR: may never go below zero. */
    public long newCustomer(UUID tenant) {
        return newAccount(tenant, INR, false);
    }

    /** A system account in INR that money enters through: allowed to go negative. */
    public long newFunding(UUID tenant) {
        return newAccount(tenant, INR, true);
    }

    public UUID deposit(UUID tenant, long funding, long customer, long amountMinor) {
        return post(tenant, "DEPOSIT", lines(funding, -amountMinor, customer, amountMinor));
    }

    public UUID transfer(UUID tenant, long from, long to, long amountMinor) {
        return post(tenant, "TRANSFER", lines(from, -amountMinor, to, amountMinor));
    }

    /** One complete posting in its own transaction: the header, then one entry per account. */
    public UUID post(UUID tenant, String kind, Map<Long, Long> amountByAccount) {
        UUID transactionId = UUID.randomUUID();
        owner.transaction(tx -> {
            insertTransaction(tx, transactionId, tenant, kind);
            postLines(tx, transactionId, INR, amountByAccount);
        });
        return transactionId;
    }

    /** Reserves an amount on an account: raises held_minor and inserts an ACTIVE hold that expires in an hour. */
    public UUID authorizeHold(UUID tenant, long account, long amountMinor) {
        UUID holdId = UUID.randomUUID();
        owner.transaction(tx -> {
            lockAccounts(tx, List.of(account));
            tx.sql("UPDATE accounts SET held_minor = held_minor + :amount WHERE id = :id")
                    .param("amount", amountMinor).param("id", account).update();
            tx.sql("""
                            INSERT INTO holds (id, tenant_id, account_id, currency, amount_minor, expires_at)
                            VALUES (:id, :tenant, :account, :currency, :amount, clock_timestamp() + interval '1 hour')
                            """)
                    .param("id", holdId).param("tenant", tenant).param("account", account)
                    .param("currency", INR).param("amount", amountMinor)
                    .update();
        });
        return holdId;
    }

    /**
     * Captures the whole hold into another account: flips the hold to CAPTURED, releases it and debits the source in
     * one statement, credits the destination, and records a HOLD_CAPTURE transaction linked to the hold.
     */
    public UUID captureHold(UUID tenant, UUID holdId, long toAccount) {
        UUID captureId = UUID.randomUUID();
        owner.transaction(tx -> {
            record Hold(long accountId, long amountMinor) {}
            Hold hold = tx.sql("SELECT account_id, amount_minor FROM holds WHERE id = :id")
                    .param("id", holdId).query(Hold.class).single();
            lockAccounts(tx, List.of(hold.accountId(), toAccount));

            int flipped = tx.sql("""
                            UPDATE holds SET status = 'CAPTURED', captured_minor = amount_minor, resolved_at = clock_timestamp()
                            WHERE id = :id AND status = 'ACTIVE' AND expires_at > clock_timestamp()
                            """)
                    .param("id", holdId).update();
            if (flipped != 1) {
                throw new IllegalStateException("hold " + holdId + " is not active");
            }
            tx.sql("INSERT INTO transactions (id, tenant_id, kind, hold_id) VALUES (:id, :tenant, 'HOLD_CAPTURE', :hold)")
                    .param("id", captureId).param("tenant", tenant).param("hold", holdId).update();

            for (long account : Stream.of(hold.accountId(), toAccount).sorted().toList()) {
                boolean isSource = account == hold.accountId();
                Posted posted = isSource
                        ? tx.sql("""
                                UPDATE accounts SET held_minor = held_minor - :amount, balance_minor = balance_minor - :amount,
                                                    version = version + 1
                                WHERE id = :id RETURNING balance_minor, version
                                """)
                            .param("amount", hold.amountMinor()).param("id", account).query(Posted.class).single()
                        : applyDelta(tx, account, hold.amountMinor());
                insertEntry(tx, captureId, account, INR, posted, isSource ? -hold.amountMinor() : hold.amountMinor());
            }
        });
        return captureId;
    }

    /** Posts the reversal of a transaction: a REVERSAL transaction whose entries negate the original's. */
    public UUID reverse(UUID tenant, UUID originalId) {
        UUID reversalId = UUID.randomUUID();
        owner.transaction(tx -> {
            tx.sql("""
                            INSERT INTO transactions (id, tenant_id, kind, reverses_transaction_id)
                            VALUES (:id, :tenant, 'REVERSAL', :original)
                            ON CONFLICT (reverses_transaction_id) DO NOTHING RETURNING id
                            """)
                    .param("id", reversalId).param("tenant", tenant).param("original", originalId)
                    .query(UUID.class).optional()
                    .orElseThrow(() -> new IllegalStateException(originalId + " is already reversed"));

            record Line(long accountId, long amountMinor) {}
            Map<Long, Long> negated = new LinkedHashMap<>();
            tx.sql("SELECT account_id, amount_minor FROM entries WHERE transaction_id = :id")
                    .param("id", originalId).query(Line.class).list()
                    .forEach(line -> negated.put(line.accountId(), -line.amountMinor()));
            postLines(tx, reversalId, INR, negated);
        });
        return reversalId;
    }

    public long balance(long account) {
        return owner.jdbc().sql("SELECT balance_minor FROM accounts WHERE id = :id")
                .param("id", account).query(Long.class).single();
    }

    // ----- building blocks, also used directly by tests that write a transaction step by step -----

    public static void insertTransaction(JdbcClient tx, UUID id, UUID tenant, String kind) {
        insertTransaction(tx, id, tenant, kind, null);
    }

    public static void insertTransaction(JdbcClient tx, UUID id, UUID tenant, String kind, String description) {
        tx.sql("INSERT INTO transactions (id, tenant_id, kind, description) VALUES (:id, :tenant, :kind, :description)")
                .param("id", id).param("tenant", tenant).param("kind", kind).param("description", description)
                .update();
    }

    /**
     * One entry per account, the way the service posts: lock the accounts in ascending id order, change each balance
     * relative to itself (bumping version), and give the entry the new version as its account_seq and the new balance
     * as its balance_after.
     */
    public static void postLines(JdbcClient tx, UUID transactionId, String currency, Map<Long, Long> amountByAccount) {
        List<Long> accounts = amountByAccount.keySet().stream().sorted().toList();
        lockAccounts(tx, accounts);
        for (long account : accounts) {
            long amount = amountByAccount.get(account);
            insertEntry(tx, transactionId, account, currency, applyDelta(tx, account, amount), amount);
        }
    }

    public static void lockAccounts(JdbcClient tx, List<Long> accounts) {
        tx.sql("SELECT id FROM accounts WHERE id IN (:ids) ORDER BY id FOR UPDATE")
                .param("ids", accounts).query(Long.class).list();
    }

    /** The account's new balance and version after a posting. */
    public record Posted(long balanceMinor, long version) {}

    private static Posted applyDelta(JdbcClient tx, long account, long delta) {
        return tx.sql("""
                        UPDATE accounts SET balance_minor = balance_minor + :delta, version = version + 1
                        WHERE id = :id RETURNING balance_minor, version
                        """)
                .param("delta", delta).param("id", account)
                .query(Posted.class).single();
    }

    private static void insertEntry(JdbcClient tx, UUID transactionId, long account, String currency, Posted posted,
                                    long amount) {
        tx.sql("""
                        INSERT INTO entries (transaction_id, account_id, currency, account_seq, amount_minor, balance_after_minor)
                        VALUES (:tx, :account, :currency, :seq, :amount, :after)
                        """)
                .param("tx", transactionId).param("account", account).param("currency", currency)
                .param("seq", posted.version()).param("amount", amount).param("after", posted.balanceMinor())
                .update();
    }

    /** Two lines in insertion order (Map.of has no order, and a readable test should list lines as written). */
    private static Map<Long, Long> lines(long account1, long amount1, long account2, long amount2) {
        Map<Long, Long> lines = new LinkedHashMap<>();
        lines.put(account1, amount1);
        lines.put(account2, amount2);
        return lines;
    }
}
