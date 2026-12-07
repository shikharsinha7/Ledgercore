package io.github.shikharsinha7.ledgercore.posting;

import static io.github.shikharsinha7.ledgercore.support.TransferCommands.transfer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.shikharsinha7.ledgercore.LedgerIntegrationTest;
import io.github.shikharsinha7.ledgercore.domain.ErrorCode;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Posted;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Rejected;
import io.github.shikharsinha7.ledgercore.support.Db;
import io.github.shikharsinha7.ledgercore.support.LedgerChecks;
import io.github.shikharsinha7.ledgercore.support.LedgerChecks.Snapshot;
import io.github.shikharsinha7.ledgercore.support.LedgerFixtures;
import io.github.shikharsinha7.ledgercore.support.TransferCommands;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import io.github.shikharsinha7.ledgercore.support.Strategies;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What a transfer writes when it succeeds, and that a refused transfer writes nothing. Runs the real service as
 * ledger_app; the owner only creates the tenant and its accounts and reads the results.
 *
 * <p>Balances come from real postings: money enters through the tenant's FUNDING account, a system account allowed
 * to go negative. Alice's account is created before Bob's, so it has the lower id.
 *
 * <p>Runs once per strategy: what a transfer writes and refuses doesn't depend on how it handles concurrency.
 */
@LedgerIntegrationTest
@ParameterizedClass(name = "{0}")
@EnumSource(Strategy.class)
class TransferPostingTest {

    @Parameter
    Strategy strategy;

    @Autowired
    List<PostingStrategy> strategies;

    @Autowired
    RetryPolicy retryPolicy;

    private TransferService transfers;

    @Autowired
    PostgreSQLContainer postgres;

    @Autowired
    JsonMapper json;

    private Db owner;
    private LedgerFixtures ledger;
    private LedgerChecks checks;
    private UUID tenant;
    private long funding;
    private long alice;
    private long bob;

    @BeforeEach
    void aliceHasAThousand() {
        transfers = new TransferService(Strategies.find(strategies, strategy), retryPolicy);
        owner = Db.asOwner(postgres);
        ledger = new LedgerFixtures(owner);
        checks = new LedgerChecks(owner);
        tenant = ledger.newTenant();
        funding = ledger.newFunding(tenant);
        alice = ledger.newCustomer(tenant);
        bob = ledger.newCustomer(tenant);
        assertThat(transfers.transfer(transfer(tenant, funding, alice, 1_000))).isInstanceOf(Posted.class);
    }

    // ----- what a posted transfer writes -----

