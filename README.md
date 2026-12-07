# LedgerCore

An idempotent double-entry ledger on PostgreSQL: money can't be created or lost when requests are retried, run
concurrently, or interrupted by a crash in the middle of a write.

[![ci](https://github.com/shikharsinha7/ledgercore/actions/workflows/ci.yml/badge.svg)](https://github.com/shikharsinha7/ledgercore/actions/workflows/ci.yml)

**Status: under construction.** Transfers work end to end over HTTP: row locks, journal entries, an outbox event,
idempotency keys with replay, and retries, under three concurrency strategies (row locks, version checks,
SERIALIZABLE). After randomized concurrent runs of 10,000 requests, with retries and reused keys mixed in, every
invariant is checked under each strategy, and so is every answer a client got back, including with money too
scarce for all requests to succeed. Five deliberately broken strategies (no lock, locks out of order, no
idempotency, no outbox event, a read-modify-write) each fail that suite, for the reason predicted.
[docs/STATUS.md](docs/STATUS.md) says where it is. The design is in
[docs/design.md](docs/design.md), and what it guarantees, with the test that checks each guarantee, is in
[docs/invariants.md](docs/invariants.md) and [docs/failure-modes.md](docs/failure-modes.md).

## Run it

Needs Docker.

```
docker compose up --build
```

Then `http://localhost:8080/actuator/health` should answer with `"status":"UP"`.

## Try it

Until API keys exist, a request names its tenant in an `X-Tenant-Id` header (local use only). Create a tenant and its
funding account (money enters the ledger from there), then a customer account:

```
docker compose exec -T postgres psql -U ledger_owner -d ledger < ops/dev-tenant.sql   # prints tenant, funding_account
TENANT=<tenant>; FUNDING=<funding_account>
curl -X POST localhost:8080/v1/accounts -H "X-Tenant-Id: $TENANT" -H 'Content-Type: application/json' \
     -d '{"currency":"INR","external_ref":"alice"}'                                     # answers with the new "id"
ALICE=<id>
```

Move ₹1,000 into it (amounts are minor units: 100000 paise). Run the same command twice: the second answer is the
first one again, marked `Idempotent-Replay: true`, and the money moves once.

```
curl -i -X POST localhost:8080/v1/transfers -H "X-Tenant-Id: $TENANT" -H 'Content-Type: application/json' \
     -H 'Idempotency-Key: deposit-1' \
     -d "{\"from_account_id\":$FUNDING,\"to_account_id\":$ALICE,\"amount_minor\":100000,\"currency\":\"INR\"}"
curl localhost:8080/v1/accounts/$ALICE -H "X-Tenant-Id: $TENANT"
```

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
