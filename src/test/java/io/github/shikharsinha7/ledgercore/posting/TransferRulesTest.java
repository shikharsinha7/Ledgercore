package io.github.shikharsinha7.ledgercore.posting;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.shikharsinha7.ledgercore.domain.ErrorCode;
import io.github.shikharsinha7.ledgercore.domain.Problem;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The business rules on their own: no database, no Spring. */
class TransferRulesTest {

    private static final UUID TENANT = UUID.randomUUID();

    @Test
    void sameAccountIsRefusedBeforeAnythingIsLocked() {
        assertThat(code(TransferRules.sameAccount(command(1, 1, 100)))).isEqualTo(ErrorCode.SAME_ACCOUNT);
        assertThat(TransferRules.sameAccount(command(1, 2, 100))).isEmpty();
    }

    @Test
    void passesWhenEverythingIsInOrder() {
        assertThat(TransferRules.check(command(1, 2, 100), List.of(customer(1, 100), customer(2, 0)))).isEmpty();
    }

    @Test
    void eitherAccountMissingIsNotFound() {
        assertThat(TransferRules.check(command(1, 2, 100), List.of(customer(2, 0))).orElseThrow())
                .isEqualTo(new Problem(ErrorCode.ACCOUNT_NOT_FOUND, "account 1 was not found"));
        assertThat(TransferRules.check(command(1, 2, 100), List.of(customer(1, 500))).orElseThrow())
                .isEqualTo(new Problem(ErrorCode.ACCOUNT_NOT_FOUND, "account 2 was not found"));
    }

    @Test
    void frozenOrClosedOnEitherSideIsNotActive() {
        AccountRow frozen = new AccountRow(2, "INR", false, 0, 0, 0, "FROZEN");
        AccountRow closed = new AccountRow(1, "INR", false, 500, 0, 3, "CLOSED");

        assertThat(code(TransferRules.check(command(1, 2, 100), List.of(customer(1, 500), frozen))))
                .isEqualTo(ErrorCode.ACCOUNT_NOT_ACTIVE);
        assertThat(code(TransferRules.check(command(1, 2, 100), List.of(closed, customer(2, 0)))))
                .isEqualTo(ErrorCode.ACCOUNT_NOT_ACTIVE);
    }

    @Test
    void eitherAccountInAnotherCurrencyIsAMismatch() {
        AccountRow dollars = new AccountRow(2, "USD", false, 0, 0, 0, "ACTIVE");

        assertThat(TransferRules.check(command(1, 2, 100), List.of(customer(1, 500), dollars)).orElseThrow())
                .isEqualTo(new Problem(ErrorCode.CURRENCY_MISMATCH, "account 2 holds USD; the transfer is in INR"));
    }

    @Test
    void availableMoneyIsTheBalanceMinusWhatIsHeld() {
        AccountRow halfHeld = new AccountRow(1, "INR", false, 1_000, 500, 1, "ACTIVE");

        assertThat(TransferRules.check(command(1, 2, 500), List.of(halfHeld, customer(2, 0)))).isEmpty();
        assertThat(TransferRules.check(command(1, 2, 501), List.of(halfHeld, customer(2, 0))).orElseThrow())
                .isEqualTo(new Problem(ErrorCode.INSUFFICIENT_FUNDS, "account 1 has 500 available; the transfer needs 501"));
    }

    @Test
    void systemAccountsMayGoNegative() {
        AccountRow funding = new AccountRow(1, "INR", true, -5_000, 0, 7, "ACTIVE");

        assertThat(TransferRules.check(command(1, 2, 100), List.of(funding, customer(2, 0)))).isEmpty();
    }

    @Test
    void anInactiveAccountIsReportedBeforeAMismatchOrMissingMoney() {
        AccountRow frozenDollars = new AccountRow(2, "USD", false, 0, 0, 0, "FROZEN");

        assertThat(code(TransferRules.check(command(1, 2, 10_000), List.of(customer(1, 0), frozenDollars))))
                .isEqualTo(ErrorCode.ACCOUNT_NOT_ACTIVE);
    }

    private static TransferCommand command(long from, long to, long amount) {
        return new TransferCommand(TENANT, "key", new byte[32], from, to, amount, "INR", null);
    }

    private static AccountRow customer(long id, long balance) {
        return new AccountRow(id, "INR", false, balance, 0, 1, "ACTIVE");
    }

    private static ErrorCode code(Optional<Problem> problem) {
        return problem.orElseThrow().code();
    }
}