    @Test
    void postsATransferAsTwoBalancedEntries() {
        Posted posted = (Posted) transfers.transfer(transfer(tenant, alice, bob, 300));

        assertThat(ledger.balance(alice)).isEqualTo(700);
        assertThat(ledger.balance(bob)).isEqualTo(300);
        // Alice's second posting (the deposit was her first), Bob's first. Lowest account id first.
        assertThat(entriesOf(posted.transactionId())).containsExactly(
                List.of(alice, 2L, -300L, 700L),
                List.of(bob, 1L, 300L, 300L));
        assertThat(owner.jdbc().sql("SELECT kind FROM transactions WHERE id = :id AND tenant_id = :tenant")
                .param("id", posted.transactionId()).param("tenant", tenant).query(String.class).single())
                .isEqualTo("TRANSFER");
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    @Test
    void answerDescribesWhatWasWritten() {
        Posted posted = (Posted) transfers.transfer(transfer(tenant, TransferCommands.newKey(), alice, bob, 300, "INR", "rent"));

        JsonNode body = json.readTree(posted.body());
        assertThat(body.get("transaction_id").asString()).isEqualTo(posted.transactionId().toString());
        assertThat(body.get("status").asString()).isEqualTo("POSTED");
        assertThat(body.get("kind").asString()).isEqualTo("TRANSFER");
        assertThat(body.get("amount_minor").asLong()).isEqualTo(300);
        assertThat(body.get("currency").asString()).isEqualTo("INR");
        assertThat(body.get("description").asString()).isEqualTo("rent");
        assertThat(body.get("entries")).hasSize(2);
        JsonNode first = body.get("entries").get(0);
        assertThat(List.of(first.get("account_id").asLong(), first.get("account_seq").asLong(),
                first.get("amount_minor").asLong(), first.get("balance_after_minor").asLong()))
                .isEqualTo(entriesOf(posted.transactionId()).getFirst());
    }

    @Test
    void writesOneTransactionPostedEventCarryingTheAnswer() {
        Posted posted = (Posted) transfers.transfer(transfer(tenant, alice, bob, 300));

        record Event(UUID tenantId, String aggregateType, String eventType, String payload) {}
        List<Event> events = owner.jdbc().sql("""
                        SELECT tenant_id, aggregate_type, event_type, payload::text AS payload
                        FROM outbox_events WHERE aggregate_id = :id
                        """)
                .param("id", posted.transactionId().toString()).query(Event.class).list();

        assertThat(events).hasSize(1);
        assertThat(events.getFirst().tenantId()).isEqualTo(tenant);
        assertThat(events.getFirst().aggregateType()).isEqualTo("transaction");
        assertThat(events.getFirst().eventType()).isEqualTo("transaction.posted");
        // jsonb stores the document in its own normal form (key order, spacing), so compare as JSON, not as text
        assertThat(json.readTree(events.getFirst().payload())).isEqualTo(json.readTree(posted.body()));
    }

    @Test
    void kindIsDerivedFromSystemAccounts() {
        long fees = ledger.newFunding(tenant);   // any account with allow_negative is a system account

        Posted deposit = (Posted) transfers.transfer(transfer(tenant, funding, bob, 50));
        Posted withdrawal = (Posted) transfers.transfer(transfer(tenant, alice, fees, 50));
        Posted betweenSystemAccounts = (Posted) transfers.transfer(transfer(tenant, funding, fees, 50));

        assertThat(kindOf(deposit)).isEqualTo("DEPOSIT");
        assertThat(kindOf(withdrawal)).isEqualTo("WITHDRAWAL");
        assertThat(kindOf(betweenSystemAccounts)).isEqualTo("TRANSFER");
    }

    @Test
    void canSpendExactlyWhatIsAvailable() {
        assertThat(transfers.transfer(transfer(tenant, alice, bob, 1_000))).isInstanceOf(Posted.class);

        assertThat(ledger.balance(alice)).isZero();
    }

    @Test
    void manyTransfersBackAndForthKeepTheLedgerConsistent() {
        for (int round = 0; round < 10; round++) {
            assertThat(transfers.transfer(transfer(tenant, alice, bob, 50))).isInstanceOf(Posted.class);
            assertThat(transfers.transfer(transfer(tenant, bob, alice, 30))).isInstanceOf(Posted.class);
        }

        assertThat(ledger.balance(alice)).isEqualTo(800);
        assertThat(ledger.balance(bob)).isEqualTo(200);
        assertThat(checks.inconsistencies(tenant)).isEmpty();
    }

    // ----- refused transfers write nothing -----

    @Test
    void refusesATransferToTheSameAccount() {
        assertRefusedAndNothingWritten(transfer(tenant, alice, alice, 100), ErrorCode.SAME_ACCOUNT,
                "the source and destination are the same account");
    }

    @Test
    void refusesMoreThanTheAvailableMoney() {
        assertRefusedAndNothingWritten(transfer(tenant, alice, bob, 1_001), ErrorCode.INSUFFICIENT_FUNDS,
                "account " + alice + " has 1000 available; the transfer needs 1001");
    }

    @Test
    void heldMoneyCannotBeSpent() {
        ledger.authorizeHold(tenant, alice, 800);

        assertRefusedAndNothingWritten(transfer(tenant, alice, bob, 300), ErrorCode.INSUFFICIENT_FUNDS,
                "account " + alice + " has 200 available; the transfer needs 300");
    }

    @Test
    void refusesAnAccountThatDoesNotExist() {
        long missing = Long.MAX_VALUE;

        assertRefusedAndNothingWritten(transfer(tenant, alice, missing, 100), ErrorCode.ACCOUNT_NOT_FOUND,
                "account " + missing + " was not found");
    }

    @Test
    void anotherTenantsAccountLooksExactlyLikeAMissingOne() {
        UUID otherTenant = ledger.newTenant();
        long theirs = ledger.newCustomer(otherTenant);
        Snapshot theirsBefore = checks.snapshot(otherTenant);

        assertRefusedAndNothingWritten(transfer(tenant, alice, theirs, 100), ErrorCode.ACCOUNT_NOT_FOUND,
                "account " + theirs + " was not found");
        assertThat(checks.snapshot(otherTenant)).isEqualTo(theirsBefore);
    }

    @Test
    void refusesAFrozenAccount() {
        owner.jdbc().sql("UPDATE accounts SET status = 'FROZEN' WHERE id = :id").param("id", bob).update();

        assertRefusedAndNothingWritten(transfer(tenant, alice, bob, 100), ErrorCode.ACCOUNT_NOT_ACTIVE,
                "account " + bob + " is FROZEN");
    }

    @Test
    void refusesAnAccountInAnotherCurrency() {
        long dollars = ledger.newAccount(tenant, "USD", false);

        assertRefusedAndNothingWritten(transfer(tenant, alice, dollars, 100), ErrorCode.CURRENCY_MISMATCH,
                "account " + dollars + " holds USD; the transfer is in INR");
    }

    // ----- helpers -----

    private void assertRefusedAndNothingWritten(TransferCommand command, ErrorCode expected, String expectedDetail) {
        Snapshot before = checks.snapshot(tenant);

        PostingResult result = transfers.transfer(command);

        assertThat(result).isInstanceOf(Rejected.class);
        Rejected rejected = (Rejected) result;
        assertThat(rejected.code()).isEqualTo(expected);
        assertThat(json.readTree(rejected.body())).isEqualTo(json.readTree("""
                {"type": "about:blank", "title": "%s", "status": %d, "detail": "%s", "code": "%s"}
                """.formatted(expected.httpStatus() == 404 ? "Not Found" : "Unprocessable Content",
                expected.httpStatus(), expectedDetail, expected.name())));
        assertThat(checks.snapshot(tenant)).isEqualTo(before);
    }

    /** Each entry of the transaction as [account_id, account_seq, amount_minor, balance_after_minor], by account id. */
    private List<List<Long>> entriesOf(UUID transactionId) {
        return owner.jdbc().sql("""
                        SELECT account_id, account_seq, amount_minor, balance_after_minor
                        FROM entries WHERE transaction_id = :id ORDER BY account_id
                        """)
                .param("id", transactionId)
                .query((rs, row) -> List.of(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4)))
                .list();
    }

    private String kindOf(Posted posted) {
        return owner.jdbc().sql("SELECT kind FROM transactions WHERE id = :id")
                .param("id", posted.transactionId()).query(String.class).single();
    }
}
