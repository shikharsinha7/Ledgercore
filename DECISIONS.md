# Decisions

The trade-offs behind LedgerCore, each with the evidence for it, or a note that the evidence is still to collect.
IDs follow the plan (L-D-1 to L-D-15); L-D-16 onwards came up while building. Numbers marked "sandbox" come from the
build sandbox (2 vCPUs, not a benchmark machine) and only show direction. Real measurements go in the README's
benchmark table, once they are run on a laptop.

## L-D-1  Data access: plain JDBC, not JPA                               (recorded 2026-12-07)

Question: how does the code talk to PostgreSQL?
Options: A. JPA/Hibernate entities. B. Plain SQL through Spring's `JdbcClient`.
Chosen: B.
Why: every statement that matters for correctness has to be exactly the one written, in the order written. The
transfer locks two rows in id order, changes balances relative to themselves (`balance_minor = balance_minor + :delta`),
and claims the idempotency key as its first statement. JPA decides when to flush and in what order, and its natural
update is "set the balance to the value I computed", which is the lost update `NaiveStrategy` demonstrates
(`NaiveStrategyTest`). With `JdbcClient` the SQL in the code is the SQL that runs.
Evidence (W6.3): one transfer written the way JPA invites (find both accounts, change the fields, persist two
entries, commit), with Hibernate 7.1 on PostgreSQL 16, outside this repo. The SQL it ran, in order:

    select ... from accounts where id=?                      -- no lock
    select ... from accounts where id=?
    insert into entries (account_id,amount_minor,balance_after_minor) values (?,?,?)
    insert into entries (...) values (?,?,?)
    update accounts set balance_minor=?,version=? where id=?  -- at commit, after the entries: absolute values
    update accounts set balance_minor=?,version=? where id=?

Then two debits of 60 at the same moment against a balance of 70: both committed. The account ended at 10 while its
journal says -50, exactly `NaiveStrategy`'s lost update, and the funds check passed twice on a stale read. JPA can be
made safe (`@Version` turns the second commit into an `OptimisticLockException`; a `PESSIMISTIC_WRITE` lock makes the
reads `FOR UPDATE`), but each of those has to be known and remembered, and there is still no way to write
`balance = balance + :delta` through dirty checking, or to choose the order of the updates.
Revisit if: most of the code became CRUD with no concurrency rules, where JPA saves real work.

## L-D-2  The idempotency key lives in the same transaction as the money  (recorded 2026-12-07)

Question: where is the key recorded?
Options: A. Insert the key as the transaction's first statement, store the answer before commit. B. Commit an
`IN_PROGRESS` row first, do the work in a second transaction, then mark it done.
Chosen: A.
Why: one transaction means the key and the money commit together or not at all. There is no state where the key
says "in progress" forever because the process died between the two transactions, so no sweeper is needed. A
duplicate that arrives while the original runs waits on the key's primary key and then replays
(`IdempotencyTest.aDuplicateWaitsForTheOriginalToCommitThenReplaysIt`). The randomized suite sends 15% repeats under
load and checks every key's answers (`InvariantSuiteTest`).
B is needed when the work isn't inside this database, for example a call to an external payment network: then the
key must be committed before the call. LedgerCore has no such call.
The crash test is the evidence for "no state left behind" (`CrashTest`, run against the Compose stack): the app is
killed with `SIGKILL` four times while 16 clients send transfers, every request whose answer was lost is sent again
with its key, and every key ends with at most one transaction, the one its 201 names. Requests that had committed
before the kill came back as replays; the rest ran fresh.
In the sandbox run (not a benchmark): 4,879 requests, 2,128 without an answer the first time; sent again with their
keys, 5 were replays and 2,123 ran fresh; every check held. An app whose key check was broken on purpose (every
request a new key) failed the same test on its first doubled transfer.
Revisit if: a transfer ever has to call something outside PostgreSQL.

## L-D-3  An account's `version` doubles as its entry sequence           (recorded 2026-12-07)

