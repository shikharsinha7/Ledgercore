# STATUS  (updated at every step)

Project: LedgerCore   Step: W2.2 (the naive mutant)   Last updated: 2026-12-07

## Checkpoint gates

- [x] Design doc: schema, invariants, failure list (`docs/design.md`)
- [x] Schema and constraint tests green on CI
- [ ] Core path implemented (code written with Claude; reviewed and committed by me)
- [ ] Invariant suite green on CI
- [ ] Mutation checks: 0 of 5 mutants killed
- [ ] Crash test (`kill -9`) green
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
| W2.3 | `feat(posting): add OPTIMISTIC strategy with version guard and jittered retry` | next |
| W2.4 | `feat(posting): add SERIALIZABLE strategy with 40001 retry` | |
| W3 | invariant suite, scarce funds, mutants, first DECISIONS; tag `v0.1-core` | |
| W4 | holds, expiry sweeper, reversals, reconciliation | |
| W5 | outbox, Kafka, webhooks, API-key auth, crash test | |
| W6 | metrics and dashboard, k6, README and docs; tag `v1.0` | |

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

## This step

Done:      `mutants/NaiveStrategy`, the classic wallet bug kept as a control: it reads balances without locking them
           and writes back an absolute balance computed in Java. `NaiveStrategyTest` runs the same load (8 threads,
           1,600 transfers among 4 accounts) through PESSIMISTIC and through the naive one: PESSIMISTIC stays
           consistent; the naive one loses updates, and reconciliation reports balances that differ from their
           journal and broken `balance_after` chains, though every request was answered 201. To make the mutant
           possible, `PessimisticStrategy` exposes one more step, `applyLine`, as a protected method.
Next:      W2.3: the OPTIMISTIC strategy (version-guarded update, retried on conflict) and the posting tests run for
           both strategies.
Blocked:   Nothing.
Not run yet: CI for this commit.
Cut/deferred (and why): The Stretch tier is out of scope for v1.0 (hybrid strategy, statement endpoint, PostgreSQL
           crash variant, webhooks on TaskRelay). The k6 scripts stay, because the benchmark table needs them.
