# STATUS  (updated at every step)

Project: LedgerCore   Step: W1.3 (the HTTP API)   Last updated: 2026-12-06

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
| W1.4 | `test(posting): rejections are stored, transient errors are not` | next |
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
| 2026-12-04 | GitHub Actions | CI run #5 (P6 commit) | green |
| 2026-12-06 | Build sandbox | W1.1: `./mvnw verify` | 72 tests green |
| 2026-12-06 | Build sandbox | W1.1: 10 code mutants (lock order, tenant filter, each business rule, outbox, kind, signs) | 10 of 10 caught |
| 2026-12-06 | Build sandbox | W1.2: `./mvnw verify` | 99 tests green |
| 2026-12-06 | Build sandbox | W1.2: 13 code mutants (claim, hash check, claim timeout, stored answer, tenant in `read_key`, retry rules, budget, jitter, canonical JSON) | 13 of 13 caught, after one test was strengthened (jitter) |
| 2026-12-06 | Build sandbox | W1.3: `./mvnw verify` | 169 tests green |
| 2026-12-06 | Build sandbox | W1.3: 17 code mutants (tenant check, key checks, strict parsing, amount range, hash input, response headers and types, account endpoints) | 17 of 17 caught, after one test was fixed (duplicate key) |
| 2026-12-06 | Build sandbox | W1.3: image build, `docker compose up`, the README's "Try it" steps with curl | deposit, transfer, replay, reused key and insufficient funds as documented; app connected as `ledger_app` |

## This step

Done:      The HTTP API. `POST /v1/transfers` (key required, strict JSON, one answer per result type),
           `POST /v1/accounts` and `GET /v1/accounts/{id}`. Every error is `application/problem+json` with a `code`.
           A temporary interceptor reads the tenant from `X-Tenant-Id`. Two decisions recorded in design.md section 6:
           account creation takes no idempotency key (`external_ref` plays that role, `409 EXTERNAL_REF_TAKEN`), and
           the tenant check is an interceptor, not a filter (a filter broke context startup in the tests).
           `ops/dev-tenant.sql` and a "Try it" section in the README, for trying it by hand.
           `spring-boot-starter-validation` removed from the pom: nothing uses Bean Validation.
Next:      W1.4: tests that every business rejection is stored and replayed even after the state changes, and that
           transient failures (injected 40001, statement timeout, a CHECK violation) are never stored.
Blocked:   Nothing.
Not run yet: CI for this commit.
Cut/deferred (and why): The Stretch tier is out of scope for v1.0 (hybrid strategy, statement endpoint, PostgreSQL
           crash variant, webhooks on TaskRelay). The k6 scripts stay, because the benchmark table needs them.
