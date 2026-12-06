# Failure modes

What can go wrong, what LedgerCore does about it, how you'd notice in production, and which test exercises it. The
design behind it is in [design.md](design.md), section 5.

Rules for this file are the same as for [invariants.md](invariants.md): a test is listed under **Test** only once
it exists and passes (CI runs all of them on every push); otherwise the row says which step adds it. A row with no
test says why.

The metric names are the ones planned for week 6 (plan section 2.15). They don't exist yet.

| ID | What goes wrong | What the system does | How it's noticed | Test |
|---|---|---|---|---|
| L-F-1 | The client retries after a success | Replays the stored response; nothing new is posted | `ledger_idempotent_replays_total` | `IdempotencyTest`: `sameKeyAndSameRequestReplaysTheStoredAnswerAndMovesNothing`, `aReplayIsTheStoredAnswerNotARecomputation` |
| L-F-2 | The client times out, then retries without knowing the outcome | A fresh run if nothing committed; a replay if it did | Same | Week 5: crash test |
| L-F-3 | Same key, different request | `422 IDEMPOTENCY_KEY_REUSED`; nothing runs | `ledger_idempotency_mismatch_total` | `IdempotencyTest.sameKeyWithADifferentRequestIsRefusedAndNothingRuns`. Over HTTP: `TransferApiTest.theSameKeyForADifferentAmountIs422` |
| L-F-4 | Several copies of one request arrive at once | One runs. The others wait on the key's primary key, then replay, or get `409 REQUEST_IN_PROGRESS` after `lock_timeout` | Replay and lock-timeout counters | `IdempotencyTest`: `aDuplicateWaitsForTheOriginalToCommitThenReplaysIt`, `aDuplicateStillRunningAfterTheWaitIsBusyAndLeavesNoTrace` (one 2 s wait, then `Busy`; nothing stored; the key works afterwards). Week 2: 16 threads, one key, 100 rounds |
| L-F-5 | The app is killed before COMMIT | PostgreSQL rolls the whole transaction back: no key, no money moved | Nothing to repair; the client retries | Week 5: crash test |
| L-F-6 | The app is killed after COMMIT, before answering | Money moved; the client's retry is a replay | Replay counter | Week 5: crash test |
| L-F-7 | PostgreSQL is killed mid-load | Each transaction is kept whole or lost whole (write-ahead log); clients see errors and retry | Connection errors | **No test.** The variant that kills PostgreSQL is in the Stretch tier, not built for v1.0. The behaviour is PostgreSQL's own durability guarantee |
| L-F-8 | A→B and B→A at the same time | Accounts are locked in ascending id order, so no deadlock. If one happens anyway (a bug), `40P01` is retried and counted | `ledger_deadlocks_total` must stay 0 | The order itself: `LockOrderTest.locksTheLowerIdFirstEvenWhenMoneyMovesTheOtherWay`. Week 2: ping-pong test (0 deadlocks). Week 3: the `UnorderedLockStrategy` mutant must produce deadlocks |
| L-F-9 | Serialization failure under the SERIALIZABLE strategy | Retried with jittered backoff; `503 TRY_AGAIN` after the last attempt | `ledger_serialization_failures_total` | The retry, with a real 40001 raised after the key claim: `StoredOutcomesTest`: `aSerializationFailureIsRetriedAndOnlyTheSuccessfulAttemptIsKept`, `whenTheRetriesRunOutNothingIsStoredAndTheKeyStaysUsable`. Week 2: the SERIALIZABLE strategy itself |
| L-F-10 | Optimistic version conflict | Retried; `503 TRY_AGAIN` after the last attempt | `ledger_optimistic_retries_total` | Week 2: OPTIMISTIC strategy tests; hot-account test |
| L-F-11 | Lost update from a read-modify-write in Java | Money created or destroyed. Only the test-only naive strategy does this | Reconciliation drift | Week 2: `NaiveStrategy` must fail the checks |
| L-F-12 | Two debits race for one balance | One gets a stored `422 INSUFFICIENT_FUNDS`. The CHECK is the backstop, and if it ever fires it's a bug | `ledger_check_violation_total` must stay 0 | One request at a time: `TransferPostingTest.refusesMoreThanTheAvailableMoney`. Backstop: `AccountConstraintsTest.customerCannotGoBelowZero`. If the backstop ever fires, it's a bug: not retried, not stored, a plain `500` (`StoredOutcomesTest.aCheckViolationIsABugThatIsNeitherRetriedNorStored`, `ApiExceptionHandlerTest.aCheckViolationIsA500WithNothingInternalInTheBody`). Week 2: 50 threads debit one account |
| L-F-13 | Expiry races a capture or a void | Exactly one wins: a conditional update on `status = 'ACTIVE'` | Hold state counts | Backstop: `OnceOnlyTest.holdIsCapturedAtMostOnce`. Week 4: race test |
| L-F-14 | Capture of an expired hold | `409 HOLD_EXPIRED` | Counter | Week 4: hold tests |
| L-F-15 | Kafka is down | Outbox rows pile up; the publisher keeps retrying; transfers are unaffected | `ledger_outbox_unpublished`, oldest-age gauge | Week 5: stop Kafka, post transfers, start Kafka, every event arrives once |
| L-F-16 | The publisher dies after Kafka's ack, before marking the row | The event is sent again; the consumer dedupes it | Duplicate counter | Week 5: outbox test with a forced crash |
| L-F-17 | A webhook endpoint is down or slow | Backoff; `DEAD` after 10 attempts; postings unaffected | Delivery status counts | Week 5: webhook test with a stub server |
| L-F-18 | Someone replays or forges a webhook | HMAC signature over a timestamp and the body; receivers reject old timestamps | Signature failures at the receiver | Week 5: `Signer` unit tests |
| L-F-19 | Reconciliation finds drift | The run ends `DRIFT_FOUND`, with one exception row per finding, and an alert | `ledger_reconciliation_drift_accounts` > 0 | Week 4: corrupt a balance by hand, run reconciliation, expect that exact account |
| L-F-20 | Blocked duplicates use up the connection pool | New requests wait at most 2 s for a connection, then fail fast | Hikari pending threads | Week 6: k6 duplicate storm |
| L-F-21 | Zero, negative, huge or malformed amount | `400 INVALID_AMOUNT` before any database work | Counter | `TransferRequestTest.anAmountThatIsNotAWholeNumberFromOneToTenToTheTwelfthIsInvalid`, `TransferApiTest.anAmountSentAsAStringIs400AndMovesNothing`. Backstop: `JournalConstraintsTest.zeroAmountEntryIsRefused` |
| L-F-22 | A request names another tenant's account | Treated exactly like a missing account: `404` | — | `TransferPostingTest.anotherTenantsAccountLooksExactlyLikeAMissingOne` (same code and same words as a missing id; the other tenant's data untouched). Over HTTP: `TransferApiTest.anotherTenantsAccountIs404`, `AccountApiTest.anotherTenantsAccountIsNotFoundExactlyLikeAMissingOne`. Week 5: with real API keys |
| L-F-23 | App and database clocks disagree | Deadlines use the database's `clock_timestamp()` | — | Week 4: hold expiry decided by the database clock |
| L-F-24 | An account is frozen while a request is in flight | PESSIMISTIC re-checks status after the lock; OPTIMISTIC's update requires `status = 'ACTIVE'`; SERIALIZABLE gets `40001` and the retry sees the new status. A freeze never bumps `version` | — | A frozen account at rest: `TransferPostingTest.refusesAFrozenAccount`. Week 2: freeze during a transfer, all three strategies (the test freezes with SQL; there's no freeze endpoint in v1) |
| L-F-25 | An account row stays locked longer than `lock_timeout` | `55P03` after the key claim: roll back (the claim with it), retry once within the 3 s budget, then `503 TRY_AGAIN`, nothing stored | `ledger_lock_timeout_total{stage="account"}` | `IdempotencyTest.anAccountLockedElsewhereIsRetriedThenTryAgainAndTheKeyStaysFree` (about 4 s: two 2 s waits). `RetryPolicyTest.startsNoNewAttemptOnceThreeSecondsHavePassed` |
