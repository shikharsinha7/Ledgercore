package io.github.shikharsinha7.ledgercore.mutants;

import static io.github.shikharsinha7.ledgercore.support.TransferCommands.transfer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.shikharsinha7.ledgercore.LedgerIntegrationTest;
import io.github.shikharsinha7.ledgercore.config.Transactions;
import io.github.shikharsinha7.ledgercore.idempotency.IdempotencyRepository;
import io.github.shikharsinha7.ledgercore.outbox.OutboxRepository;
import io.github.shikharsinha7.ledgercore.posting.AccountRepository;
import io.github.shikharsinha7.ledgercore.posting.JournalRepository;
import io.github.shikharsinha7.ledgercore.posting.PessimisticStrategy;
import io.github.shikharsinha7.ledgercore.posting.PostingResult;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Posted;
import io.github.shikharsinha7.ledgercore.posting.PostingStrategy;
import io.github.shikharsinha7.ledgercore.posting.RetryPolicy;
import io.github.shikharsinha7.ledgercore.posting.TransferService;
import io.github.shikharsinha7.ledgercore.support.Concurrently;
import io.github.shikharsinha7.ledgercore.support.Db;
import io.github.shikharsinha7.ledgercore.support.LedgerChecks;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * The control experiment (L-F-11): the same concurrent load run through the real PESSIMISTIC strategy and through
 * {@link NaiveStrategy}. The real one keeps every balance equal to its journal. The naive one loses updates, and the
 * reconciliation queries ({@link LedgerChecks}) show it, even though every single request was answered 201.
 *
 * <p>If the naive run ever came out clean, the load would be too gentle to prove anything about the real one.
 */
@LedgerIntegrationTest
class NaiveStrategyTest {

    private static final int ACCOUNTS = 4;
    private static final long START_BALANCE = 100_000;
    private static final int THREADS = 8;
    private static final int TRANSFERS_PER_THREAD = 200;

    @Autowired
    PessimisticStrategy pessimistic;
    @Autowired
    RetryPolicy retryPolicy;
    @Autowired
    TransferService setup;
    @Autowired
    PostgreSQLContainer postgres;

    // what the naive variant is built from
    @Autowired
    Transactions transactions;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    IdempotencyRepository keys;
    @Autowired
    AccountRepository accountRepository;
    @Autowired
    JournalRepository journal;
    @Autowired
    OutboxRepository outbox;
    @Autowired
    JsonMapper json;

    private LedgerFixtures ledger;
    private LedgerChecks checks;
    private UUID tenant;
    private long[] accounts;

    @BeforeEach
    void fourAccountsWithMoney() {
        Db owner = Db.asOwner(postgres);
        ledger = new LedgerFixtures(owner);
        checks = new LedgerChecks(owner);
        tenant = ledger.newTenant();
        long funding = ledger.newFunding(tenant);
        accounts = new long[ACCOUNTS];
        for (int i = 0; i < ACCOUNTS; i++) {
            accounts[i] = ledger.newCustomer(tenant);
            assertThat(setup.transfer(transfer(tenant, funding, accounts[i], START_BALANCE))).isInstanceOf(Posted.class);
        }
    }

    @Test
    void underThisLoadPessimisticKeepsEveryBalanceEqualToItsJournal() {
        List<PostingResult> results = runLoad(pessimistic, 42);

        assertThat(results).allSatisfy(result -> assertThat(result).isInstanceOf(Posted.class));
        assertThat(customerTotal()).isEqualTo(ACCOUNTS * START_BALANCE);
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    @Test
    void naiveLosesUpdatesAndReconciliationSeesItThoughEveryRequestGot201() {
        NaiveStrategy naive = new NaiveStrategy(transactions, jdbc, keys, accountRepository, journal, outbox, json);

        List<PostingResult> results = runLoad(naive, 42);

        assertThat(results).allSatisfy(result -> assertThat(result).isInstanceOf(Posted.class));
        List<String> found = checks.inconsistencies(tenant);
        assertThat(found)
                .as("the naive strategy came out clean, so this load is too gentle to prove anything")
                .anySatisfy(problem -> assertThat(problem).startsWith("L-INV-3: balance differs from journal"))
                .anySatisfy(problem -> assertThat(problem).startsWith("L-INV-8: balance_after chain broken"));
        // The entries still sum to zero, so the money in the journal is right; the stored balances are not.
        System.out.printf("naive: customer total %d instead of %d; %d inconsistencies, first: %s%n",
                customerTotal(), ACCOUNTS * START_BALANCE, found.size(), found.getFirst());
    }

    /** 8 threads × 200 transfers of 1 to 100 between random pairs of the 4 accounts, all released together. */
    private List<PostingResult> runLoad(PostingStrategy strategy, long seed) {
        TransferService transfers = new TransferService(strategy, retryPolicy);
        return Concurrently.run(THREADS, thread -> {
            Random random = new Random(seed + thread);
            PostingResult last = null;
            for (int i = 0; i < TRANSFERS_PER_THREAD; i++) {
                int from = random.nextInt(ACCOUNTS);
                int to = (from + 1 + random.nextInt(ACCOUNTS - 1)) % ACCOUNTS;   // never the same account
                last = transfers.transfer(transfer(tenant, accounts[from], accounts[to], 1 + random.nextInt(100)));
                if (!(last instanceof Posted)) {
                    return last;   // report the first request that didn't post
                }
            }
            return last;
        });
    }

    private long customerTotal() {
        long total = 0;
        for (long account : accounts) {
            total += ledger.balance(account);
        }
        return total;
    }
}