Question: how are an account's entries numbered 1, 2, 3, ... with no gaps?
Options: A. `accounts.version`, bumped by every posting, becomes the entry's `account_seq`. B. A separate counter
table or sequence.
Chosen: A.
Why: the balance update already locks the row and returns the new version, so the number costs nothing and can't
diverge from the balance. A PostgreSQL sequence can't do this job, because sequences skip numbers on rollback.
`UNIQUE (account_id, account_seq)` refuses a repeat, and after every randomized run the checker confirms the
sequence runs 1..n with `version = n` (`InvariantChecker.sequencesRunWithoutGaps`).
The cost: nothing else may bump `version`. A freeze changes `status` only; if it bumped `version`, the next posting
would leave a gap.
Revisit if: something other than a posting needs optimistic concurrency on accounts.

## L-D-4  Lock accounts in ascending id order                            (recorded 2026-12-07)

Question: how are transfers in opposite directions kept from deadlocking?
Options: A. Always lock the lower id first. B. Lock in request order and retry on deadlock.
Chosen: A.
Why: with a fixed order, a cycle of waits is impossible, so deadlocks can't happen at all, rather than happening and
being cleaned up. `ConcurrencyTest.transfersBothWaysBetweenTwoAccountsNeverDeadlock` (8 threads, 2,400 transfers
both ways) and every randomized run assert zero deadlocks. `UnorderedLockStrategy`, the same code locking in request
order, deadlocks under the hot-account profile (`MutantSuiteTest`). Its balances still come out right, because
PostgreSQL aborts a victim, which then retries: the bug shows up only as deadlocks and wasted retries.
Revisit if: a posting ever touches rows whose ids aren't known before it starts.

## L-D-5  Events go to Kafka, through the plain client                    (recorded 2026-12-08)

Question: where do the outbox's events go, and through what?
Options: A. Kafka. B. RabbitMQ. C. No broker: consumers read the outbox table themselves. And for Kafka: the plain
`kafka-clients` producer, or Spring for Apache Kafka.
Chosen: A, with the plain client.
Why: the outbox works with any broker, so this is about what consumers get. Kafka keeps records after they're read,
so a new consumer, or one that lost its state, can read the history again from an offset; RabbitMQ deletes a message
once it's acknowledged. Records with one key stay in order in one partition, which is the ordering promise the event
contract makes (L-D-10). Without a broker, every consumer would poll the ledger's own database. The plain client keeps
the two things that matter in sight in `KafkaEventSink`: the producer settings, and the wait for every acknowledgement
before the publisher marks anything. Spring's `KafkaTemplate` would do the same with more configuration in between.
`KafkaOutageTest.eventsPostedWhileKafkaIsDownReachTheTopicAndTheConsumerExactlyOnceOnceItIsBack` shows what the
outbox buys: 1,000 transfers posted while the broker didn't answer all succeeded, waited in the outbox, and every event
reached the topic once the broker was back.
Costs: memory. The broker is the heaviest thing in Compose (a 512 MB heap), so it runs only with `--profile events`,
and the app runs fine without it. With one broker, replication factor 1: losing the broker's disk would lose
published events (SCALING.md says what a real cluster uses).
Revisit if: consumers only ever needed a work queue (then RabbitMQ is simpler), or there were no consumers but our own.

## L-D-6  A replay returns the original status, not 200                 (recorded 2026-12-07)

Question: what does a retry of a request that already ran get back?
Options: A. Exactly the stored status and body, plus `Idempotent-Replay: true`. B. Always 200 with the stored body.
Chosen: A.
Why: a client that retries after a timeout should see the same answer it would have seen the first time, so its
code has one path, not two. A replayed refusal stays a refusal, with its status, even after the money has arrived
(`TransferApiTest.aStoredRejectionIsReplayedWithItsStatusEvenAfterTheMoneyArrives`). The header tells a replay apart
for anyone who cares.
Revisit if: clients turned out to need to tell "it ran now" from "it ran before" without reading a header.

## L-D-7  Business refusals are stored with the key, like successes     (recorded 2026-12-07)

