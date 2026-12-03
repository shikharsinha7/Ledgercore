# STATUS  (updated at every step)

Project: LedgerCore   Step: P4 (journal triggers and the ledger_app role)   Last updated: 2026-12-01

## Checkpoint gates

- [x] Design doc: schema, invariants, failure list (`docs/design.md`)
- [ ] Schema and constraint tests green on CI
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
| P5 | `test(db): prove the schema rejects unbalanced, mutated and cross-currency entries` | next |
| P6 | `docs: add invariants and failure-mode tables` | |
| W1 | transfers (PESSIMISTIC), idempotency, API, stored rejections | |
| W2 | concurrency tests, naive mutant, OPTIMISTIC, SERIALIZABLE | |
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

## This step

Done:      V1 now holds the whole verified schema file, byte for byte, including the journal triggers: append-only
           on `entries` and `transactions` (UPDATE, DELETE, TRUNCATE), zero-sum per currency at commit, and at least
           two entries per transaction at commit.
           `V2__roles.sql` creates `ledger_app`, the role the app connects as: it can read and insert the journal,
           never change it. Its password comes from a Flyway placeholder (`LEDGER_APP_PASSWORD`).
           Migrations run as `ledger_owner` on a separate connection, in Compose and in the tests alike. The tests no
           longer use `@ServiceConnection`, which would have handed the app the owner's login.
           `MigrationTest` now checks: V1 and V2 applied by `ledger_owner`, the app logged in as `ledger_app`, the six
           journal triggers installed and enabled. Each check was seen failing once (a trigger removed;
           `@ServiceConnection` put back).
Next:      P5: one test per constraint, trigger and privilege, each seen failing once.
Blocked:   Nothing.
Not run yet: CI for this commit.
Note:      V1 changed in this step, for the last time. If your local Compose database was created before P4, run
           `docker compose down -v` once. From now on, applied migrations are never edited.
Cut/deferred (and why): The Stretch tier is out of scope for v1.0 (hybrid strategy, statement endpoint, PostgreSQL
           crash variant, webhooks on TaskRelay). The k6 scripts stay, because the benchmark table needs them.
