# STATUS  (updated at every step)

Project: LedgerCore   Step: W5.5 (crash test); week 5 done   Last updated: 2026-12-08

## Checkpoint gates

- [x] Design doc: schema, invariants, failure list (`docs/design.md`)
- [x] Schema and constraint tests green on CI
- [x] Core path implemented (code written with Claude; reviewed and committed by me)
- [x] Invariant suite green on CI (runs #14 to #17, W3.1 to W3.4)
- [x] Mutation checks: 5 of 5 mutants killed by the suite, each for the predicted reason (`MutantSuiteTest`, green on CI run #16)
- [x] Crash test (`kill -9`) green (build sandbox, 8 Dec; nightly from now on; my laptop run is due at v1.0)
- [ ] Benchmark table filled with my own laptop runs (date, config)
- [ ] README + diagram + failure table + DECISIONS.md + SCALING.md
- [ ] 60-second demo clip
- [ ] I can answer every question in the interview kit without notes

## Steps (plan section 2.17)

| Step | Commit message | State |
|---|---|---|
| P1 | `docs: add LedgerCore design doc (schema, invariants, failure list)` | done |
| P2 | `chore: scaffold Spring Boot 4 project with Flyway, Testcontainers and CI` | done |
| P3 | `feat(db): add core tables with balance, currency and overdraft constraints` | done |
| P4 | `feat(db): make journal append-only and enforce zero-sum transactions at commit` | done |
| P5 | `test(db): prove the schema rejects unbalanced, mutated and cross-currency entries` | done |
| P6 | `docs: add invariants and failure-mode tables` | done |
| W1.1 | `feat(posting): post balanced transfers with ordered row locks` | done |
| W1.2 | `feat(idempotency): claim key in-transaction and replay stored responses` | done |
| W1.3 | `feat(api): POST /v1/transfers with problem+json error mapping` | done |
| W1.4 | `test(posting): rejections are stored, transient errors are not` | done |
| W2.1 | `test(concurrency): simultaneous duplicates, ping-pong and single-account debit tests` | done |
| W2.2 | `test(mutants): add NaiveStrategy and show lost updates break reconciliation` | done |
| W2.3 | `feat(posting): add OPTIMISTIC strategy with version guard and jittered retry` | done |
| W2.4 | `feat(posting): add SERIALIZABLE strategy with 40001 retry` | done |
| W3.1 | `test(invariants): randomized concurrent suite with seed reporting and snapshot checker` | done |
| W3.2 | `test(invariants): scarce-funds profile and outcome assertions` | done |
| W3.3 | `test(mutants): no-lock, unordered-lock, no-idempotency and no-outbox mutants must fail the suite` | done |
| W3.4 | `docs: first DECISIONS entries and README skeleton`, then tag `v0.1-core` | done (the tag is mine to push) |
| W4.1 | `feat(holds): authorize and void with conditional status transitions` | done |
| W4.2 | `feat(holds): capture (full or partial) with account-first lock order` | done |
| W4.3 | `feat(holds): expiry sweeper and capture-void-expire race test` | done |
| W4.4 | `feat(reversal): compensating transactions, one per original` | done |
| W4.5 | `feat(reconcile): snapshot-isolated reconciliation job with exception records` | done |
| W5.1 | `feat(outbox): transactional outbox with single-publisher poller` | done |
| W5.2 | `feat(events): publish to Kafka with acks=all and idempotent producer` | done |
| W5.3 | `feat(webhooks): consumer dedupe, signed deliveries, backoff and DEAD state` | done |
| W5.4 | `feat(auth): API-key authentication with tenant scoping` | done |
| W5.5 | `test(chaos): kill -9 mid-run, retry unknown requests, assert invariants` | done |
| W6 | metrics and dashboard, k6, README and docs; tag `v1.0` | next |

## Checks run

| Date | Where | What | Result |
|---|---|---|---|
| 2026-11-30 | GitHub Actions | CI run #1 (P2 commit) | green |
| 2026-12-01 | My laptop (WSL2, Ubuntu 24.04, JDK 25.0.5.1, Docker 29.6.2) | `./mvnw verify` on P2 | 3 tests green |
| 2026-12-01 | My laptop | `docker compose up --build` on P2 | `/actuator/health` UP |
| 2026-12-01 | Build sandbox | P3: `./mvnw verify`, image build with the pinned Maven checksum, `docker compose up` | 5 tests green; V1 applied, 13 tables |
| 2026-12-01 | GitHub Actions | CI run #2 (P3 commit) | green |
| 2026-12-01 | Build sandbox | P4: `./mvnw verify`; `docker compose up`; manual checks of the triggers and the role | 7 tests green; app connects as `ledger_app`; journal refuses changes |
| 2026-12-03 | GitHub Actions | CI run #3 (P4 commit) | green |
| 2026-12-04 | Build sandbox | P5: `./mvnw verify` | 50 tests green, one PostgreSQL container |
| 2026-12-04 | Build sandbox | P5: 24 schema mutants (each rule removed, its test run) | 24 of 24 caught |
| 2026-12-04 | GitHub Actions | CI run #4 (P5 commit) | green |
| 2026-12-04 | GitHub Actions | CI run #5 (P6 commit) | green |
| 2026-12-06 | Build sandbox | W1.1: `./mvnw verify` | 72 tests green |
| 2026-12-06 | Build sandbox | W1.1: 10 code mutants (lock order, tenant condition in the lock query, each business rule, outbox, kind, signs) | 10 of 10 caught |
| 2026-12-06 | Build sandbox | W1.2: `./mvnw verify` | 99 tests green |
| 2026-12-06 | Build sandbox | W1.2: 13 code mutants (claim, hash check, claim timeout, stored answer, tenant in `read_key`, retry rules, budget, jitter, canonical JSON) | 13 of 13 caught, after one test was strengthened (jitter) |
| 2026-12-06 | Build sandbox | W1.3: `./mvnw verify` | 169 tests green |
| 2026-12-06 | Build sandbox | W1.3: 17 code mutants (tenant check, key checks, strict parsing, amount range, hash input, response headers and types, account endpoints) | 17 of 17 caught, after one test was fixed (duplicate key) |
| 2026-12-06 | Build sandbox | W1.3: image build, `docker compose up`, the README's "Try it" steps with curl | deposit, transfer, replay, reused key and insufficient funds as documented; app connected as `ledger_app` |
| 2026-12-06 | Build sandbox | W1.4: `./mvnw verify` | 181 tests green |
| 2026-12-06 | Build sandbox | W1.4: 7 new code mutants, and the 40 from W1.1 to W1.3 again on the final week-1 code | 47 of 47 caught |
| 2026-12-06 | GitHub | W1.2 to W1.4 pushed; `main` compared with the W1.4 snapshot | identical |
| 2026-12-07 | Build sandbox | W2.1: `ConcurrencyTest` 4 times in a row | green every time, 16–29 s |
| 2026-12-07 | Build sandbox | W2.1: 5 code mutants (lock in request order, no row lock, no key claim, no hash check, no funds check) | 5 of 5 caught |
| 2026-12-07 | Build sandbox | W2.2: `NaiveStrategyTest` 3 times | PESSIMISTIC consistent every time; NAIVE about 2,700 inconsistencies each time, customer total 400,572 / 399,823 / 398,584 instead of 400,000 |
| 2026-12-07 | Build sandbox | W2.3: `./mvnw verify` | 218 tests green |
| 2026-12-07 | Build sandbox | W2.3: `ConcurrencyTest` and `OptimisticStrategyTest` 5 more times | green every time. Ping-pong under OPTIMISTIC (sandbox, 2 vCPU): 2,333 to 2,338 of 2,400 posted, 1,412 to 1,666 conflicts; the rest gave up with `TryAgain` |
| 2026-12-07 | Build sandbox | W2.3: 7 code mutants (version guard, status guard, funds guard, conflict not retried, reads with locks, conflict ignored, strategy setting ignored) | 6 of 7 caught; the funds guard survives as expected, being a second guard behind the version check |
| 2026-12-07 | Build sandbox | W2.4: `./mvnw verify` | 247 tests green |
| 2026-12-07 | Build sandbox | W2.4: the concurrency, idempotency and strategy tests 5 more times | green every time. Ping-pong under SERIALIZABLE (sandbox, 2 vCPU): 2,307 to 2,331 of 2,400 posted, 1,375 to 1,849 serialization failures, no deadlock |
| 2026-12-07 | Build sandbox | W2.4: 5 code mutants (READ COMMITTED, 40001 not retried, wrong kind, REPEATABLE READ, no lock under the freeze test) | 4 of 5 caught; REPEATABLE READ survives, as predicted: for this transaction it behaves like SERIALIZABLE (design.md section 7) |
| 2026-12-07 | Build sandbox | W2.4: image build, then `docker compose up` once with each `LEDGER_STRATEGY`; deposit, transfer and replay with curl | each run logged its strategy; 201, 201, then 201 with `Idempotent-Replay: true`; balance 700 each time |
| 2026-12-07 | Build sandbox | Weeks 1 and 2: every code mutant again on the final W2.4 code (the 64 from W1.1 to W2.4, plus one for the new plain read's tenant condition) | 63 of 65 caught; the 2 survivors are the two predicted ones (OPTIMISTIC's funds guard, REPEATABLE READ) |
| 2026-12-07 | GitHub | W2.1 to W2.4 pushed; `main` compared with the W2.4 snapshot | identical |
| 2026-12-07 | Build sandbox | W3.1: `./mvnw verify` | 264 tests green |
| 2026-12-07 | Build sandbox | W3.1: `InvariantSuiteTest` 3 more times (6 runs each: 3 strategies × uniform and hot, 10,000 requests, a new seed each run) | green every time: 18 runs, no problems. Sandbox, not a benchmark: PESSIMISTIC never retried; under hot traffic about 900 to 1,000 of 10,000 requests gave up with `TRY_AGAIN` under OPTIMISTIC and about 1,900 under SERIALIZABLE; SERIALIZABLE on uniform traffic, 39 to 565 (design.md, section 7) |
| 2026-12-07 | Build sandbox | W3.1: `InvariantSuiteTest` with `-Dinvariant.operations=500 -Dinvariant.seed=42 -Dinvariant.threads=32` | the settings reach the tests (each run printed seed 42, 500 requests, 32 threads); green |
| 2026-12-07 | Build sandbox | W3.2: `./mvnw verify` | 267 tests green |
| 2026-12-07 | Build sandbox | W3.2: `InvariantSuiteTest` on its own as well (9 runs: 3 strategies × uniform, hot and scarce) | clean. Sandbox, not a benchmark: under scarce funds 1,358 to 1,958 of 10,000 requests were refused `INSUFFICIENT_FUNDS`; no `REQUEST_IN_PROGRESS` and no deadlock in any run |
| 2026-12-07 | Build sandbox | W3.2: 15 code mutants from weeks 1 and 2 against `InvariantSuiteTest` alone (3,000 requests per run), to see what the suite catches by itself | 12 of 15 caught. The 3 survivors are the 3 predicted: OPTIMISTIC without its version guard (the money doesn't depend on it), without its funds guard (until holds exist), and REPEATABLE READ for SERIALIZABLE |
| 2026-12-07 | Build sandbox | W3.3: `./mvnw verify` | 272 tests green |
| 2026-12-07 | Build sandbox | W3.3: `MutantSuiteTest` (the five mutants through the suite, 10,000 requests per run) | 5 of 5 fail the suite, each for the predicted reason. Sandbox, one run each: NAIVE 1,804 problems, balances against the journal and `balance_after` chains among them; NoLock 488 of 10,000 requests ended in `CHECK_VIOLATION` under scarce funds and nothing else was wrong, and with plenty of money 0 problems; UnorderedLock 211 deadlocks under hot traffic and nothing else; NoIdempotency 4,794 problems, none about the money; NoOutbox 8,095 missing events, one per posting |
| 2026-12-07 | Build sandbox | W3.4: `./mvnw verify`; every relative link in the README, DECISIONS.md and docs, and every `Test.method` they name, checked against the repo | 272 tests green; no broken link or missing test |
| 2026-12-07 | GitHub Actions | CI runs #12 to #17 (W2.3 to W3.4), read from the Actions page | green |
| 2026-12-07 | GitHub | W3.1 to W3.4 pushed; `main` compared with the W3.4 snapshot | identical |
| 2026-12-07 | Build sandbox | W3.4 again in a new sandbox, before week 4: `./mvnw verify` | 272 tests green |
| 2026-12-07 | Build sandbox | W4.1: `./mvnw verify` in a clean folder with an empty Maven cache | 313 tests green |
| 2026-12-07 | Build sandbox | W4.1: 16 code mutants (OPTIMISTIC's funds guard; authorize: no funds check, balance instead of available, `held_minor` not raised, `version` bumped, inactive account allowed, no event; void: flip without `status = 'ACTIVE'`, hold read without the tenant, no release; void with a body, expiry range, void hash without the hold id; key steps: claim timeout not converted, refusal not stored, success not stored) | 16 of 16 caught. OPTIMISTIC's funds guard, which survived every run in weeks 2 and 3, now fails `OptimisticStrategyTest.aHoldAuthorizedBetweenTheReadAndTheWriteIsCaughtByTheFundsGuard`, and only that test, with the predicted `accounts_no_overdraft` CHECK violation |
| 2026-12-07 | Build sandbox | W4.2: `./mvnw verify` in a clean folder with an empty Maven cache | 337 tests green |
| 2026-12-07 | Build sandbox | W4.2: 18 code mutants (release and debit as two statements, debit first; capture flip without its deadline, without `status = 'ACTIVE'`; requested amount ignored; partial capture releasing only what it charged; each capture rule removed: amount, same account, ACTIVE, currency; accounts locked in request order; `hold_read` locking the hold; void not locking the account first; capture not linked to its hold; no event; an expired hold answered `HOLD_NOT_ACTIVE`; the API dropping the amount; the hash ignoring it; the L-INV-10 query's amount half removed) | 18 of 18 caught. Debit-then-release failed four capture tests, not only the one written for it: any capture larger than what was available outside the hold breaks the CHECK |
| 2026-12-07 | Build sandbox | W4.3: `HoldRaceTest` 5 times (150 rounds each, a new seed each run) | the race had exactly one winner every round in all 5. The first run was red anyway: its setup funded Alice with a fixture posting, which writes no outbox event, and the invariant check reported it (L-INV-11). With the setup funding through the service, green 4 times out of 4. Sandbox, not a benchmark: of 150 rounds, capture won 21 to 29, expiry 34 to 51, void 73 to 91 |
| 2026-12-07 | Build sandbox | W4.3: `./mvnw verify` in a clean folder with an empty Maven cache | 347 tests green |
| 2026-12-07 | Build sandbox | W4.3: 12 code mutants (expiry flip and capture flip judging the deadline with `now()`; expiry flip without its deadline, without `status = 'ACTIVE'`; no release; account not locked first; one failure ending the pass; no `hold.expired` event; candidates without the deadline; the schedule off unless asked; the void flip and the capture flip without `status = 'ACTIVE'`, against `HoldRaceTest` alone) | 11 of 12 caught. Both `now()` mutants failed exactly the two tests written for them, and `HoldRaceTest` alone caught both race mutants: the second flip went through, its release took `held_minor` below zero, and the `held_minor >= 0` CHECK refused it (a backstop that works here because each round has one active hold). The survivor was expected: without the deadline the candidate query returns every ACTIVE hold, the flip still refuses those not due, so only the work per pass changes |
| 2026-12-07 | Build sandbox | W4.4: `./mvnw verify` in a clean folder with an empty Maven cache | 367 tests green |
| 2026-12-07 | Build sandbox | W4.4: 14 code mutants (no look-up for an earlier reversal; no `ON CONFLICT`; a reversal reversible; no funds rule; the funds rule on the wrong side; no ACTIVE rule; the original found without the tenant; lines not negated; no event; the answer's amount; `GET` never showing `reversed`; any body field allowed; the hash ignoring the description; the L-INV-13 query never firing) | 14 of 14 caught. Without the look-up, a second reversal is told `INSUFFICIENT_FUNDS`, because the first one took the money back. Reading that list showed one of my tests didn't test what its name said (its setup gave the receiver money again); it was renamed to what it checks, `aSecondReversalIsRefusedEvenWhenTheReceiverCouldPayAgain`, and passes. `ON CONFLICT` can't be reached through the service (the look-up always comes first), so it has a direct test, which is the one that caught its removal |
| 2026-12-07 | Build sandbox | W4.5: `./mvnw verify` in a clean folder with an empty Maven cache | 384 tests green (`ReconciliationJobTest` on a second PostgreSQL container of its own) |
| 2026-12-07 | Build sandbox | W4.5: 17 code mutants (each of the seven checks left out; status always CLEAN; a failed run left RUNNING; accounts not counted; the balance check against available; admin token not checked; an empty token let in with none configured; admin endpoints unguarded; the `account_id` filter ignored; the checks at READ COMMITTED; without READ ONLY) | 15 of 17 caught. The two survivors were predicted: each check is one statement, consistent on its own, so dropping the snapshot or READ ONLY changes nothing a test can see (DECISIONS L-D-11). The `account_id` filter survived at first: run alone, `AdminApiTest`'s database held only one damaged account. The test now damages two and the mutant fails it |
| 2026-12-07 | Build sandbox | W4.5: image build, `docker compose up`, then by hand with curl: deposit, a hold, a partial capture, a reversal and a second one, a 60 s hold left to expire, reconciliation with and without the admin token | as documented: 201, 201, 201 (balance 800 of 1,000, nothing held), 201 then `409 ALREADY_REVERSED`, the hold `EXPIRED` and `held_minor` back to 0 within 70 s, `401` without the token, `202` then `CLEAN` over 3 accounts; no error in the app log |
| 2026-12-07 | Build sandbox | W4.5: every relative link in the README, DECISIONS.md and docs, and every `Test.method` they name, checked against the repo | no broken link or missing test |
| 2026-12-07 | Build sandbox | Week 4: all 77 week-4 code mutants again on the final W4.5 code | 74 of 77 caught; the 3 survivors are the 3 explained at their steps (the sweeper's candidate query without its deadline; reconciliation without its snapshot, and without READ ONLY). Not re-run: the week-1 to week-3 mutants, whose definitions lived in earlier sandboxes; their targets are covered by the same tests, which all pass |
| 2026-12-08 | GitHub Actions | CI runs #18 to #22 (W4.1 to W4.5), read from the Actions page | green, 5 to 7 minutes each |
| 2026-12-08 | GitHub Actions | nightly-invariants #1, the first nightly run: started by its schedule about ten hours after its 02:00 IST slot (GitHub delays scheduled runs under load), on `main` after the W4.5 push | green in 33 min 16 s. Its timeout goes from 180 to 60 minutes |
| 2026-12-08 | GitHub | W4.1 to W4.5 pushed; `main` compared with the W4.5 snapshot | identical |
| 2026-12-08 | Build sandbox | W4.5 again in a new sandbox, before week 5: `./mvnw verify` | 384 tests green |
| 2026-12-08 | Build sandbox | W5.1: `./mvnw verify` in a clean folder with an empty Maven cache | 396 tests green |
| 2026-12-08 | Build sandbox | W5.1: 14 code mutants (claim without `FOR UPDATE SKIP LOCKED`, with `FOR UPDATE` but no `SKIP LOCKED`, without `ORDER BY id`; events never marked; marked before the sink has them; no election; a transaction-level lock; one batch per round; no wait after a failure; a wait that doesn't grow; a database failure keeping the old connection; the message without its payload; no `idle_session_timeout`; the schedule off unless asked) | 12 of 14 caught. The 2 survivors were predicted. Without `ORDER BY id` the plan (a bitmap scan of the partial index `outbox_unpublished_idx`) still returns rows in id order, so the order holds today by luck of the plan; `ORDER BY` makes it a guarantee. `idle_session_timeout` only matters when the network cuts a leader off, which no test here produces |
| 2026-12-08 | Build sandbox | W5.1: image build, `docker compose up`, a tenant from `ops/dev-tenant.sql`, three transfers with curl | 201 three times; the app log shows "this instance is now the outbox publisher", then one line per event from `LogEventSink`, on a `scheduling-` thread; 0 of 3 outbox rows unpublished; 17 `ledger_app` connections (the pool's 16 and the publisher's own) |
| 2026-12-08 | Build sandbox | W5.2: `./mvnw verify` in a clean folder with an empty Maven cache, first try | 401 of 402 green. `KafkaEventSinkTest`'s paused-broker test read "any two records" and expected `before` and `after` among them, but the paused broker had also written the 50 records of the batch it took in before the pause ended, so 20 records came back without `before`. The test's reading was wrong, not the sink: it now reads until both records are there (`Kafka.readUntil`). `KafkaOutageTest` had the same weakness (reading until 1,001 records, which copies could reach before every event was read) and now reads until every stored event has been seen. Both green 3 times in a row afterwards |
| 2026-12-08 | Build sandbox | W5.2: `./mvnw verify` in a clean folder with an empty Maven cache, after that fix | 402 tests green |
| 2026-12-08 | Build sandbox | W5.2: `KafkaOutageTest` (broker paused, 1,000 transfers, broker back) | every transfer posted; the failed round marked nothing; the outbox drained; all 1,001 events on the topic. Sandbox, not a benchmark: 1,101 records, so 100 copies, exactly the one batch the broker took in while paused (its socket still accepted the bytes) and that the next round sent again |
| 2026-12-08 | Build sandbox | W5.2: 9 code mutants (`acks=1`; not idempotent; acknowledgements not awaited; key = event id; producer kept after a failure; topic not created by the sink; a failed acknowledgement ignored; delivery timeout left at Kafka's 2 minutes; sending on after a send that failed at once) | 8 of 9 caught. The survivor was predicted: a producer kept after a failure recovers by itself once the broker answers; throwing it away is about a clean start and fewer warnings, not about correctness. One mutant run hung (acknowledgements not awaited): its thread dump showed every `send` waiting 5 s for partition information, which a new producer during an outage would do in the real code too, 100 times per batch. Fixed before this snapshot (a send that fails at once ends the batch), and `KafkaEventSinkTest` now sends a second batch through a new producer while the broker is paused; the last mutant above is that fix removed |
| 2026-12-08 | Build sandbox | W5.2: image build, `docker compose up` without Kafka, three transfers, then `docker compose --profile events up -d kafka` | without Kafka: 201 three times, 3 of 3 events unpublished, one warning per round (the name `kafka` doesn't resolve), the wait growing to 16 s. With Kafka: the outbox empty within 8 s, "sending again, after 6 failed round(s)"; the topic created with 3 partitions; the console consumer showed the three events keyed by transaction id. Memory: Kafka about 350 MB, the app about 190 MB |
| 2026-12-08 | Build sandbox | W5.3: `./mvnw verify` in a clean folder with an empty Maven cache | 460 tests green |
| 2026-12-08 | Build sandbox | W5.3: `KafkaOutageTest`, now through the webhook consumer | 1,001 events, 1,101 records on the topic (100 copies, as in W5.2); `processed_events` holds exactly the 1,001 event ids and the tenant's endpoint has exactly one delivery per event: every event handled exactly once at the consumer, the plan's week-5 acceptance |
| 2026-12-08 | Build sandbox | W5.3: `DeliveryDispatcherTest`'s lease test failing every time | not the dispatcher: the test started the slow dispatcher with `CompletableFuture.supplyAsync`, whose common pool has one worker on 2 CPUs; with that worker blocked, the HTTP client's answer never completed. Reproduced outside JUnit, and gone with the pool at 4 workers or with the dispatcher on a thread of its own, which is what the test now does. The app runs the dispatcher on a scheduler thread and never blocks the common pool |
| 2026-12-08 | Build sandbox | W5.3: 26 code mutants (intake: no `processed_events` check, deliveries without `ON CONFLICT`, every tenant's endpoints, inactive endpoints too, no batch transaction; consumer: offsets before the database, auto-commit on, offsets never committed, the consumer kept after a failure; dispatcher: no lease, the result not fenced by `attempts`, redirects followed, the URL not checked before an attempt, never `DEAD`, no signature; signer: timestamp not signed, no age check, an ordinary string comparison; URLs: private ranges, link-local, IPv4 inside IPv6, NAT64; the API not checking the URL; no V4 constraint; schedules: a failed dispatch not caught, the consumer off unless asked) | 23 of 26 caught. The 3 survivors were predicted: deliveries without `ON CONFLICT` (the `processed_events` check comes first, so it's a second guard); an ordinary string comparison in `Signer.verify` (same answers, only the timing differs); the schedule's catch (Spring keeps a repeating schedule going after an exception anyway; the catch makes the log one line). A fourth survived in the first run: Java already turns `::ffff:a.b.c.d` into IPv4, so the unwrapping never ran. The check now also covers what Java doesn't turn (`::a.b.c.d`, NAT64 `64:ff9b::/96`), and its mutants fail. One mutant didn't compile at first and was rewritten |
| 2026-12-08 | Build sandbox | W5.3: image build, `docker compose --profile events up`, a tenant, webhook endpoints, two transfers | `http://127.0.0.1:8080/admin/reconcile` refused with `400` ("resolves to 127.0.0.1, which is not a public address"); a public address registered (`201` with a `whsec_` secret), the same URL again `409 WEBHOOK_URL_TAKEN` naming it. Two transfers: both events consumed (`processed_events` 2), two deliveries, each attempted twice within 25 s (the sandbox can't reach the internet, so both timed out at 10 s) and waiting for the third try 5 s after the second, as scheduled |
| 2026-12-08 | Build sandbox | W5.4: `./mvnw verify` in a clean folder with an empty Maven cache | 465 tests green |
| 2026-12-08 | Build sandbox | W5.4: 9 mutants (revoked keys still working; the interceptor not registered; any scheme accepted; a different hash; `new-tenant.sql` storing a different key than it prints, or a funding account that can't go negative; `revoke-api-key.sql` ignoring the tenant; `new-api-key.sql` keying the wrong tenant; no length cap) | 8 of 9 caught. The survivor was predicted: an over-long key isn't in the table either, so it gets the same 401; the cap only saves a lookup. The scripts' mutants were caught because the tests run the scripts as written (`OpsScripts`) |
| 2026-12-08 | Build sandbox | W5.4: image build, `docker compose up`, then the README's steps as written: `ops/new-tenant.sql` through `psql -v`, an account, the same deposit twice, a second key, the first one revoked | the script printed a tenant, its funding account and a 67-character key; 201, then 201 with `Idempotent-Replay: true`; balance 100,000. No key and the old `X-Tenant-Id` header: 401. After the revoke: the old key 401, the new one 200. The key never appeared in the app's log |
| 2026-12-08 | Build sandbox | Week 5: all 58 week-5 code mutants again on the final W5.5 code | 51 of 58 caught; the 7 survivors are the 7 explained at their steps (claim without `ORDER BY id`; no `idle_session_timeout`; the Kafka producer kept after a failure; deliveries without `ON CONFLICT`; an ordinary string comparison in `Signer.verify`; the dispatch schedule's catch; no API-key length cap). Two Kafka mutants no longer compiled after W5.3 moved topic creation into `KafkaTopic` and were rewritten. One of them, a refused record's acknowledgement ignored, then survived: the only failing acknowledgements the tests produced were timeouts, and the sink's own 10 s deadline fired first. A record Kafka refuses (a broker error, not a timeout) would have been ignored and its event marked published. `KafkaEventSinkTest.aRecordKafkaRefusesFailsTheWholeBatch` now sends a record bigger than the topic allows; the batch fails, and the mutant fails it |
| 2026-12-08 | Build sandbox | W5.5: `./mvnw verify` in a clean folder with an empty Maven cache, with that test | 466 tests green, 1 skipped (`CrashTest`, which needs the Compose stack and `-Dchaos=true`) |
| 2026-12-08 | Build sandbox | W5.5: `CrashTest` against `docker compose --profile events` (the W5.4 image), 4 kills | green in 103 s. Sandbox, not a benchmark: 4,879 transfer requests from 16 clients; 2,128 got no answer the first time (cut off, or sent while the app was down); sent again with their keys, 5 came back as replays (they had committed before the kill) and 2,123 ran fresh. Every 201 is exactly one transaction, no key has two, the customer total is unchanged, reconciliation `CLEAN`, all 4,899 events published and recorded by the consumer once |
| 2026-12-08 | Build sandbox | W5.5: the crash test seen failing: the app rebuilt with its key check broken (every request treated as a new key), then the same test | red, as it should be: "a 201 is exactly the one transaction it names" failed for a key with two transactions, a transfer that had committed before a kill and was posted again on the retry |
| 2026-12-08 | Build sandbox | W5.5: the harness's first version | green, but its numbers were wrong to quote: clients that got no answer retried at once, and with the app down 144,449 requests piled up, nearly all of which never reached it. Behind Compose a stopped app's port stays open (Docker's proxy holds it), so "refused" and "cut off" look the same to the client. Clients now pause 200 ms after any missing answer, and the report says "no answer" for both; only a replay proves a request had committed |

## This step

Done:      The crash test (`chaos/CrashTest`): against the Compose stack with Kafka, 16 clients send transfers while
           the app's container is killed with `SIGKILL` 4 times; every request whose answer was lost is sent again
           with its key; then the ledger is checked (every 201 exactly one transaction, no key twice, totals
           unchanged, nobody below zero, reconciliation CLEAN, every event published and consumed once). Skipped in a
           normal build (`-Dchaos=true` runs it); the nightly workflow starts the stack and runs it. Week 5 is done:
           outbox publisher, Kafka, webhooks, API keys, crash test.
Next:      Week 6: metrics and a Grafana dashboard, the k6 benchmark, README and SCALING.md, the demo clip; tag v1.0.
           Decide the SERIALIZABLE sequential-scan question (design.md section 7) before benchmarking.
Blocked:   Nothing.
Not run yet: CI for this commit, and the nightly crash-test job (its first run comes with the next nightly).
Cut/deferred (and why): The Stretch tier is out of scope for v1.0 (hybrid strategy, statement endpoint, PostgreSQL
           crash variant, webhooks on TaskRelay). The k6 scripts stay, because the benchmark table needs them.
           Webhook endpoints can't be listed, changed or rotated through the API (design.md section 6). API keys
           have no expiry or scopes.
