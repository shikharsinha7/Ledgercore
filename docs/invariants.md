# Invariants

What LedgerCore guarantees, what enforces each guarantee, and which test checks it. The design behind them is in
[design.md](design.md), section 4.

Rules for this file:

- A test is listed under **Tested by** only once it exists and passes; CI runs all of them on every push. Class and
  method names are exact, so each row can be checked against `src/test`.
- A test that doesn't exist yet is listed under **Still to add**, with the step that adds it (plan section 2.17).
- Every enforcement in the database was also seen failing once: the rule was removed and its test went red. The 24
  schema mutants and their results are listed in `docs/STATUS.md` (step P5).

Test classes are in `src/test/java/io/github/shikharsinha7/ledgercore/`, under `schema/`, `posting/`, `idempotency/` and `api/`. Several
posting tests end with `LedgerChecks`, which runs the reconciliation queries (balance against journal, sequence,
version, `balance_after` chain, zero-sum, one event per transaction) over that test's tenant.

| ID | Invariant | Enforced by | Tested by | Still to add |
|---|---|---|---|---|
| L-INV-1 | Every transaction has at least two entries, and its entries sum to zero in each currency. | Deferred constraint triggers `entries_zero_sum` and `transactions_min_lines`, checked at COMMIT | `JournalConstraintsTest`: `balancedTransactionCommits`, `unbalancedTransactionIsRefusedAtCommit`, `transactionWithOneEntryIsRefusedAtCommit`, `transactionWithNoEntriesIsRefusedAtCommit` | Week 3: `InvariantChecker` asserts no unbalanced transaction after every randomized run |
| L-INV-2 | The whole journal sums to zero. Transfers between customers leave the customer total unchanged. | L-INV-1, plus relative balance updates | Indirectly: every transaction is zero-sum (L-INV-1) | Week 3: `InvariantChecker` global sum; the randomized suite compares customer totals before and after |
| L-INV-3 | Each account's `balance_minor` equals the sum of its entries. | Balance and entries written in one transaction, under the account's row lock | `TransferPostingTest`: `postsATransferAsTwoBalancedEntries`, `manyTransfersBackAndForthKeepTheLedgerConsistent` (with `LedgerChecks`) | Week 2: the `NaiveStrategy` mutant must break it. Week 3: `InvariantChecker`. Week 4: `recon_balance` |
| L-INV-4 | No customer account has negative available money (`balance_minor - held_minor`). | CHECK `accounts_no_overdraft`, plus the funds check in the service | `AccountConstraintsTest`: `customerCannotGoBelowZero`, `heldMoneyCannotBeSpent`, `holdsCannotReserveMoreThanTheBalance`, `customerCanSpendExactlyWhatIsAvailable`, `systemAccountMayGoNegative`. `TransferPostingTest`: `refusesMoreThanTheAvailableMoney`, `heldMoneyCannotBeSpent`, `canSpendExactlyWhatIsAvailable`. `TransferRulesTest`: `availableMoneyIsTheBalanceMinusWhatIsHeld`, `systemAccountsMayGoNegative`. `StoredOutcomesTest.insufficientFundsIsReplayedEvenAfterTheMoneyArrives` (the refusal is stored) | Week 2: 50 threads debit one account; exactly 10 succeed and the CHECK never fires |
| L-INV-5 | One (tenant, idempotency key) has at most one effect, and always gets the same answer. | Primary key of `idempotency_records`, claimed as the first statement | `IdempotencyTest`: `theAnswerIsStoredWithTheKeyInTheSameTransaction`, `sameKeyAndSameRequestReplaysTheStoredAnswerAndMovesNothing`, `aReplayIsTheStoredAnswerNotARecomputation`, `keysBelongToOneTenant`, `aDuplicateWaitsForTheOriginalToCommitThenReplaysIt`, `aDuplicateStillRunningAfterTheWaitIsBusyAndLeavesNoTrace`. Rejections are stored and replayed, and transient failures leave nothing: `StoredOutcomesTest` (all 9 tests), `TransferApiTest.aStoredRejectionIsReplayedWithItsStatusEvenAfterTheMoneyArrives` | Week 2: 16 threads, one key, 100 rounds. Week 3: the `NoIdempotencyStrategy` mutant must be caught |
| L-INV-6 | A key reused with a different request never executes. | Request hash stored with the key and compared on every repeat | `IdempotencyTest.sameKeyWithADifferentRequestIsRefusedAndNothingRuns`. `RequestHasherTest`: `anyChangeInMeaningChangesTheHash`, `theEndpointIsPartOfTheHash`, `matchesAHashComputedIndependently`. Over HTTP: `TransferApiTest`: `theSameKeyForADifferentAmountIs422`, `aRetryWithFieldsInAnotherOrderIsStillTheSameRequest`. `TransferRequestTest.bodiesThatMeanTheSameThingGiveTheSameHash` | — |
| L-INV-7 | Entries and transactions are never changed or deleted. | Append-only triggers; `ledger_app` has only `SELECT` and `INSERT` on the journal | `AppendOnlyTest`: `rowChangesToTheJournalAreRefused`, `truncatingTheJournalIsRefused`. `LedgerAppRoleTest`: `appIsRefused`, `journalStaysProtectedWithTheAppendOnlyTriggerSwitchedOff` | — |
| L-INV-8 | Per account, `account_seq` runs 1..n with no gaps or repeats, `version` equals the highest `account_seq`, and each `balance_after` is the previous one plus the amount. | `UNIQUE (account_id, account_seq)`; `version` bumped only by postings, under the row lock | `JournalConstraintsTest.reusedAccountSequenceNumberIsRefused` (no repeats). `TransferPostingTest`: `postsATransferAsTwoBalancedEntries` (exact `account_seq` and `balance_after` of each entry), `manyTransfersBackAndForthKeepTheLedgerConsistent` (gaps, version and chain, with `LedgerChecks`) | Week 3: `InvariantChecker` after the randomized suite. Week 4: `recon_sequence`, `recon_version`, `recon_chain`, and a freeze that must not bump `version` |
| L-INV-9 | An account's `held_minor` equals the sum of its ACTIVE holds. | Hold flows change both in one transaction | — | Week 4: `recon_held`; the capture/void/expiry race test |
| L-INV-10 | A hold reaches exactly one final state, and is captured at most once. | `UPDATE ... WHERE status = 'ACTIVE'`; `UNIQUE (hold_id)` on `transactions`; the hold CHECKs | `OnceOnlyTest.holdIsCapturedAtMostOnce`. `HoldConstraintsTest`: `captureCannotExceedTheHold`, `capturedHoldMustRecordTheAmount`, `resolvedHoldMustRecordWhen`, `holdAmountMustBePositive` | Week 4: capture, void and expiry race on one hold, 150 rounds |
| L-INV-11 | Every transaction has exactly one `transaction.posted` outbox event. | Event inserted in the same transaction as the posting; partial unique index `outbox_one_posted_event_per_tx` | `OnceOnlyTest.transactionHasAtMostOnePostedEvent` (at most one). `TransferPostingTest.writesOneTransactionPostedEventCarryingTheAnswer` (each transfer writes exactly one, carrying the answer) | Week 3: the `NoOutboxStrategy` mutant must be caught. Week 4: `recon_outbox` |
| L-INV-12 | A consumer applies each `event_id` at most once. | Primary key of `processed_events` | — | Week 5: every event published twice gives one delivery row per endpoint |
| L-INV-13 | A transaction is reversed at most once, by entries that exactly negate it. | `UNIQUE (reverses_transaction_id)`; CHECK `reversal_has_target` | `OnceOnlyTest`: `transactionIsReversedAtMostOnce`, `reversalAndOnlyAReversalPointsAtAnOriginal` | Week 4: the reversal endpoint; its entries compared with the original's; a second reversal gets a stored `409 ALREADY_REVERSED` |
| L-INV-14 | An entry's currency is its account's currency. | Composite foreign key `(account_id, currency)` | `JournalConstraintsTest.entryInAnotherCurrencyThanItsAccountIsRefused`. The service refuses first, with a clean `CURRENCY_MISMATCH`: `TransferPostingTest.refusesAnAccountInAnotherCurrency` | — |
| L-INV-15 | Money is a whole number of minor units, and a request amount is between 1 and 10^12. | `BIGINT` columns; CHECKs on entries and holds; request validation | `MigrationTest.everyMoneyColumnIsBigint`; `JournalConstraintsTest.zeroAmountEntryIsRefused`; `HoldConstraintsTest.holdAmountMustBePositive`. Request amounts: `TransferRequestTest`: `anAmountThatIsNotAWholeNumberFromOneToTenToTheTwelfthIsInvalid` (0, −1, 10^12 + 1, `Long.MAX_VALUE`, too big for a long, `100.0`, `1e3`, `"100"`), `amountBoundariesAreAccepted` | — |

## What LedgerCore does not guarantee

- **That clients use idempotency keys correctly.** A retry sent with a *new* key is a new request, and it executes.
- **Ordering of events across transactions.** Events for one transaction arrive in order. Across transactions,
  consumers use `account_seq` if they need per-account order.
- **Exactly-once delivery of events or webhooks.** Delivery is at-least-once; consumers dedupe by `event_id`.
- **That the cached balance is never wrong.** The app's role can update `accounts`. The journal is protected
  absolutely, and reconciliation reports any balance that disagrees with it.
- **Anything about currency conversion.** A transfer between different currencies is refused.
