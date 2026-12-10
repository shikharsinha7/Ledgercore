# LedgerCore

An idempotent double-entry ledger on PostgreSQL: money can't be created or lost when requests are retried, run
concurrently, or interrupted by a crash in the middle of a write.

[![ci](https://github.com/shikharsinha7/ledgercore/actions/workflows/ci.yml/badge.svg)](https://github.com/shikharsinha7/ledgercore/actions/workflows/ci.yml)

- **Transfers, holds and reversals over HTTP**, double-entry, each one safe to retry: an `Idempotency-Key` that the
  database enforces gives every request at most one effect and always the same answer.
- **Three concurrency strategies**, row locks, version checks and SERIALIZABLE, behind one interface, held to the same
  tests, and [benchmarked](#benchmarks) against each other.
- **Tested by trying to break it:** randomized concurrent runs that check every invariant and every answer; five
  deliberately broken strategies the tests must catch; a crash test that kills the app with `SIGKILL` again and again
  while transfers run, then finds the ledger exactly right.
- **Events through a transactional outbox** to Kafka, then signed webhooks, each event applied once however many
  copies arrive.
- **Watched:** Prometheus metrics, alert rules and a Grafana dashboard, and a reconciliation job that checks every
  cached number against the journal.

On my laptop, row locks posted about 810 transfers a second on uniform traffic (p99 93 ms), and the benchmark's
36 runs made over a million postings with no wrong answer ([Benchmarks](#benchmarks)). Java 25, Spring Boot 4, plain
JDBC, PostgreSQL 16, Kafka. Where it is now: [docs/STATUS.md](docs/STATUS.md).

## Demo

A 60-second clip goes here at v1.0: start the stack, run the crash test, show the invariant report.

## Why this exists

A payment API has to survive its own clients. They time out and retry, they send the same request twice from two
servers, and they hit the same account from many places at once. Each of those, handled carelessly, either moves
money twice or loses an update, and both look like a normal `201` when they happen.

LedgerCore is a small ledger built to make those failures impossible rather than unlikely, and to prove it with tests
that try hard to break it: thousands of concurrent requests with retries and reused keys mixed in, then a check of
every rule the ledger promises, and deliberately broken versions of the code that the same tests must catch.

## How a transfer works

```
client ──HTTP──► TransferController ──► TransferService: retry loop (conflicts only, 8 attempts, 3 s)
                                              │  one attempt = one database transaction
                                              ▼
                                  posting strategy: PESSIMISTIC | OPTIMISTIC | SERIALIZABLE
                                              │
                                              ▼
            PostgreSQL 16: idempotency_records · accounts · transactions + entries · outbox_events
                                              ┆
                                              ▼
                OutboxPublisher (one instance at a time) → Kafka topic ledger.events
                                              │
                                              ▼
                WebhookConsumer (dedupe by event_id) → webhook_deliveries → DeliveryDispatcher → signed POSTs
```

One `POST /v1/transfers`, under the default strategy, in one transaction:

1. Claim the `Idempotency-Key` as the first statement. If it's taken, wait for that request to finish, then return
   its stored answer (or `422` if the key was used for a different request).
2. Lock both accounts, lowest id first, so transfers in opposite directions can't deadlock.
3. Check the rules: same currency, both accounts active, enough available money.
4. Change both balances relative to themselves, write two journal entries that sum to zero, and an outbox event.
5. Store the answer with the key, and commit. Everything happens, or nothing does.

A conflict (a deadlock, a serialization failure, a version clash, a lock wait over 2 s) rolls the attempt back and
the whole thing runs again; after the limit the answer is `503`, and nothing was stored.

## What it guarantees

Each guarantee, with what enforces it and the test that checks it, is in [docs/invariants.md](docs/invariants.md).
In short:

- Every transaction has at least two entries and sums to zero; PostgreSQL checks this at commit.
- Every account's balance equals the sum of its journal entries, and the journal can't be changed or deleted.
- One idempotency key has at most one effect, and always gets the same answer. A key reused for a different request
  is refused.
- No customer account is overdrawn, and money a hold reserves can't be spent elsewhere.
- A hold ends exactly once (captured, voided or expired), and is charged at most once.
- A transaction is reversed at most once, by entries that exactly negate it.
- Every posting writes exactly one outbox event, in the same transaction.

And what it doesn't: a client that retries with a *new* key has sent a new request, and it runs. There is no
currency conversion. A reversal can't take back money the receiver has already spent: it's refused with
`INSUFFICIENT_FUNDS`, a business rule (a real system might instead let that account go negative and chase the debt).
The full list is at the end of
[docs/invariants.md](docs/invariants.md).

## Run it

### Start it

Needs Docker.

```
docker compose up --build                    # PostgreSQL and the app
docker compose --profile events up --build   # the same, plus Kafka
```

Then `http://localhost:8080/actuator/health` should answer with `"status":"UP"`. Without Kafka the app works as usual,
and its events wait in the outbox (the log says the publisher can't reach Kafka, about every 30 s); start Kafka later
with `docker compose --profile events up -d kafka` and they go out. To watch them:

```
docker compose exec kafka /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server localhost:9092 \
  --topic ledger.events --from-beginning --formatter-property print.key=true
```

### Try it by hand

Every `/v1` request carries a tenant's API key (`Authorization: Bearer lc_...`). Tenants and keys are made by an
admin script that runs as the database owner, never through the API. It creates the tenant, its funding account (money
enters the ledger from there) and its first key, and prints them; the key is shown only here:

```
docker compose exec -T postgres psql -U ledger_owner -d ledger -v name=acme -v currency=INR < ops/new-tenant.sql
KEY=<api_key>; FUNDING=<funding_account>; AUTH="Authorization: Bearer $KEY"
curl -X POST localhost:8080/v1/accounts -H "$AUTH" -H 'Content-Type: application/json' \
     -d '{"currency":"INR","external_ref":"alice"}'                                     # answers with the new "id"
ALICE=<id>
```

Move ₹1,000 into it (amounts are minor units: 100000 paise). Run the same command twice: the second answer is the
first one again, marked `Idempotent-Replay: true`, and the money moves once.

```
curl -i -X POST localhost:8080/v1/transfers -H "$AUTH" -H 'Content-Type: application/json' \
     -H 'Idempotency-Key: deposit-1' \
     -d "{\"from_account_id\":$FUNDING,\"to_account_id\":$ALICE,\"amount_minor\":100000,\"currency\":\"INR\"}"
curl localhost:8080/v1/accounts/$ALICE -H "$AUTH"
```

Reserve ₹300 with a hold, then charge ₹200 of it to a second account (create `$BOB` like Alice); the other ₹100 is
released. Then check every cached number against the journal (Compose sets the admin token `dev-admin-token`, for
local use only):

```
curl -X POST localhost:8080/v1/holds -H "$AUTH" -H 'Content-Type: application/json' \
     -H 'Idempotency-Key: hold-1' \
     -d "{\"account_id\":$ALICE,\"amount_minor\":30000,\"currency\":\"INR\",\"expires_in_seconds\":3600}"   # answers with "hold_id"
curl -X POST localhost:8080/v1/holds/<hold_id>/capture -H "$AUTH" -H 'Content-Type: application/json' \
     -H 'Idempotency-Key: capture-1' -d "{\"to_account_id\":$BOB,\"amount_minor\":20000}"
curl -i -X POST localhost:8080/admin/reconcile -H 'Authorization: Bearer dev-admin-token'    # 202 and a Location
curl localhost:8080/admin/reconciliation-runs/1 -H 'Authorization: Bearer dev-admin-token'   # "status":"CLEAN"
```

More keys for a tenant, and revoking one (for rotation): `ops/new-api-key.sql` and `ops/revoke-api-key.sql`; each
says how to run it at its top.

Webhooks (with `--profile events`): register a URL, and every later event of the tenant is POSTed to it, signed with
the secret in the answer. The URL must resolve to a public address, so `localhost` won't do; a public request
inspector such as webhook.site shows the deliveries arrive. The log shows each one's state:

```
curl -X POST localhost:8080/v1/webhook-endpoints -H "$AUTH" -H 'Content-Type: application/json' \
     -d '{"url":"https://webhook.site/<your-id>"}'          # answers with "secret": keep it, it's shown once
curl localhost:8080/v1/webhook-deliveries -H "$AUTH"
```

### Watch it: metrics, alerts, dashboard

```
docker compose --profile full up -d --build   # PostgreSQL, the app, Kafka, Prometheus and Grafana
```

- **Grafana** at http://localhost:3000 opens on the LedgerCore dashboard (no sign-in needed to look; `admin`/`admin`
  to edit). The top row is what must stay at zero: CHECK violations, deadlocks, reconciliation findings, how long the
  oldest event has waited to be published, dead webhook deliveries. Below it: requests by outcome, latency, retries by
  reason, idempotency, the outbox backlog, reconciliation, the connection pool.
- **Prometheus** at http://localhost:9090, with the alert rules at http://localhost:9090/alerts
  ([ops/prometheus/alerts.yml](ops/prometheus/alerts.yml); there's no Alertmanager, so that page is where a firing
  alert shows). `docker compose stop kafka` while transfers run, and a minute later `LedgerOutboxStuck` fires; start
  Kafka again and the backlog drains.
- **The raw metrics** at http://localhost:8080/actuator/prometheus. Every LedgerCore metric is defined in one class,
  [`LedgerMetrics`](src/main/java/io/github/shikharsinha7/ledgercore/config/LedgerMetrics.java), and
  [docs/failure-modes.md](docs/failure-modes.md) says which one shows each failure.

### Run the tests

Needs JDK 25 and a running Docker daemon: the tests start a real PostgreSQL 16 and a Kafka broker with
Testcontainers.

```
./mvnw verify
```

The randomized suite prints one line per run, with its seed. To send the same requests again (the thread timing
will differ), or to make a run bigger:

```
./mvnw test -Dtest=InvariantSuiteTest -Dinvariant.seed=<seed> -Dinvariant.operations=50000 -Dinvariant.threads=32
```

A nightly workflow runs it at 200,000 requests per run.

### Break it: the crash test

The crash test kills the app with `SIGKILL` while transfers run, then checks the ledger (it's skipped in a normal
build). Against a running stack:

```
docker compose --profile events up -d --build
./mvnw test -Dtest=CrashTest -Dchaos=true
```

### Measure it: the benchmark

```
./load/bench.sh      # about an hour; see Benchmarks
```

## Failure modes

Every row is a test. All 25, with what the system does and how each is noticed in production, are in
[docs/failure-modes.md](docs/failure-modes.md); these are the ones interviewers ask about.

| What goes wrong | What happens | The test |
|---|---|---|
| The client times out and retries, not knowing whether it worked | A replay if it had committed, a fresh run if not; never twice | `CrashTest` |
| Sixteen copies of one request arrive at once | One runs; the others wait on the key and replay its answer | `ConcurrencyTest.sixteenCopiesOfOneRequestPostOnceAndAllReplayTheSameAnswer` |
| The same key comes back with a different request | `422 IDEMPOTENCY_KEY_REUSED`; nothing runs | `IdempotencyTest.sameKeyWithADifferentRequestIsRefusedAndNothingRuns` |
| A→B and B→A at the same moment | No deadlock: accounts are always locked lowest id first | `ConcurrencyTest.transfersBothWaysBetweenTwoAccountsNeverDeadlock` |
| Fifty debits race for one balance | Exactly the ones the money covers succeed; the overdraft CHECK never has to fire | `ConcurrencyTest.fiftyDebitsAgainstOneBalanceExactlyTenSucceed` |
| The app is killed with `SIGKILL` mid-write | PostgreSQL rolls back what didn't commit; the retry replays what did | `CrashTest` |
| Capture, void and expiry race for one hold | Exactly one wins, every time | `HoldRaceTest.captureVoidAndExpiryRacingForOneHoldHaveExactlyOneWinnerEveryRound` |
| Kafka is down | Transfers carry on; events wait in the outbox and arrive exactly once when it's back | `KafkaOutageTest.eventsPostedWhileKafkaIsDownReachTheTopicAndTheConsumerExactlyOnceOnceItIsBack` |
| A read-modify-write in Java (the classic wallet bug) | Lost updates: money appears or vanishes, every request still gets `201` | `NaiveStrategyTest.naiveLosesUpdatesAndReconciliationSeesItThoughEveryRequestGot201` (a strategy that exists only to fail) |
| A cached balance disagrees with the journal | Reconciliation names the account and both values; an alert fires | `ReconciliationJobTest.aBalanceChangedByHandIsReportedWithItsAccountAndBothValues` |

## Benchmarks

The three strategies on two kinds of traffic: uniform (each transfer between two accounts picked at random) and a hot
account (half of all transfers involve one account). Measured on my laptop on 9 Dec 2026, at commit `4c8bd5f`:
Intel i7-1260P, 16 GB, Windows with WSL2 (6 CPUs and 8 GB for Docker); the app and PostgreSQL limited to 2 CPUs
each; k6 on the same machine. 32 virtual users, 60 s per run, 1,000 accounts per run, Kafka running. Each cell is the
median of three runs, with the lowest and highest in brackets.

| Strategy | Traffic | Posted/s | p50 ms | p99 ms | Failed attempts | 503s | Wrong outcomes | Runs |
|---|---|---|---|---|---|---|---|---|
| PESSIMISTIC | uniform | 812.9 (773.5-815.1) | 33.1 (31.9-34.2) | 93.0 (91.6-105.1) | 0 | 0 | 0 | 3 |
| OPTIMISTIC | uniform | 728.1 (709.8-786.5) | 39.7 (35.4-41.2) | 115.4 (108.5-117.0) | 1,785 | 0 | 0 | 3 |
| SERIALIZABLE | uniform | 664.2 (651.1-723.5) | 44.0 (38.7-44.6) | 134.5 (133.9-147.2) | 2,866 | 24 | 0 | 3 |
| PESSIMISTIC | hot | 393.1 (368.2-406.3) | 58.1 (57.3-61.1) | 411.1 (407.0-471.4) | 0 | 0 | 0 | 3 |
| OPTIMISTIC | hot | 230.3 (229.7-235.6) | 19.3 (19.2-19.6) | 593.4 (582.4-614.2) | 40,831 | 3,033 | 0 | 3 |
| SERIALIZABLE | hot | 209.1 (175.7-220.2) | 31.4 (26.9-35.4) | 647.5 (588.2-1469.7) | 41,374 | 3,291 | 0 | 3 |

What it shows:

- **Row locks came out ahead on both kinds of traffic:** a little on uniform traffic (PESSIMISTIC's slowest run was
  slower than OPTIMISTIC's fastest), a lot on the hot account. With conflicts rare, a lock costs a wait that almost
  never happens, while OPTIMISTIC and SERIALIZABLE still pay for the conflicts that do: every failed attempt is a
  rolled-back transaction and a retry.
- **On a hot account the difference is failures, not speed.** PESSIMISTIC queues on the hot row and every request
  gets an answer. OPTIMISTIC and SERIALIZABLE retried about three times per posting, and about a fifth of their
  requests (18% and 21%) used up 8 attempts or 3 s and got `503`.
- **A good median can hide that.** OPTIMISTIC had the lowest p50 on the hot account, because requests that miss the
  hot row never wait; p99 and the `503`s show the rest.
- **Nothing came out wrong.** Over all 36 runs, warm-ups and the duplicates check included: 1,003,552 postings,
  570,456 repeats of a key that got the stored answer back, and a clean reconciliation of the whole ledger after every
  run.

All of it, raw output included, is in [docs/benchmarks/2026-12-09_0850](docs/benchmarks/2026-12-09_0850/).

**Run it again:** `./load/bench.sh` (about an hour). For each strategy it starts from an empty database with Kafka running,
restarts the app on that strategy, and for each kind of traffic runs [k6](load/k6/) once to warm up (thrown away) and
three times for the table: 32 virtual users sending transfers back to back for 60 s, each run over 1,000 accounts of
its own. It writes the machine's details, every run's raw output, a CSV and the table to `docs/benchmarks/`.

**How to read it:** posted/s counts new postings only. p50 and p99 are over every transfer request, refusals and
`503`s included, so a request that retried for 3 s and gave up is in p99. Failed attempts are the app's own counts
(serialization failures, optimistic conflicts, lock timeouts, deadlocks), each followed by a retry or a `503`; a
lock wait isn't a failed attempt, which is why PESSIMISTIC shows 0. Failed attempts and `503`s are per run (the median
of the three). Wrong outcomes are answers that shouldn't happen (a `500`, a replay that differs) plus whatever a
reconciliation of the whole ledger finds after the run, over all three runs; any number but 0 there would make the
row meaningless.

**Caveats:** one laptop, one afternoon; k6 runs on it too, competing with the app and the database for the same CPUs,
so the numbers are conservative and only compare with each other. The app has 2 CPUs and 640 MB, PostgreSQL 2 CPUs and 512 MB
(docker-compose.yml). 1,000 accounts and not fewer: with a tiny accounts table PostgreSQL reads it with a sequential
scan, which under SERIALIZABLE locks the whole table for reading and makes most concurrent transfers conflict
(DECISIONS L-D-17 has the numbers). `duplicates.js` checks that a key sent three times under load gets the same answer
each time; it isn't a row of this table.

## Design decisions and scaling

The ones that shape everything else, from [DECISIONS.md](DECISIONS.md) (25 entries, each with the evidence behind it):

- **The idempotency key is claimed in the same transaction as the money** (L-D-2), so a crash leaves both or neither.
  A separate "in progress" record would only be needed if the side effect lived outside the database.
- **Accounts are locked in ascending id order** (L-D-4). The test that locks in request order instead produced
  hundreds of deadlocks; this order produced none.
- **Business refusals are stored and replayed; transient failures are not** (L-D-7). The same key always gets the same
  answer, and a `503` leaves the key free for a real retry.
- **Plain JDBC, not JPA** (L-D-1): the SQL, its locks and its order are the point of the project, so none of it is
  hidden.
- **Row locks by default** (L-D-15): the benchmark's hot account is why.

What breaks first at 10x and 100x, and what I'd change: [SCALING.md](SCALING.md). The full design:
[docs/design.md](docs/design.md).

## API

| Endpoint | What it does |
|---|---|
| `POST /v1/accounts` | Creates a customer account (`currency`, optional `external_ref`) |
| `GET /v1/accounts/{id}` | Balance, held and available money |
| `POST /v1/transfers` | Moves money; needs an `Idempotency-Key` header |
| `POST /v1/holds` | Reserves money on an account until the hold is captured, voided or expires (1 minute to 7 days); needs an `Idempotency-Key` |
| `POST /v1/holds/{id}/capture` | Charges a hold, all of it or part, into another account; needs an `Idempotency-Key` |
| `POST /v1/holds/{id}/void` | Releases a hold without charging it; needs an `Idempotency-Key` |
| `GET /v1/transactions/{id}` | A posted transaction, its entries, and whether it has been reversed |
| `POST /v1/transactions/{id}/reverse` | Undoes a transaction with a new one that negates it, at most once; needs an `Idempotency-Key` |
| `POST /v1/webhook-endpoints` | Registers a URL for the tenant's events; the answer shows the signing secret, once |
| `GET /v1/webhook-deliveries` | The delivery log, newest first, optionally by `status` (`PENDING`, `DELIVERED`, `DEAD`) |
| `POST /admin/reconcile` | Starts a reconciliation run (admin token); `GET /admin/reconciliation-runs/{id}` gives its findings |

Errors are `application/problem+json` with a `code`, such as `INSUFFICIENT_FUNDS`, `IDEMPOTENCY_KEY_REUSED`,
`REQUEST_IN_PROGRESS` or `TRY_AGAIN`. The full contract is in [docs/design.md](docs/design.md), section 6.

## Repo layout

```
src/main/java/.../ledgercore/
  api/            HTTP: controllers, request parsing, problem+json errors
  posting/        the transfer: retry loop, the three strategies, rules, repositories, and the key steps every
                  money-moving request shares
  holds/          reserving money: authorize, capture, void, and the expiry sweeper
  reversal/       undoing a posted transaction
  reconcile/      checking the cached numbers against the journal
  idempotency/    claiming keys and storing answers
  outbox/         the events each posting writes, and the publisher that sends them to Kafka
  webhooks/       the consumer that turns events into deliveries, and the dispatcher that sends them
  config/         transactions, web setup, and LedgerMetrics (every metric the app defines)
  domain/         money rules, error codes, problem+json
src/main/resources/db/migration/   the schema (V1), the database roles (V2), one more reconciliation finding (V3),
                                   one webhook endpoint per URL per tenant (V4)
src/test/java/.../ledgercore/
  schema/         what the database itself refuses
  posting/, idempotency/, holds/, reversal/, api/     behaviour, per strategy where it matters
  reconcile/, outbox/, webhooks/   reconciliation, the publisher, the consumer and the dispatcher, each on a
                  database of its own; Kafka and an HTTP receiver where they need one
  invariants/     the randomized suite and the invariant checker
  mutants/        deliberately broken strategies the tests must catch
  config/         what the app's metrics report, read from /actuator/prometheus
  chaos/          the crash test, which kills the app again and again while transfers run
docs/             design, invariants, failure modes, status; benchmarks/ for the benchmark's raw results
ops/              admin scripts for tenants and API keys; Prometheus config and alert rules; the Grafana dashboard
load/             the benchmark: the k6 scenarios, bench.sh that runs them all, and BenchmarkTable.java
```

## Limitations and what's next

- One PostgreSQL, one currency per transfer, no sharding: [SCALING.md](SCALING.md) says where each limit is and what
  would replace it.
- A hot account caps throughput whatever the strategy: about 390 transfers a second with row locks on my laptop. Real
  systems split such accounts into sub-accounts; that isn't built.
- The optimistic strategy doesn't fall back to locking after repeated conflicts. That hybrid is the clear next step
  for hot rows (L-D-15).
- Webhook endpoints can't be listed, changed, rotated or deleted through the API. URLs are checked against internal
  addresses at registration and before each attempt, but a name that changes what it resolves to between the check
  and the connection (DNS rebinding) isn't stopped; production would send deliveries through an egress proxy.
- The metrics endpoint is on the app's own port, open to anyone who can reach it. It holds counts, not tenant data; a
  real deployment would serve it on a separate management port that only Prometheus can reach.
- Not tested: PostgreSQL itself killed mid-load, and a storm of simultaneous copies of one request filling the
  connection pool ([docs/failure-modes.md](docs/failure-modes.md), L-F-7 and L-F-20).

## Stack

Java 25, Spring Boot 4, plain JDBC (`JdbcClient`, `TransactionTemplate`), Flyway, PostgreSQL 16, Kafka 4 (one broker,
KRaft) through the plain client, JUnit and Testcontainers.

## How this was built

The code in this repository was written with Claude (Anthropic's AI assistant). I review and commit each step, and
CI runs the test suite on every push.

## License

MIT
