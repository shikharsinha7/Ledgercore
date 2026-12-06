# LedgerCore

An idempotent double-entry ledger on PostgreSQL: money can't be created or lost when requests are retried, run
concurrently, or interrupted by a crash in the middle of a write.

[![ci](https://github.com/shikharsinha7/ledgercore/actions/workflows/ci.yml/badge.svg)](https://github.com/shikharsinha7/ledgercore/actions/workflows/ci.yml)

**Status: under construction.** The database schema and its tests are done, and so is the code that posts a transfer
(row locks, journal entries, outbox event) with idempotency keys and retries. The HTTP API comes next.
[docs/STATUS.md](docs/STATUS.md) says where it is. The design is in
[docs/design.md](docs/design.md), and what it guarantees, with the test that checks each guarantee, is in
[docs/invariants.md](docs/invariants.md) and [docs/failure-modes.md](docs/failure-modes.md).

## Run it

Needs Docker.

```
docker compose up --build
```

Then `http://localhost:8080/actuator/health` should answer `{"status":"UP"}`.

## Run the tests

Needs JDK 25 and a running Docker daemon: the tests start a real PostgreSQL 16 with Testcontainers.

```
./mvnw verify
```

## Stack

Java 25, Spring Boot 4, plain JDBC (`JdbcClient`, `TransactionTemplate`), Flyway, PostgreSQL 16, JUnit and
Testcontainers. Kafka joins later for the event leg.

## How this was built

The code in this repository was written with Claude (Anthropic's AI assistant). I review and commit each step, and
CI runs the test suite on every push.

## License

MIT
