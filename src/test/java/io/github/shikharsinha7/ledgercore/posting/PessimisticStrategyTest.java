package io.github.shikharsinha7.ledgercore.posting;

import static io.github.shikharsinha7.ledgercore.support.TransferCommands.transfer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.shikharsinha7.ledgercore.LedgerIntegrationTest;
import io.github.shikharsinha7.ledgercore.config.Transactions;
import io.github.shikharsinha7.ledgercore.idempotency.IdempotencyRepository;
import io.github.shikharsinha7.ledgercore.outbox.OutboxRepository;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Posted;
import io.github.shikharsinha7.ledgercore.support.Db;
import io.github.shikharsinha7.ledgercore.support.LedgerChecks;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * L-F-24 for PESSIMISTIC: once a transfer holds its row locks, nothing can change those rows until it commits. A
 * freeze that arrives in the middle doesn't fail and isn't lost: it waits, then applies after the transfer.
 */
@LedgerIntegrationTest
class PessimisticStrategyTest {

    @Autowired
    RetryPolicy retryPolicy;
    @Autowired
    TransferService setup;
    @Autowired
    PostgreSQLContainer postgres;

    // what a variant of the strategy is built from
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

    private final ExecutorService elsewhere = Executors.newSingleThreadExecutor();

    @AfterEach
    void stopExecutor() {
        elsewhere.shutdownNow();
    }

    @Test
    void aFreezeWaitsUntilTheTransferHoldingTheLockCommits() throws Exception {
        Db owner = Db.asOwner(postgres);
        LedgerFixtures ledger = new LedgerFixtures(owner);
        UUID tenant = ledger.newTenant();
        long funding = ledger.newFunding(tenant);
        long alice = ledger.newCustomer(tenant);
        long bob = ledger.newCustomer(tenant);
        assertThat(setup.transfer(transfer(tenant, funding, alice, 1_000))).isInstanceOf(Posted.class);
        long[] freezeWasStillWaiting = {0};

        PessimisticStrategy strategy = new PessimisticStrategy(transactions, jdbc, keys, accountRepository, journal,
                outbox, json) {
            @Override
            protected List<AccountRow> loadAccounts(TransferCommand command) {
                List<AccountRow> locked = super.loadAccounts(command);   // both rows are locked from here on
                Future<Integer> freeze = elsewhere.submit(() -> owner.jdbc()
                        .sql("UPDATE accounts SET status = 'FROZEN' WHERE id = :id").param("id", bob).update());
                try {
                    Thread.sleep(300);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                freezeWasStillWaiting[0] = freeze.isDone() ? 0 : 1;
                return locked;
            }
        };

        PostingResult result = new TransferService(strategy, retryPolicy).transfer(transfer(tenant, alice, bob, 300));

        assertThat(freezeWasStillWaiting[0]).as("the freeze waited for the transfer's lock").isEqualTo(1);
        assertThat(result).as("Bob was ACTIVE when the rows were locked").isInstanceOf(Posted.class);
        assertThat(ledger.balance(bob)).isEqualTo(300);
        awaitStatus(owner, bob, "FROZEN");   // and the freeze applied once the transfer committed
        assertThat(new LedgerChecks(owner).inconsistencies(tenant)).isEmpty();
    }

    private static void awaitStatus(Db owner, long account, String status) throws InterruptedException {
        for (int i = 0; i < 100; i++) {
            String now = owner.jdbc().sql("SELECT status FROM accounts WHERE id = :id").param("id", account)
                    .query(String.class).single();
            if (now.equals(status)) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("account " + account + " never became " + status);
    }
}