Question: if a transfer is refused (insufficient funds, frozen account), does a retry with the same key try again?
Options: A. Store only successes; a retry re-runs. B. Store deterministic refusals too; a retry gets the same
refusal.
Chosen: B. Transient failures (lock timeout, serialization failure, no connection) are never stored.
Why: with A, the meaning of a key changes over time. A transfer refused for insufficient funds could succeed on a
retry an hour later, after money arrived, and the client that retried "the same request" has now moved money it
was told it couldn't. With B, a key has one answer forever, and a client that wants to try again uses a new key.
`StoredOutcomesTest` shows a refusal stored and a transient failure not stored.
Revisit if: product owners wanted automatic "retry until funds arrive", which belongs in a client, not in the key.

## L-D-8  Retry the whole transaction, outside it, with a cap            (recorded 2026-12-07)

Question: where do retries happen, and how many?
Options: A. Retry single statements inside the transaction. B. Roll back and run the whole attempt again in a new
transaction, from a loop outside it.
Chosen: B: at most 8 attempts within 3 s, full-jitter backoff (5 ms base, 200 ms cap). Only conflicts are retried
(`40001`, `40P01`, an account `55P03`, an optimistic conflict); a statement timeout or a lost connection answers `503`
at once, and anything else is a bug.
Why: after a serialization failure or deadlock, PostgreSQL has already rolled the transaction back; nothing inside it
can continue. The loop is plain code around a `TransactionTemplate`, so there is no `@Transactional`
self-invocation trap where a retry silently runs without a transaction. The cap turns a hot row into fast `503`s
instead of a pile-up. `RetryPolicyTest` covers the classification, the cap and the jitter.
Revisit if: the week-6 benchmark shows the cap giving up too early, or holding connections too long.

## L-D-9  One outbox publisher at a time, chosen by an advisory lock     (recorded 2026-12-08)

