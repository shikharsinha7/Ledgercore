# STATUS  (updated at every step)

Project: LedgerCore   Step: P6 (invariant and failure-mode tables)   Last updated: 2026-12-04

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
| W1 | transfers (PESSIMISTIC), idempotency, API, stored rejections | next |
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
| 2026-12-03 | GitHub Actions | CI run #3 (P4 commit) | green |
| 2026-12-04 | Build sandbox | P5: `./mvnw verify` | 50 tests green, one PostgreSQL container |
| 2026-12-04 | Build sandbox | P5: 24 schema mutants (each rule removed, its test run) | 24 of 24 caught |
| 2026-12-04 | GitHub Actions | CI run #4 (P5 commit) | green |

## This step

Done:      `docs/invariants.md` and `docs/failure-modes.md`. Every invariant (L-INV-1 to 15) and failure mode (L-F-1 to
           25) has its enforcement, the exact tests that check it today, and the step that adds the rest. Every test
           name in them was checked against the code. L-F-7 (PostgreSQL killed) has no test, with the reason stated:
           it's in the Stretch tier.
           README links to both. Pre-work (P1 to P6) is complete.
Next:      Week 1: `POST /v1/transfers` with the PESSIMISTIC strategy, idempotency, problem+json errors, stored
           rejections, and both lock-timeout paths.
Blocked:   Nothing.
Not run yet: CI for this commit (documentation only; no code changed).
Cut/deferred (and why): The Stretch tier is out of scope for v1.0 (hybrid strategy, statement endpoint, PostgreSQL
           crash variant, webhooks on TaskRelay). The k6 scripts stay, because the benchmark table needs them.
