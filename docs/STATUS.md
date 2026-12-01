# STATUS  (updated at every step)

Project: LedgerCore   Step: P3 (V1 migration: tables and constraints)   Last updated: 2026-12-01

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
| P4 | `feat(db): make journal append-only and enforce zero-sum transactions at commit` | next |
| P5 | `test(db): prove the schema rejects unbalanced, mutated and cross-currency entries` | |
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

## This step

Done:      `V1__core.sql` with the 13 tables, their constraints and indexes, copied unchanged from the verified schema
           file. The journal triggers are left for P4. `MigrationTest` checks that V1 is applied, all 13 tables
           exist, and every money column is BIGINT (that test was seen failing with one column changed to INTEGER).
           A shared `@LedgerIntegrationTest` annotation, so every integration test class reuses one Spring
           context and one PostgreSQL container.
           Maven wrapper checksum pinned again; the Docker build stage installs `unzip` so it downloads the same
           file as everywhere else.
Next:      P4: append-only and zero-sum triggers (added to V1) and the `ledger_app` role (V2).
Blocked:   Nothing.
Not run yet: CI for this commit.
Note:      If you run `docker compose up` before P4, use `docker compose down -v` afterwards. P4 changes V1, and a
           database that already applied the P3 version would fail Flyway's checksum check.
Cut/deferred (and why): The Stretch tier is out of scope for v1.0 (hybrid strategy, statement endpoint, PostgreSQL
           crash variant, webhooks on TaskRelay). The k6 scripts stay, because the benchmark table needs them.