Question: every running app could publish the outbox. Should they all?
Options: A. Every instance publishes, splitting the rows with `FOR UPDATE SKIP LOCKED`. B. One instance at a time:
whoever holds a session-level advisory lock; the others keep trying.
Chosen: B, with `SKIP LOCKED` kept as a second guard.
Why: one sender hands events over in claim order, which for any one account is the order its postings committed
(its row lock is held from before the outbox insert until commit).
`OutboxPublisherTest.theEventsOfOneAccountAreSentInTheOrderItsPostingsCommitted` posts 200 transfers on one account
from 8 threads, and its 201 events go out in `account_seq` order. With A, two senders could interleave one account's
events within a partition. One sender is plenty at this volume. The lock needs no lease table or heartbeat: it lasts
exactly as long as the holder's database session, and
`OutboxPublisherTest.whenTheLeadersSessionDiesTheLockGoesWithItAndAnotherInstanceTakesOver` ends that session from
outside and watches the other instance take over on its next round. `SKIP LOCKED` covers the case B should rule out:
`OutboxPublisherTest.aSecondClaimSkipsTheRowsAnOpenClaimHolds`.
Costs: the lock belongs to one connection, so the publisher keeps a direct connection of its own: outside the pool,
and never behind PgBouncer in transaction pooling, which would hand each transaction a different server connection.
A leader the network cut off (not crashed) keeps its session until PostgreSQL notices; `idle_session_timeout = 60s`
on that session bounds the wait.
A leader that stops on purpose unlocks before it closes (added in W6.3). Closing a connection only asks PostgreSQL to
end the session, and the lock outlives the call by a moment: in the sandbox, a second session trying right after a
close found the lock still held in 85 of 2,000 tries, and 0 of 2,000 with the unlock first. One of those moments
failed a CI run (#30). `OutboxPublisherTest.closingGivesUpTheLockAtOnceEvenIfTheOldSessionLingers` keeps the old
session alive on purpose, so only the unlock can free the lock.
Revisit if: one sender couldn't keep up. Then split the work (several locks, each owning a share of the aggregates) or
read the write-ahead log instead (CDC, SCALING.md).

## L-D-10  The Kafka key is the aggregate's id                             (recorded 2026-12-08)

Question: what is each record's key? The key decides the partition, and Kafka keeps order only within a partition.
Options: A. The aggregate's id (the transaction, or the hold). B. The tenant id. C. The account id.
Chosen: A.
Why: it keeps every event about one transaction or one hold in order (a hold's `hold.authorized` before its
`hold.voided`), and spreads the load evenly over the partitions. B would order a whole tenant, but one busy tenant
would pile onto one partition. C has no single answer: a transfer touches two accounts, so it would need one event per
account leg, and consumers would have to stitch a transfer back together. So the contract is order per aggregate;
a consumer that needs an account's order has `account_seq` in every entry of the payload.
`KafkaEventSinkTest.everyEventLandsOnTheTopicKeyedByItsAggregateInTheOrderSent` checks the key and the per-key order.
Revisit if: a consumer needed strict per-account order from Kafka itself. Then emit one event per account leg, keyed
by account.

## L-D-11  Reconciliation reads one snapshot, `REPEATABLE READ READ ONLY`  (recorded 2026-12-07)

Question: the checks run one after another while postings keep committing. At what isolation?
Options: A. READ COMMITTED, each check its own statement. B. One `REPEATABLE READ READ ONLY` transaction for all of
them.
Chosen: B.
Why: `ReconciliationJobTest.twoReadsDisagreeAcrossACommitUnlessTheyShareASnapshot` shows it on PostgreSQL. Read
Alice's balance, let a transfer commit, then sum her entries: at READ COMMITTED the reads see two moments (800, then
750: drift that isn't there); in one snapshot they agree. Today each check is a single statement, consistent on its
own, so A would rarely report a false finding. But B makes the run describe one moment (its account count and its
findings agree), keeps any later check that reads in two steps (the incremental version in SCALING.md) honest, and
READ ONLY means the job can't write to the ledger by mistake.
Revisit if: a run got long enough that holding one snapshot became a cost (old row versions kept for it). Then
check incrementally, from per-account checkpoints.

## L-D-12  Money is a BIGINT of minor units, capped at 10^12             (recorded 2026-12-07)

Question: what type holds money?
Options: A. `BIGINT` minor units (paise, cents). B. `NUMERIC`. C. floating point.
Chosen: A, with request amounts limited to 1 to 10^12.
Why: integers are exact, fast, and the same in Java (`long`) and PostgreSQL. Floating point can't represent 0.10
exactly. The cap keeps every amount, and any sum a client is likely to do, below 2^53, the largest integer a
JavaScript `number` holds exactly, so a JSON client can't silently round a balance.
Revisit if: a currency needed more than two decimals of precision, or amounts above 10^12 minor units.

## L-D-13  Tests run on a real PostgreSQL 16 (Testcontainers), not H2    (recorded 2026-12-07)

Question: what database do the tests use?
Options: A. Testcontainers with the same PostgreSQL image as production. B. H2 in PostgreSQL mode.
Chosen: A.
Why: the behaviour the project is about doesn't exist in H2. Under SERIALIZABLE, a duplicate claim that overlaps the
original gets `40001` instead of 0 rows
(`SerializableStrategyTest.aDuplicateOverlappingTheOriginalGets40001AndReplaysOnTheRetry`).
The zero-sum rule is a deferred constraint trigger that fires at COMMIT. The app's role is refused `UPDATE` on the
journal by privileges (`LedgerAppRoleTest`). Lock timeouts, deadlock detection and SSI's predicate locks are all
PostgreSQL's own. A green test on H2 would prove nothing about any of them.
Revisit if: never, for this project. The price is Docker on every machine that runs the tests.

## L-D-14  Idempotency records are kept forever, for now  (recorded 2026-12-09)

Question: how long does an idempotency key keep its stored answer?
Options: A. Forever. B. A window (payment APIs commonly keep keys for a day to a few days), then delete. C. A window,
by dropping whole monthly partitions.
Chosen: A for v1.0, with C as the plan once it matters.
Why: a key that's forgotten too early turns a late retry into a second payment, and a ledger can't tell how late a
client's retry will be; so the window has to be long, and the cost of keeping keys has to be known. Measured in the
sandbox (after 40 s of load, `VACUUM ANALYZE`): about 770 bytes per key, indexes included, next to 1,360 for its outbox
event, 520 for its two entries and 160 for its transaction: about 2.8 KB per posting, so 2.8 GB per million postings.
Keys are about a quarter of that. At my laptop's pace that would be a lot, but nobody sustains a benchmark's peak.
When it matters: partition `idempotency_records` by month (the key's primary key then has to include the month, so a
lookup needs the date the client sent the request, or checks the current and previous partition), and drop
partitions older than the window. Deleting rows instead would leave the table bloated and need vacuuming.
Revisit if: the table's size, or the time to claim a key, starts to show in the dashboard; or a client needs a retry
window longer than the one chosen.

## L-D-15  No optimistic fallback to locks: row locks by default  (recorded 2026-12-09)

Question: under contention, should the OPTIMISTIC strategy fall back to row locks after a few conflicts?
Options: A. Pure strategies, one per deployment, PESSIMISTIC by default. B. A hybrid: OPTIMISTIC first, then lock the
rows after K conflicts on the same request.
Chosen: A for v1.0. The hybrid is the first thing I'd build next, and it stays in the Stretch tier.
Why, from my laptop's benchmark (9 Dec, `docs/benchmarks/2026-12-09_0850`): on uniform traffic OPTIMISTIC wasn't
ahead of PESSIMISTIC (728 against 813 postings a second), so its usual argument, "no locks, so faster when conflicts
are rare", didn't hold here. On a hot account it made about three failed attempts per posting and 18% of its requests
ended in `503`, while PESSIMISTIC answered every request at 393 a second. A hybrid would fix the `503`s, but on these
numbers it would mostly turn into PESSIMISTIC with extra steps: the default that wins both rows is simpler to defend.
Revisit if: a workload with far more reads than writes, or with transactions that hold their rows much longer, where
optimistic reads pay off; or a measured case where the locks themselves are the bottleneck.

## L-D-16  OPTIMISTIC keeps its version check, though money doesn't need it  (recorded 2026-12-07)

Question: the guarded update re-checks status and funds in SQL and changes the balance relative to itself. Is
`version = :expected` needed?
Options: A. Keep it. B. Drop it and save some conflicts.
Chosen: A.
Why: a mutant with the version check removed kept every balance right; only a test counting attempts noticed (W2.3).
So the version check isn't what protects the money. What it protects is every other decision the code made from the
row it read, including rules added later that the `UPDATE` doesn't repeat. Dropping it would make each new rule a
silent race.
Revisit if: a benchmark showed version conflicts dominating, with no rule depending on the read.

## L-D-17  The third strategy is SERIALIZABLE, though REPEATABLE READ passes every test  (recorded 2026-12-07)

Question: the SERIALIZABLE strategy run at REPEATABLE READ passed every test (W2.4). Why keep SERIALIZABLE?
Options: A. SERIALIZABLE. B. REPEATABLE READ.
Chosen: A.
Why: today every row a transfer decides on is also a row it writes, so first-updater-wins already catches every
conflict, and the two levels can't be told apart. A rule that reads rows it doesn't write, such as a daily limit
summed from today's entries, would allow write skew at REPEATABLE READ: two transfers each pass the limit and
together break it. SERIALIZABLE catches that. The strategy exists to show the database proving correctness, so it
should keep doing so when such a rule arrives.
The open part, settled in W6.2: under SERIALIZABLE, reading two accounts from a small table takes a predicate lock
on the whole table (a sequential scan; seen in `pg_locks`), which makes most concurrent transfers conflict
(design.md, section 7). Four sandbox probes (not a benchmark: 30 s, 32 clients, uniform traffic, fresh database):
200 accounts, 68 posted/s and 1,368 `503`s; 200 accounts with `enable_seqscan = off`, 255/s and 126; 1,000 accounts,
341/s and 22, with only page and row locks; 1,000 accounts with sequential scans off, 383/s and none. So the
benchmark uses 1,000 accounts per run, and nothing in the code steers the planner: that would tune the test table,
not the system. The randomized suite keeps its 200 accounts, so it still runs SERIALIZABLE at its worst.
Revisit if: write skew were ruled out by design, or the benchmark made SERIALIZABLE's retry rate unacceptable.

## L-D-18  Holds and reversals always lock their rows, whatever `ledger.strategy` says  (recorded 2026-12-07)

Question: should holds and reversals come in three strategies, like transfers?
Options: A. One way: row locks, in the same lock order as everything else. B. PESSIMISTIC, OPTIMISTIC and SERIALIZABLE
versions of each.
Chosen: A.
Why: the strategies exist to compare concurrency control on the hottest path, the transfer, and that comparison is
the benchmark. Holds and reversals are rarer; one simple, well-tested way each is worth more than three. They stay
safe next to any transfer strategy: a capture or reversal bumps `version` like any posting, so OPTIMISTIC sees it;
SERIALIZABLE gets `40001` from the changed row; PESSIMISTIC waits. Authorizing a hold changes `held_minor` and not
`version`, and there OPTIMISTIC's funds guard is what refuses an update the hold made unaffordable:
`OptimisticStrategyTest.aHoldAuthorizedBetweenTheReadAndTheWriteIsCaughtByTheFundsGuard`, and the mutant that removes
the guard fails it with the no-overdraft CHECK (the guard had survived every mutant run until holds existed).
Revisit if: holds became as hot as transfers, and their locks showed up in the benchmark.

## L-D-19  A reversal asks "already reversed?" before its rules, and keeps `ON CONFLICT` as the last word  (recorded 2026-12-07)

Question: a second reversal of one transaction, whose receiver has no money left. Which answer, and what decides?
Options: A. Rules first, then the insert with `ON CONFLICT`: the answer is `INSUFFICIENT_FUNDS`. B. Under the account
locks, look for an earlier reversal first (`409 ALREADY_REVERSED`), then the rules, then the insert with
`ON CONFLICT`.
Chosen: B.
Why: the honest answer to a second reversal is that it's a second reversal. With A, it's usually `INSUFFICIENT_FUNDS`:
the first reversal took the money back, so the receiver rarely has it twice. The mutant that removed the look-up
showed exactly that: two tests got `INSUFFICIENT_FUNDS` instead of `ALREADY_REVERSED`. The look-up is reliable
because every reversal of one transaction locks the same accounts, so none can be running while this one holds them.
`UNIQUE (reverses_transaction_id)`, reached with `ON CONFLICT DO NOTHING` so the refusal can still be stored, stays as
the database's guarantee if some later path skipped the locks. Today no test through the service can reach it;
`ReversalServiceTest.theUniqueConstraintHasTheLastWordWithoutAnError` tests it directly.
Revisit if: reversals ever ran without locking the original's accounts.

## L-D-20  Reconciliation's tests get a database of their own  (recorded 2026-12-07)

Question: every other integration test shares one PostgreSQL container. Reconciliation checks the whole ledger, and
that database holds other tests' deliberate damage (the naive strategy's drift, the mutants' missing events). How do
we test that a consistent ledger is CLEAN?
Options: A. Share it, and assert only about the test's own accounts. B. A second container for `ReconciliationJobTest`
alone, emptied before each test.
Chosen: B for the job, A for the admin API (`AdminApiTest` checks the endpoints and one account's findings).
Why: "CLEAN" and "exactly these findings" are global statements; they can only be asserted where nothing else writes.
The cost is one more container start in CI, a few seconds. In that database the test can also turn the journal's
triggers off to damage it in ways the app never could (a gap in a sequence, an unbalanced journal), which the shared
database must never allow.
Since week 5 the outbox publisher's tests work the same way, through the same helper (`support/OwnDatabase`), for the
same reason: the publisher sends every tenant's events.
Revisit if: CI time became a problem; then a separate PostgreSQL database in the same container would do.

## L-D-21  A third migration, for a finding V1 had no name for  (recorded 2026-12-07)

Question: the reference's first reconciliation check is that the journal sums to zero, but V1's
`reconciliation_exceptions.kind` CHECK lists no kind for it. Where does that finding go?
Options: A. Under an existing kind (it isn't any of them). B. Leave the check out of the job. C. `V3__journal_unbalanced_exception.sql`: widen the CHECK with `JOURNAL_UNBALANCED`.
Chosen: C.
Why: a migration is the normal way to change a schema that's already deployed, and this one only widens a CHECK, so
every row V1 allowed is still allowed. `ReconciliationJobTest.aJournalThatDoesNotSumToZeroIsReported` records one.
Revisit if: never, unless the kinds change again.

## L-D-22  Webhook registration takes no idempotency key; one endpoint per URL instead  (recorded 2026-12-08)

Question: a client retries `POST /v1/webhook-endpoints` after a timeout. How does it avoid a second endpoint, which
would get every event twice?
Options: A. An optional `Idempotency-Key`, through the same key steps as money requests. B. No key; one endpoint per
URL per tenant (a unique constraint, V4), so the retry gets `409 WEBHOOK_URL_TAKEN` naming the endpoint that exists.
Chosen: B.
Why: the answer to a registration holds the signing secret. A replay must return the stored answer, so A would keep
the secret in `idempotency_records` as well, and hand it out again to anyone who repeats the key; the secret should
appear once. B needs no stored answer, it's the same pattern as accounts' `external_ref` (409 naming what exists), and
the database decides even when two retries race: `INSERT ... ON CONFLICT (tenant_id, url) DO NOTHING RETURNING`, and
no row back means it exists, with no error to abort anything.
`WebhookApiTest.theSameUrlTwiceIsRefusedNamingTheEndpointThatExistsAndShowsNoSecret`.
Costs: a client that lost the secret can't get it back, and v1 has no way to rotate it or delete the endpoint; it
would register a different URL. Two endpoints for the same URL can't exist even if wanted (no use for that was found).
Revisit if: endpoints got an update or rotate call; then the secret would be shown at rotation, and the same rule holds.

## L-D-23  No database transaction during a webhook's HTTP call: a lease instead  (recorded 2026-12-08)

Question: the dispatcher must make sure two dispatchers don't send one delivery at the same time. Hold a row lock
while calling the endpoint?
Options: A. One transaction: `SELECT ... FOR UPDATE SKIP LOCKED`, the HTTP call, record the result, commit. B. A lease:
one short statement claims due rows and moves `next_attempt_at` 30 s ahead; the call runs outside any transaction;
another short statement records the result, only if `attempts` is still what the claim saw.
Chosen: B.
Why: with A, a slow endpoint holds a row lock, an open transaction and a pooled connection for the whole HTTP timeout,
and ten slow endpoints hold ten of the pool's 16 connections that transfers need. With B the database work is two
millisecond statements per delivery. `DeliveryDispatcherTest.aDeliveryBeingSentIsNotPickedUpByAnotherDispatcher`
holds the receiver for 1.5 s and a second dispatcher claims nothing meanwhile.
`DeliveryDispatcherTest.aLateResultForAnAttemptAlreadyCountedChangesNothing` shows the `attempts` check dropping a
result that arrives after someone else recorded an attempt.
Costs: if a dispatcher dies mid-call, the delivery waits out the lease (30 s) before it's tried again, and the endpoint
may get it twice; receivers dedupe by `X-Ledger-Event-Id`, as they must anyway. The lease has to outlast a batch: the
calls run in parallel, each bounded by 10 s, so a batch takes about 10 s at worst.
Revisit if: deliveries needed per-endpoint limits (one slow tenant's endpoint shouldn't take every slot); then claim
per endpoint, which is what a job queue like TaskRelay would do.

## L-D-24  API keys: random, stored as SHA-256, made by scripts as the owner  (recorded 2026-12-08)

Question: how does a request prove which tenant it's for, and where do keys come from?
Options for the hash: A. SHA-256 of the key. B. A slow password hash (bcrypt, Argon2). Options for making keys: C. An
admin API. D. SQL scripts run as the database owner.
Chosen: A and D.
Why: a key is 244 random bits (`lc_` and two `gen_random_uuid()`, which PostgreSQL draws from its cryptographically
strong generator), so guessing it is hopeless however fast the hash. Slow hashes exist for secrets people choose,
which can be guessed; for a random key they only add tens of milliseconds to every request, and they can't be looked
up by value (each needs its own salt), so every request would have to try every key. SHA-256 is one indexed lookup
(`key_hash` is unique). The database never holds the key: `ApiKeyTest.theNewTenantScriptMakesATenantItsFundingAccountAndAWorkingKey`
checks only the first 8 characters and the hash are stored. Scripts, because making a tenant also makes a system
account that may go negative, which the API deliberately can't do, and an admin API would need its own auth and
endpoints for little gain. The tests run the scripts as written (`OpsScripts`), so a broken script fails a test.
Costs: a leaked database dump lets nobody in (hashes only), but a leaked key works until revoked; there's no expiry.
Revisit if: keys needed scopes or expiry, or tenants needed to manage their own keys; then an admin API, with its
own audit trail.

## L-D-25  Metrics: counted where the outcome is known, alert counters born at 0, gauges read on scrape  (recorded 2026-12-09)

Question: where do the metrics get counted, and what do they look like to Prometheus?
Options for where: A. In each strategy and service, wherever a failure is caught. B. In `RetryLoop`, which every
transfer, hold and reversal request passes through, and which sees every failed attempt and every result. Options for
the outcome: C. A counter per answer (`ledger_idempotent_replays_total`, `ledger_idempotency_mismatch_total`, ...), as
the plan sketched. D. One counter, `ledger_requests_total{request, outcome}`, whose outcome is the API's code.
Chosen: B and D, with every name in one class, `config/LedgerMetrics`.
Why: B is one place to count, so a new strategy can't forget to; it already classifies each failure by SQLSTATE for the
retry decision. D gives each fact one series: a replay is `outcome="REPLAYED"`, a stored refusal is its code, and holds
and reversals use the same counter with a different `request`. Latency comes from Spring Boot's own
`http_server_requests_seconds`, with bucket edges from 5 ms to 5 s set in application.yml, instead of a second timer.
Two details matter for alerts. The counters that must stay 0 (deadlocks, CHECK violations, lock timeouts, dead webhook
attempts) are created at 0 when the app starts: Micrometer otherwise creates a counter at its first increment, and a
series whose first sample is already 1 shows no `increase()`, so the alert would miss the first deadlock.
`ops/prometheus/alerts.test.yml` shows both cases with promtool. And the outbox gauges query the database when
Prometheus scrapes (two indexed queries every 5 s) rather than from a timer, so they're never stale; a scrape that
can't reach the database shows no value instead of an old one.
Renamed from the plan: `ledger_optimistic_retries_total` is `ledger_optimistic_conflicts_total` (it counts conflicts,
some of which end in a 503, not retries), the webhook counter is `ledger_webhook_attempts_total{result}` (attempts,
not deliveries), and reconciliation reports `ledger_reconciliation_findings` next to the planned drift-accounts gauge,
because a missing event or an unbalanced journal names no account and the alert must still fire.
`MetricsTest.everyMetricTheDocsNameExists` checks every name docs/failure-modes.md and design.md use.
Costs: the sweeper and the webhook intake count after COMMIT, so a batch that rolls back isn't counted and is
counted when it comes again. The tests can't tell that apart from counting just before COMMIT, because none makes a
COMMIT itself fail there; the two mutants that move the count survive, as predicted (STATUS, W6.1).
Revisit if: several app instances ran, which needs no change (Prometheus sums them), or the outbox grew large enough
that counting it on every scrape showed up in the database's load.
