# STATUS  (updated at every step)

Project: LedgerCore   Step: P2 (scaffold)   Last updated: 2026-11-23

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
| P3 | `feat(db): add core tables with balance, currency and overdraft constraints` | next |
| P4 | `feat(db): make journal append-only and enforce zero-sum transactions at commit` | |
| P5 | `test(db): prove the schema rejects unbalanced, mutated and cross-currency entries` | |
| P6 | `docs: add invariants and failure-mode tables` | |
| W1 | transfers (PESSIMISTIC), idempotency, API, stored rejections | |
| W2 | concurrency tests, naive mutant, OPTIMISTIC, SERIALIZABLE | |
| W3 | invariant suite, scarce funds, mutants, first DECISIONS; tag `v0.1-core` | |
| W4 | holds, expiry sweeper, reversals, reconciliation | |
| W5 | outbox, Kafka, webhooks, API-key auth, crash test | |
| W6 | metrics and dashboard, k6, README and docs; tag `v1.0` | |

## This step

Done:      Scaffold: Spring Boot 4.2.0 on Java 25, Maven wrapper (Maven 3.9.16), Flyway, Testcontainers with
           postgres:16.16, Dockerfile (JDK build stage, JRE runtime, non-root user), Compose with PostgreSQL and the
           app, CI (tests, then image build). Three smoke tests: PostgreSQL 16 reachable, Flyway pointed at
           db/migration, /actuator/health UP.
           Found and fixed: the JDBC driver sends the JVM's time zone to PostgreSQL, and the postgres:16 image
           rejects legacy names like Asia/Calcutta (common on WSL). The service and the tests now run in UTC.
Next:      P3, the V1 migration (tables and constraints).
Blocked:   Nothing.
Checked in the build sandbox (2026-11-23): ./mvnw verify on JDK 25 with Testcontainers (3 tests green);
           docker build; docker compose up with /actuator/health returning UP.
Not run yet: CI on GitHub; ./mvnw verify and docker compose up on my laptop (checkpoint after P2).
Cut/deferred (and why): The Stretch tier is out of scope for v1.0 (hybrid strategy, statement endpoint, PostgreSQL
           crash variant, webhooks on TaskRelay). The k6 scripts stay, because the benchmark table needs them.
