# STATUS  (updated at every step)

Project: LedgerCore   Step: P1 (design doc)   Last updated: 2026-11-23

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
| P2 | `chore: scaffold Spring Boot 4 project with Flyway, Testcontainers and CI` | next |
| P3 | `feat(db): add core tables with balance, currency and overdraft constraints` | |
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

Done:      Design doc for the Core and Then tiers.
Next:      P2, the scaffold.
Blocked:   Nothing.
Not run:   Nothing to run yet.
Cut/deferred (and why): The Stretch tier is out of scope for v1.0 (hybrid strategy, statement endpoint, PostgreSQL
           crash variant, webhooks on TaskRelay). The k6 scripts stay, because the benchmark table needs them.
