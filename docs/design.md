# LedgerCore design

This document covers the Core and Then tiers (v1.0). It was settled before implementation started (step P1 of the
plan). When a later step changes something here, this file is updated in the same commit and the reason goes into
`DECISIONS.md`.

## 1. The problem

A payments service moves money between accounts, and the total amount of money may only change when money really
enters or leaves the system. Three ordinary events break simple implementations: a client retries a request whose
answer it never received, two requests change the same account at the same moment, and the process dies in the
middle of a write. Each of them can create money, destroy money or charge someone twice, and none of them shows up in
a single-threaded happy-path test. LedgerCore is a small double-entry ledger service that stays correct under all
three by letting PostgreSQL decide: one database transaction per request, an idempotency key claimed inside that same
transaction, row locks taken in a fixed order, and constraints that refuse an unbalanced or overdrawn result. The
evidence is a test suite that passes against the real implementation and fails against deliberately broken copies of
it.

## 2. Non-goals

- Currency conversion. Every account has one currency; a transfer between accounts of different currencies is refused.
- Interest, fee schedules, statements as documents, regulatory reporting.
- Sharding, read replicas, multiple regions. `SCALING.md` says what would change.
- A real payment network or card processing. All money movement happens inside the ledger.
- A user interface or end-user logins. An API key identifies a tenant; Swagger UI is the only UI.
- Account administration beyond create and read. There is no freeze or close endpoint; tests freeze accounts with SQL.
- The Stretch tier of the plan: the hybrid optimistic-then-pessimistic strategy, the statement endpoint
  (`GET /v1/accounts/{id}/entries`), the crash variant that kills PostgreSQL instead of the app, and running webhook
  deliveries on TaskRelay. The k6 scripts stay in scope (week 6) because the benchmark table needs them; its numbers
  come only from laptop runs, labelled with machine, date and configuration.

## 3. Entities and tables

Money is always a `BIGINT` count of minor units (paise, cents) next to a `CHAR(3)` currency code. ₹10.50 is `1050`.
A request amount must be between 1 and 10^12 minor units: far below the `BIGINT` limit, and below 2^53, where
JavaScript clients start to lose precision.

| Entity | Table | What it holds | Rules that matter |
|---|---|---|---|
| Tenant | `tenants` | One customer of the API | Every table the API can reach carries `tenant_id`, and every query filters on it, so another tenant's row looks exactly like a missing one |
| API key | `api_keys` | SHA-256 of the key, its first 8 characters for logs, `revoked_at` | The raw key is shown once and never stored |
| Account | `accounts` | Currency, `balance_minor`, `held_minor`, `version`, `status`, `allow_negative` | `balance - held >= 0` unless `allow_negative` (a CHECK); `version` is also the entry counter (below) |
| Hold | `holds` | An amount reserved on an account until it is captured, voided or expires | `ACTIVE` moves to exactly one of `CAPTURED`, `VOIDED`, `EXPIRED` |
| Transaction | `transactions` | Journal header: kind, optional `hold_id` or `reverses_transaction_id` | Append-only; at least two entries; one capture per hold; one reversal per transaction |
| Entry | `entries` | One signed line per account: amount, `account_seq`, `balance_after_minor` | Append-only; the lines of a transaction sum to zero per currency |
| Idempotency record | `idempotency_records` | `(tenant_id, idem_key)` → request hash and stored response | Its primary key is the only source of truth for "have we seen this key" |
| Outbox event | `outbox_events` | An event row written in the same transaction as the posting | At most one `transaction.posted` event per transaction |
| Webhook endpoint | `webhook_endpoints` | URL and signing secret per tenant | Created through the API, never changed by it; one per URL per tenant (V4) |
| Processed event | `processed_events` | `(consumer, event_id)` | Consumer-side dedupe for at-least-once delivery |
| Webhook delivery | `webhook_deliveries` | One row per (endpoint, event), with attempts and the next attempt time | `PENDING` → `DELIVERED`, or `DEAD` after 10 failures |
| Reconciliation | `reconciliation_runs`, `reconciliation_exceptions` | One consistency check, and every mismatch it found | A run ends `CLEAN`, `DRIFT_FOUND` or `FAILED` |

**Signs and system accounts.** A credit is a positive entry and a debit a negative one, so the entries of one
transaction sum to zero and so does the whole journal. Money enters through a system account with
`allow_negative = true` (`FUNDING`): a deposit is `FUNDING −x, customer +x`. Customer accounts can never go below
zero. A system account can, and its negative balance is exactly the money that has entered the ledger through it.

**Why `version` is also the entry sequence.** Every posting on an account increments `version` while the account row
is locked, and the new entry stores that value as `account_seq`. Per account this gives 1, 2, 3, … with no gaps, a
statement order that does not depend on timestamps, and `UNIQUE (account_id, account_seq)` as a tripwire for any
code path that skipped the lock. Nothing else may bump `version`: reserving funds for a hold changes `held_minor`
only, and a status change leaves `version` alone.

**Why a stored balance and a journal.** The journal is the truth and the audit trail. The stored balance makes a
read cheap. Both are written in one transaction under the row lock, and reconciliation proves they agree.

**Migrations.**

- `V1__core.sql`: the verified `ledger_schema.sql`. Tables and constraints arrive in P3; the journal triggers arrive
  in P4 (append-only triggers on `entries` and `transactions`, plus two deferred constraint triggers that check at
  commit that every transaction has at least two entries and sums to zero per currency). V1 is extended between P3
  and P4 because nothing has applied it outside throwaway test databases yet. From P4 on, a migration that has been
  committed is never edited; changes go into a new file.
- `V2__roles.sql` (P4): the `ledger_app` role the service connects as. It can read and insert the journal but has no
  `UPDATE`, `DELETE` or `TRUNCATE` on it, so the journal stays append-only even if someone drops the triggers. Its
  password comes from a Flyway placeholder rather than being written into the file.
- `V3__journal_unbalanced_exception.sql` (week 4) and `V4__webhook_endpoint_url_unique.sql` (week 5): one more
  reconciliation finding kind (DECISIONS L-D-21), and one webhook endpoint per URL per tenant (L-D-22).

## 4. Invariants

Each one is enforced by the database where possible and checked by a test. `docs/invariants.md` (P6) gives every row
the test class and method that checks it, and `InvariantChecker` has one method per row.

| ID | Invariant | Enforced by | Tested by |
|---|---|---|---|
| L-INV-1 | Every transaction has at least two entries, and its entries sum to zero per currency. | Deferred constraint triggers `entries_zero_sum` and `transactions_min_lines` | Schema tests: an unbalanced or one-line transaction fails at `COMMIT` |
| L-INV-2 | The whole journal sums to zero. A workload of transfers between customers leaves the customer total unchanged. | L-INV-1 plus relative updates | Checker: global sum is 0; the randomized suite compares totals before and after |
| L-INV-3 | Every account's `balance_minor` equals the sum of its entries. | Balance and entries written in one transaction under the row lock | `recon_balance` is empty after every run; it is not for the naive strategy |
| L-INV-4 | No customer account has `balance_minor - held_minor < 0`. | CHECK `accounts_no_overdraft`, plus the funds check in code | Schema test; many concurrent debits on one account |
| L-INV-5 | One `(tenant, key)` has at most one effect, and always gets the same answer. | Primary key of `idempotency_records`, claimed first | 16 threads send one key at the same instant, 100 rounds: one posting per round |
| L-INV-6 | A key reused with a different payload never executes. | Stored request hash, compared on every repeat | A duplicate with a changed amount gets 422 and posts nothing |
| L-INV-7 | Entries and transactions are never changed or deleted. | Triggers, and the `ledger_app` role's privileges | `UPDATE`, `DELETE`, `TRUNCATE` fail; as `ledger_app` they fail even with the triggers switched off |
| L-INV-8 | Per account, `account_seq` runs 1..n without gaps, `version = max(account_seq)`, and each `balance_after` is the previous one plus the amount. | `UNIQUE (account_id, account_seq)`; `version` bumped only by postings, under the lock | `recon_sequence`, `recon_version`, `recon_chain` are empty |
| L-INV-9 | `held_minor` equals the sum of the account's `ACTIVE` holds. | Hold flows change both in one transaction | `recon_held`; the hold race test |
| L-INV-10 | A hold reaches exactly one terminal state and is captured at most once. | `UPDATE … WHERE status = 'ACTIVE'`; `UNIQUE (hold_id)` on `transactions` | Capture, void and expiry race on one hold |
| L-INV-11 | Every transaction has exactly one `transaction.posted` outbox event. | Insert in the same transaction; partial unique index | `recon_outbox` is empty; the `NoOutboxStrategy` mutant is caught |
| L-INV-12 | A consumer applies each `event_id` at most once. | Primary key of `processed_events` | Every event published twice gives one delivery row per endpoint |
| L-INV-13 | A transaction is reversed at most once, by entries that exactly negate it. | `UNIQUE (reverses_transaction_id)` | A second reversal gets a stored `409 ALREADY_REVERSED`; entries compared with the original |
| L-INV-14 | An entry's currency is its account's currency. | Composite foreign key `(account_id, currency)` | Schema test |
| L-INV-15 | Money is a whole number of minor units, and a request amount is between 1 and 10^12. | `BIGINT` columns; request validation | Boundary tests: 0, negative, 10^12 + 1, `Long.MAX_VALUE` |

## 5. Failure list

`docs/failure-modes.md` (P6) adds the test for every row, or the reason a row has none. The names under **How it is
noticed** are Prometheus metrics, all defined in `config/LedgerMetrics` except Spring Boot's `http_server_*` and
`hikaricp_*`; the alert rules are `ops/prometheus/alerts.yml` (W6.1).

| ID | What goes wrong | What the system does | How it is noticed |
|---|---|---|---|
| L-F-1 | Client retries after a success | Replays the stored response; nothing new is posted | `ledger_requests_total{outcome="REPLAYED"}` |
| L-F-2 | Client times out and retries without knowing the outcome | A fresh run if nothing committed, a replay if it did | Same counter |
| L-F-3 | Same key, different payload | `422 IDEMPOTENCY_KEY_REUSED` | `ledger_requests_total{outcome="IDEMPOTENCY_KEY_REUSED"}` |
| L-F-4 | Several copies of one request arrive at once | One runs; the others wait on the key's primary key, then replay, or get `409` after `lock_timeout` | `ledger_requests_total{outcome="REQUEST_IN_PROGRESS"}`, `ledger_lock_timeout_total{stage="key"}` |
| L-F-5 | App killed before commit | PostgreSQL rolls the whole transaction back: no key, no money moved | Client retries; nothing to repair |
| L-F-6 | App killed after commit, before it answers | Money moved; the retry is a replay | `ledger_requests_total{outcome="REPLAYED"}` |
| L-F-7 | PostgreSQL killed mid-load | Each transaction is committed whole or lost whole (WAL); clients see errors and retry | `ledger_requests_total{outcome="TRY_AGAIN"}`, `hikaricp_connections_timeout_total`. Test is Stretch, not built |
| L-F-8 | A→B and B→A at the same time | Ordered locks prevent the deadlock; if one happens anyway (a bug), `40P01` is retried and counted | `ledger_deadlocks_total` must stay 0 |
| L-F-9 | Serialization failure under SERIALIZABLE | Retried with jittered backoff; `503` after the cap | `ledger_serialization_failures_total` |
| L-F-10 | Optimistic version conflict | Retried; `503` after the cap | `ledger_optimistic_conflicts_total` |
| L-F-11 | Lost update from read-modify-write in Java | Money created or destroyed. Only the test-only naive strategy does this | `ledger_reconciliation_findings` > 0 |
| L-F-12 | Two debits race for one balance | One gets `INSUFFICIENT_FUNDS`; the CHECK is the backstop | `ledger_check_violation_total` must stay 0 |
| L-F-13 | Expiry races a capture or a void | Exactly one wins | `ledger_requests_total{outcome="HOLD_NOT_ACTIVE"}` for the losers; `ledger_holds_expired_total` |
| L-F-14 | Capture of an expired hold | `409 HOLD_EXPIRED` | `ledger_requests_total{outcome="HOLD_EXPIRED"}` |
| L-F-15 | Kafka is down | Outbox rows pile up; the publisher retries; transfers are not affected | `ledger_outbox_unpublished`; `ledger_outbox_oldest_age_seconds` above 60 |
| L-F-16 | Publisher dies after the Kafka ack, before marking the row | The event is sent twice; the consumer dedupes | `ledger_events_consumed_total{result="duplicate"}` |
| L-F-17 | Webhook endpoint down or slow | Backoff, then `DEAD` after 10 attempts; postings unaffected | `ledger_webhook_attempts_total{result="failed"}`, and `{result="dead"}` going up |
| L-F-18 | Someone replays or forges a webhook | HMAC signature with a timestamp the receiver checks | Signature failures at the receiver |
| L-F-19 | Reconciliation finds drift | Run ends `DRIFT_FOUND` with one exception row per finding | `ledger_reconciliation_findings` > 0; `ledger_reconciliation_drift_accounts` says how many accounts |
| L-F-20 | Blocked duplicates exhaust the connection pool | Requests wait at most `connectionTimeout` (2 s), then fail fast | `hikaricp_connections_pending` |
| L-F-21 | Huge, zero, negative or malformed amount | `400 INVALID_AMOUNT` | `http_server_requests_seconds_count{status="400"}` |
| L-F-22 | Request names another tenant's account | Behaves exactly like a missing account | — |
| L-F-23 | App and database clocks disagree | Deadlines use the database's `clock_timestamp()` | — |
| L-F-24 | Account frozen or closed while a request is in flight | PESSIMISTIC re-checks status after the lock; OPTIMISTIC's update guards `status = 'ACTIVE'`; SERIALIZABLE gets `40001` and the retry sees the new status. A freeze never bumps `version` | — |
| L-F-25 | An account row stays locked longer than `lock_timeout` | `55P03` after the key claim: roll back, retry with backoff, `503 TRY_AGAIN` after the cap, nothing stored | `ledger_lock_timeout_total{stage="account"}` |

## 6. API

Base path `/v1`. JSON bodies with snake_case field names. Errors use `application/problem+json` (RFC 9457) with an
extra `code` field. Amounts are integers in minor units.

**Who is calling.** `Authorization: Bearer <api-key>`. `ApiKeyInterceptor`, a Spring MVC interceptor on `/v1/**`,
hashes the key with SHA-256 and looks the hash up in `api_keys` (unique), skipping revoked keys; the tenant goes into a
request attribute the controllers read. A missing, malformed, unknown or revoked key gets the same
`401 UNAUTHENTICATED`. Keys are `lc_` and 64 hex digits (244 random bits from two `gen_random_uuid()` calls), shown
once by the script that makes them; the database keeps the hash and the first 8 characters (to tell keys apart in
logs), never the key. A fast hash is enough because the key is random, not chosen by a person (DECISIONS L-D-24).
(An interceptor rather than a servlet filter: Spring Boot creates filters while it starts the web server, before other
beans, and a filter that needs the database pulls the connection pool and Flyway forward into that moment. Found in
week 1, when the tests' container URL wasn't registered yet at that point.)

**Tenants and system accounts are not created through the API.** Admin scripts in `ops/` run as the database owner:
`new-tenant.sql` creates a tenant, its `FUNDING` account and its first API key; `new-api-key.sql` adds a key (to rotate:
add, switch clients, revoke); `revoke-api-key.sql` revokes one by its prefix. The tests run these scripts as written. `POST /v1/accounts` therefore refuses
`allow_negative: true`. (The plan allowed it for "admin keys", but `api_keys` has no admin flag; keeping system
accounts out of the API is the smaller change and needs no schema change.)

**Admin endpoints** (`/admin/**`) are global, not tenant-scoped, and require `Authorization: Bearer` with the admin
token from the `LEDGER_ADMIN_TOKEN` environment variable (`ledger.admin-token`), compared in constant time. With no
token configured, every admin request is refused. Anything else is `401 UNAUTHENTICATED`, a tenant's header included.

| Method and path | Purpose | `Idempotency-Key` | Success | Step |
|---|---|---|---|---|
| `POST /v1/accounts` | Create a customer account `{currency, external_ref?}` | – (see below) | 201 | week 1 |
| `GET /v1/accounts/{id}` | `{id, external_ref, currency, balance_minor, held_minor, available_minor, version, status, allow_negative}` | – | 200 | week 1 |
| `POST /v1/transfers` | Move money `{from_account_id, to_account_id, amount_minor, currency, description?}` | **required** | 201 | week 1 |
| `GET /v1/transactions/{id}` | Header, entries, and `reversed` (derived) | – | 200 | week 4 |
| `POST /v1/transactions/{id}/reverse` | Compensating transaction | **required** | 201 | week 4 |
| `POST /v1/holds` | Authorize `{account_id, amount_minor, currency, expires_in_seconds}` (60 to 604,800) | **required** | 201 | week 4 |
| `POST /v1/holds/{id}/capture` | `{to_account_id, amount_minor?}`; the amount defaults to the whole hold | **required** | 201 | week 4 |
| `POST /v1/holds/{id}/void` | Release the hold | **required** | 200 | week 4 |
| `POST /v1/webhook-endpoints` | Register `{url}`; the response shows the secret once | – (see below) | 201 | week 5 |
| `GET /v1/webhook-deliveries?status=` | Delivery log, newest 100 first | – | 200 | week 5 |
| `POST /admin/reconcile` | Start a reconciliation run | – | 202 | week 4 |
| `GET /admin/reconciliation-runs/{id}` | Result and exceptions | – | 200 | week 4 |
| `GET /actuator/health`, `/actuator/prometheus` | Operations | – | 200 | P2, W6.1 |

**Holds.** `POST /v1/holds` takes `{account_id, amount_minor, currency, expires_in_seconds}`, all four required;
`expires_in_seconds` is 60 to 604,800 (one minute to seven days), anything else is `400 INVALID_REQUEST`. It answers
`201` with the hold: `{hold_id, status, account_id, amount_minor, currency, expires_at}`, `expires_at` in UTC by the
database clock. `POST /v1/holds/{id}/capture` takes `{to_account_id, amount_minor?}`; without an amount it captures
the whole hold, and more than the hold is `422 AMOUNT_EXCEEDS_HOLD` (stored, because it depends on the hold, not just
the request). It answers `201` with the transaction, shaped like a transfer's plus `hold_id`. `POST /v1/holds/{id}/void` takes no body (an empty JSON object is accepted, any field is a `400`) and
answers `200` with the hold, now `VOIDED`. A void's request hash is over its path, so the same key sent to void a
different hold is a reused key. Every hold request needs an `Idempotency-Key` and gets the same replay, reuse and
in-flight answers as a transfer; a key is one request whatever the endpoint, so a transfer's key can't be reused for a
hold.

**Transactions and reversals.** `GET /v1/transactions/{id}` answers with the header (`transaction_id`, `kind`,
`description`, `hold_id` or `reverses_transaction_id` where they apply, `created_at`), its `entries`, and `reversed`
(with `reversed_by` when true), derived from whether a reversal exists. `POST /v1/transactions/{id}/reverse` takes an
optional body, `{description?}`, and answers `201` with the reversal, shaped like a transfer's answer plus
`reverses_transaction_id`. A second reversal is `409 ALREADY_REVERSED`; reversing a reversal is
`422 NOT_REVERSIBLE`; another tenant's transaction is `404 TRANSACTION_NOT_FOUND`, like a missing one.

**Webhooks.** `POST /v1/webhook-endpoints` takes `{url}`: `http` or `https`, at most 2,048 characters, and every
address its host resolves to must be public (section 7). It answers `201` with `{endpoint_id, url, secret, active,
created_at}`; the `secret` (`whsec_` and 32 random bytes) is the HMAC key for checking signatures, and this answer is
the only place it ever appears. It takes no `Idempotency-Key`: a replay would have to keep the secret in
`idempotency_records` and show it again. Instead a tenant has one endpoint per URL, so a retry gets
`409 WEBHOOK_URL_TAKEN` naming the endpoint that exists (DECISIONS L-D-22). A refused URL is `400 INVALID_REQUEST`
saying why. `GET /v1/webhook-deliveries` lists the tenant's newest 100 deliveries, `?status=PENDING|DELIVERED|DEAD`
narrowing them: `{deliveries: [{delivery_id, endpoint_id, event_id, event_type, status, attempts, next_attempt_at
(while PENDING), last_status_code, last_error, created_at, delivered_at}]}`. Endpoints can't be changed, deactivated
or listed through the API in v1.

**Creating an account takes no `Idempotency-Key`** (changed in week 1; the plan had it optional). It moves no money,
and a key that's optional is a key clients forget. A client that may retry a create sends an `external_ref`, unique per
tenant: the retry gets `409 EXTERNAL_REF_TAKEN` naming the account that already exists, and creates nothing.

**Request validation** happens before any database work, and a failure is a `400` that stores nothing. The body must
be one JSON object with only the endpoint's fields, no key twice; ids and amounts are JSON integers (not `"100"`, not
`100.0`). `amount_minor` is 1 to 10^12 (`INVALID_AMOUNT`); account ids are positive; `currency` is three capital
letters; `description` is at most 500 characters; `Idempotency-Key` is 1 to 255 characters. A body that isn't
`application/json` gets `415`.

**Transaction kind** is derived, not sent: a transfer from a system account to a customer is recorded as `DEPOSIT`,
from a customer to a system account as `WITHDRAWAL`, anything else (including between two system accounts, where no
money enters or leaves) as `TRANSFER`. Captures are `HOLD_CAPTURE` and reversals `REVERSAL`.

**Idempotency semantics**

| Situation | Response |
|---|---|
| First request succeeds | `201` and the body; the `Idempotency-Key` header is echoed |
| Same key, same payload, original finished | The original status and body again, with `Idempotent-Replay: true`. Nothing moves |
| Same key, different payload | `422 IDEMPOTENCY_KEY_REUSED`, not stored |
| Same key while the original is still running | Waits up to `lock_timeout` (2 s), then replays. If the wait times out: `409 REQUEST_IN_PROGRESS` with `Retry-After: 1`, not stored |
| Deterministic business rejection on the first request | For example `422 INSUFFICIENT_FUNDS`. Stored and replayed for that key, even if funds arrive later |
| Transient failure (deadlock, serialization failure, lock timeout on an account, database down) | `503 TRY_AGAIN` with `Retry-After`. Not stored, so a retry gets a real run |
| Missing key on a money-moving POST | `400 MISSING_IDEMPOTENCY_KEY` |

**Request hash:** SHA-256 over `METHOD + " " + path + "\n" + canonical JSON of the body`. Canonical means the parsed
request re-serialised with keys sorted, no whitespace and numbers as plain integers. Unknown fields and numbers sent
as strings are rejected with `400`, so two bodies that mean the same thing always hash the same, and any change in
meaning changes the hash. Headers other than the key do not count.

**Error codes**

| HTTP | `code` | Meaning | Stored for replay? |
|---|---|---|---|
| 400 | `MISSING_IDEMPOTENCY_KEY`, `INVALID_REQUEST`, `INVALID_AMOUNT` | Bad input | no (nothing happened) |
| 401 | `UNAUTHENTICATED` | Missing, unknown or revoked key | no |
| 404 | `ACCOUNT_NOT_FOUND`, `TRANSACTION_NOT_FOUND`, `HOLD_NOT_FOUND` | Also returned for another tenant's id | yes, on money endpoints |
| 404 | `RECONCILIATION_RUN_NOT_FOUND` | Admin: no run with this id | no |
| 409 | `REQUEST_IN_PROGRESS` | Duplicate still in flight after the wait | no |
| 409 | `HOLD_NOT_ACTIVE`, `HOLD_EXPIRED`, `ALREADY_REVERSED` | State conflict | yes |
| 409 | `EXTERNAL_REF_TAKEN` | Account creation: the tenant already has an account with this `external_ref` | no |
| 409 | `WEBHOOK_URL_TAKEN` | Webhook registration: the tenant already has an endpoint with this URL | no |
| 422 | `IDEMPOTENCY_KEY_REUSED` | Same key, different payload | no |
| 422 | `INSUFFICIENT_FUNDS`, `CURRENCY_MISMATCH`, `ACCOUNT_NOT_ACTIVE`, `SAME_ACCOUNT`, `AMOUNT_EXCEEDS_HOLD`, `NOT_REVERSIBLE` | Business rejection | yes |
| 500 | `INTERNAL` | Includes a CHECK violation, which means the code missed a rule the database caught | no |
| 503 | `TRY_AGAIN` | Retries ran out, or the database is unavailable | no |

Example:

```
POST /v1/transfers
Idempotency-Key: 7c9e6679-7425-40de-944b-e07fc1f90ae7
Authorization: Bearer lc_...
{"from_account_id": 2, "to_account_id": 3, "amount_minor": 30000, "currency": "INR", "description": "rent"}

201 Created
{"transaction_id": "b1f7…", "status": "POSTED", "kind": "TRANSFER", "amount_minor": 30000, "currency": "INR",
 "entries": [{"account_id": 2, "account_seq": 41, "amount_minor": -30000, "balance_after_minor": 70000},
             {"account_id": 3, "account_seq": 17, "amount_minor": 30000, "balance_after_minor": 130000}]}
```

## 7. Concurrency plan

**One transfer, PESSIMISTIC strategy**

```
BEGIN                                    READ COMMITTED
SET LOCAL lock_timeout = '2s'            bounds every wait, including the wait on an in-flight duplicate
SET LOCAL statement_timeout = '5s'       second guard
claim_key                                1 row: we own the key. 0 rows: read_key, ROLLBACK, then replay or 422
lock_accounts (ids ascending)            fewer rows than asked for: ACCOUNT_NOT_FOUND (stored)
validate in code                         different accounts, both ACTIVE, currency matches, funds available
                                         a failure is stored with finish_key, then COMMIT
insert_transaction
post_line(-amount), post_line(+amount)   lowest account id first; relative updates; RETURNING balance, version
insert_entry x 2                         account_seq = returned version, balance_after = returned balance
insert_outbox (transaction.posted)
finish_key(201, body)
COMMIT                                   the deferred zero-sum and two-line triggers run here
```

**Rules**

1. **One request is one database transaction**, run through `TransactionTemplate` with an explicit isolation level:
   READ COMMITTED for PESSIMISTIC and OPTIMISTIC, SERIALIZABLE for SERIALIZABLE, REPEATABLE READ READ ONLY for
   reconciliation. No `@Transactional` on the money path, because a retry on the same bean would bypass the proxy.
2. **The key claim is the first statement.** Duplicates queue behind the same primary key. A crash before commit rolls
   the claim back with everything else.
3. **One lock hierarchy everywhere:** idempotency record → accounts in ascending id → hold row → outbox insert. This is
   what stops A→B and B→A from deadlocking, and why a hold flow reads the hold without a lock, locks the accounts,
   and only then updates the hold.
4. **Relative updates only:** `balance_minor = balance_minor + :delta`, never a value computed in Java.
5. **Funds are checked twice.** In code, for a clean `INSUFFICIENT_FUNDS`; by the `accounts_no_overdraft` CHECK, as
   the backstop. A CHECK violation reaching the service is a bug: it becomes a `500`, increments
   `ledger_check_violation_total` and is never stored.
6. **Deterministic rejections are stored; transient failures are not.** Not found, insufficient funds, currency
   mismatch, inactive account, same account and state conflicts are written with `finish_key` and committed.
   Deadlocks, serialization failures, lock timeouts and connection errors roll back and leave no trace.
7. **Retries live outside the transaction.** `RetryPolicy` retries a whole new transaction on SQLSTATE `40001`,
   `40P01`, an optimistic update that matched 0 rows, and `55P03` when it came from a statement *after* the key claim.
   Backoff: full jitter, base 5 ms, cap 200 ms. At most 8 attempts, and no new attempt starts once 3 seconds have
   passed since the first one began; then `503 TRY_AGAIN`. (The budget was added in week 1: a lock timeout already
   costs 2 s, so eight in a row would keep a client waiting over 16 s. With it, a lock timeout gets one retry, about
   4 s in all, and the millisecond-scale failures still get all 8 attempts.) A statement timeout (`57014`) or a
   failed connection is not retried at all: `503 TRY_AGAIN` at once. A `55P03` raised by the key claim itself is
   never retried: a duplicate of this request is still running, so the answer is `409`. Both waits raise the same
   SQLSTATE, so the code converts the claim's timeout where the claim runs, before it can be mistaken for the other.
8. **A failed statement ends the transaction.** After any error PostgreSQL refuses every further command (`25P02`)
   until rollback, so nothing can be stored after it. A refusal that must be stored is detected without an error:
   a row count, `RETURNING`, or `ON CONFLICT DO NOTHING` (`claim_key`, `reversal_insert_tx`, the conditional hold
   updates).
9. **Deadlines use the database clock:** `clock_timestamp()`, not `now()` (the transaction's start time, which goes
   stale while it waits for locks) and not the app server's clock.
10. **Small pool, short waits.** Hikari `maximum-pool-size` 16 and `connection-timeout` 2 s. A blocked duplicate holds
    a connection while it waits, so more connections would only queue more waiting.

**The three strategies, and the control**

| Strategy | Isolation | Read | Write | A conflict shows up as | Retried on |
|---|---|---|---|---|---|
| PESSIMISTIC | READ COMMITTED | `lock_accounts` (`FOR UPDATE`, ascending) | `post_line` | Waiting | A deadlock, which would mean a broken lock order |
| OPTIMISTIC | READ COMMITTED | `read_accounts`, no lock | `post_line_optimistic`: `version = :expected`, `status = 'ACTIVE'`, funds guard | 0 rows updated | Every 0-row result |
| SERIALIZABLE | SERIALIZABLE | `read_accounts`, no lock | `post_line` | `40001` at a write or at commit | Every `40001` and `40P01` |
| NAIVE (tests only) | READ COMMITTED | Plain read | Absolute balance computed in Java | A silent lost update | Never. It exists to fail |

All three also retry a lock timeout on an account (`55P03`): an update waits for a row that another transaction
is writing, whatever the strategy.

The strategy is chosen with `ledger.strategy` (one per running app; Compose sets `LEDGER_STRATEGY`). The tests run
every posting test against all three. In the code, `AbstractPostingStrategy` holds the one flow (claim, read, check,
post, store the answer), and each strategy supplies three steps: its transaction (isolation level), `loadAccounts`
and `applyLine`.

Found in week 2, by removing the OPTIMISTIC update's `version = :expected` condition on purpose: the money stays right
without it, because the update is relative and still re-checks `status` and funds itself. Only the attempt count
showed the difference. What the version condition adds is protection for every other rule the code checked on the
read (and for any rule added later), so it stays.

Also found in week 2: running the SERIALIZABLE strategy at REPEATABLE READ instead changes nothing any test can see.
Every row a transfer decides on (the two accounts, the key) is also a row it writes, and REPEATABLE READ already
aborts the second of two transactions that update the same row. SERIALIZABLE would differ for a rule that reads rows
it doesn't write, such as a daily limit computed from today's entries: two transfers could each pass that check and
together break it (write skew). The strategy stays SERIALIZABLE, which keeps it correct if such a rule is added.

Found in week 3, from the randomized suite: SERIALIZABLE had a serialization failure for about every request even on
uniform traffic over 200 accounts, where conflicts should be rare. The likely cause is the query plan, not the
strategy. In a fresh database with 200 accounts, PostgreSQL reads the two accounts with a sequential scan, and under
SERIALIZABLE that read took a predicate lock on the whole table (`pg_locks` showed a `relation`-level `SIReadLock` on
`accounts`). Then every transfer has "read" every account, and any two running at once conflict. PostgreSQL's
documentation on serializable isolation describes this: a sequential scan always needs a relation-level predicate
lock. With many accounts the planner uses the primary-key index, and the locks are per row. Money is right either
way; what changes is how many requests end in `503`.

Decided in week 6 (W6.2), by measuring: leave the plans alone and benchmark with 1,000 accounts per run. Four sandbox
probes, 30 s of uniform SERIALIZABLE traffic each from a fresh database: with 200 accounts the predicate locks
included whole-table ones on `accounts`, and 68 transfers a second were posted with 1,368 `503`s; with sequential
scans switched off for the app's role, 255 a second and 126 `503`s. With 1,000 accounts the planner already chose the
indexes (only page and row locks in `pg_locks`): 341 a second and 22 `503`s, or 383 and none with sequential scans
off. Forcing the planner (`enable_seqscan = off`, or the cost settings PostgreSQL's documentation suggests) would tune
a small test table, not the system: a real accounts table is never small enough for a sequential scan. The README
says how much a tiny table changes SERIALIZABLE's results (DECISIONS L-D-17).

Under SERIALIZABLE, a duplicate that overlaps the original makes `ON CONFLICT DO NOTHING` raise `40001`
instead of returning 0 rows, so the retry's fresh snapshot is what turns it into a replay.

**Holds.** Every hold request runs the way a transfer does: one READ COMMITTED transaction per attempt, the key
claimed first and the answer stored with it, retried on the same transient errors. In the code, `KeySteps` holds those
shared steps (bound the waits, claim, replay or refuse, store the answer); `AbstractPostingStrategy` uses them for
transfers, and `KeyedRequests` wraps them, with the retry loop, for holds and reversals. Holds and reversals always
lock their rows, whatever `ledger.strategy` says: the setting chooses how transfers handle concurrency, which is what
the benchmark compares, and row locks keep the rarer requests simple. They still work next to any strategy. A capture
or reversal bumps `version` like any posting, so OPTIMISTIC sees it. Authorizing a hold raises `held_minor` and leaves
`version` alone (version is the entry sequence), so OPTIMISTIC's version check passes and its funds guard is what
refuses an update that a new hold made unaffordable (found in week 2, tested in week 4). SERIALIZABLE gets `40001`
from the changed row, and PESSIMISTIC waits for the lock.

Authorize locks the account, checks available funds, raises `held_minor` and inserts the hold. Capture
reads the hold without a lock to learn its account, locks both accounts in ascending order, then flips the hold with
`UPDATE … WHERE status = 'ACTIVE' AND expires_at > clock_timestamp()`. One statement then releases the whole hold and
debits the captured amount, so the CHECK never sees a half-way state; a partial capture returns the rest to available
funds. Void and the expiry sweeper flip the hold the same way and release it. Capture needs both accounts `ACTIVE`;
void and expiry always work, because releasing a hold moves no money. Every rule that can refuse a capture is checked
on the locked rows before the flip, because a refusal commits (it's stored with the key) and must find nothing
written. When the flip updates nothing, the hold is read again under the account lock to say why: already resolved
(`409 HOLD_NOT_ACTIVE`) or past its deadline (`409 HOLD_EXPIRED`). Every path that ends a hold locks its account
first, so that second read can't be overtaken.

**The expiry sweeper** (`ExpirySweeper`, run by `ExpirySweepSchedule` every `ledger.holds.sweep-interval`, default 5 s,
each pass starting that long after the last one ended) reads up to `ledger.holds.sweep-batch` (100) ACTIVE holds past
their deadline, oldest first, without locking them: locking hold rows there would lock a hold before its account.
Each one then gets its own transaction that does what a void does, with the deadline in the flip
(`expires_at <= clock_timestamp()`). A hold that fails (its account stays locked past `lock_timeout`) is logged and
left for the next pass. Every running app sweeps; two sweepers on one hold are as safe as a capture racing a void.
The sweeper is not needed for correctness: capture refuses a hold past its deadline by itself, so a late sweep only
delays the release. `ledger.holds.sweep=false` switches the schedule off, which the tests do.

**Reversals.** A new `REVERSAL` transaction whose entries negate the original's, on the same accounts, run through
`KeyedRequests` with row locks like a hold. `ReversalService.reverse` finds the original and its lines without a lock,
locks its accounts lowest id first, then asks whether a reversal already exists. That read is final: every reversal
of this original locks these same accounts, so none can be running. It comes before the funds rule on purpose, so a
second reversal says `409 ALREADY_REVERSED` even when the money has since been spent. Then the rules (accounts
ACTIVE, every customer debited can pay), and only then the header, with
`ON CONFLICT (reverses_transaction_id) DO NOTHING RETURNING id`: the unique constraint has the last word, and no row
back is answered `ALREADY_REVERSED` too, without an error that would abort the transaction before the answer could be
stored. A reversal can fail with `INSUFFICIENT_FUNDS` if the receiver has already spent the money; the README states
that as a business rule. A reversal is never reversed; a capture can be, and its hold stays `CAPTURED`.

**Events.** The outbox row is inserted in the same transaction as the posting, so both exist or neither does.
`OutboxPublisher` sends them on. Every running app has one, but only the instance holding a session-level advisory
lock (`pg_try_advisory_lock`) sends, and it keeps a database connection of its own, outside the pool, because the lock
belongs to the connection (DECISIONS L-D-9). One batch is one transaction on that connection: claim up to 100
unpublished rows in id order with `FOR UPDATE SKIP LOCKED`, hand them to the sink, which returns only once every event
is acknowledged, mark them published, commit. A crash between the acknowledgement and the commit sends them again:
delivery is at-least-once, and consumers skip copies by `event_id`. A failed round marks nothing, and the next one
waits, doubling from the poll interval (500 ms) up to 30 s. The publisher's session sets `idle_session_timeout` to 60 s,
so a leader that the network cut off (rather than one that crashed, whose socket the OS closes) loses the lock within a
minute. The message is a JSON envelope built from the row: `event_id`, `event_type`, `tenant_id`, `aggregate_type`,
`aggregate_id`, `created_at` and the stored `payload`. The sink is chosen with `ledger.events.sink`. `kafka`, the
default, is `KafkaEventSink`: the plain Kafka client, one record per event on the topic `ledger.events` (3 partitions,
created by the sink before its first send), key = the aggregate's id (the transaction or hold), value = the envelope.
The producer uses `acks=all` and `enable.idempotence=true` with `linger.ms=5`, and every wait is bounded, so a batch
Kafka can't take fails within 10 s. A failed send throws the producer away and the next round makes a new one, so an
unreachable broker or an unresolvable name costs one warning per round, not a client retrying in the background. `log`
writes each event to the app's log instead, for running without a broker. With Kafka down, the outbox fills and
postings carry on; when it's back, the backlog drains in id order.

The publisher claims by `published_at IS NULL`, never from a remembered "last id sent": ids are handed out when a row
is inserted, not when it commits, so a row with a smaller id can commit later than a bigger one, and a cursor would
skip it for good. Order: an account's postings hold its row locked from before their outbox insert until commit, so
one account's events are claimed, and sent, in its `account_seq` order. Kafka keeps order only within a partition, and
the key is the aggregate's id, so consumers are promised order per transaction (or per hold); one that needs an
account's order uses `account_seq`.

**Webhooks.** `WebhookConsumer` reads the events topic as the consumer group `ledgercore-webhooks`, with automatic
offset commits off. For each batch, `EventIntake` runs one database transaction: per event,
`INSERT INTO processed_events ... ON CONFLICT DO NOTHING`, and only if that inserted a row, one `webhook_deliveries`
row per active endpoint of the event's tenant (with `ON CONFLICT (endpoint_id, event_id) DO NOTHING` as a second
guard). Then, and only then, the consumer commits the batch's Kafka offsets. A crash between the two commits makes
Kafka send the batch again, and `processed_events` turns every copy into nothing; the other order could lose events.
A failed poll closes the consumer, and the next one starts from the last committed offsets. An endpoint registered
after an event was consumed doesn't get that event.

`DeliveryDispatcher` runs every second. It never holds a database transaction during an HTTP call: one statement claims
up to 10 due deliveries (`FOR UPDATE SKIP LOCKED`) and moves their `next_attempt_at` 30 s ahead as a lease; the calls
run in parallel on virtual threads, outside any transaction, each bounded by 10 s; one statement per delivery records
the result, and only if `attempts` is still what the claim saw, so a result that comes back after its lease ran out
and another dispatcher already counted an attempt changes nothing (DECISIONS L-D-23). A dispatcher that dies mid-call
leaves the delivery to be tried again when the lease runs out: at-least-once, which receivers absorb by
`X-Ledger-Event-Id`. Each POST carries the event's JSON envelope as its body,
`X-Ledger-Signature: t=<unix>,v1=<hex HMAC-SHA256(secret, t + "." + body)>` (receivers compare in constant time and
refuse timestamps older than 5 minutes) and `X-Ledger-Event-Id`. A `2xx` makes the delivery `DELIVERED`; anything else
(another status, a timeout, a refused connection) is a failed attempt, retried after 1 s, 5 s, 30 s, 2 min, 10 min,
1 h, 6 h, then every 6 h, until the 10th failure marks it `DEAD`.

URLs (`WebhookUrls`) must be `http` or `https` with no user name or password, and every address the host resolves to
must be public: loopback, private, link-local (the cloud metadata address included), shared (100.64/10), any-local,
multicast and IPv6 unique-local addresses are refused, and IPv4 inside IPv6 is judged as IPv4. The check runs at
registration and again before every attempt, because what a name resolves to can change. What it doesn't close: the
HTTP client resolves the name once more when it connects, so a name that switches to a private address in between
(DNS rebinding) gets through; production would pin the connection to the checked address or send deliveries through
an egress proxy that refuses private addresses. Redirects are not followed, and response bodies are read and thrown
away, never kept. `ledger.webhooks.allow-loopback=true` lets URLs point at 127.0.0.1, for the tests' receiver only.

**Reconciliation** (`ReconciliationJob`) records a run as RUNNING, then runs every check (`ReconciliationChecks`) in
one `REPEATABLE READ READ ONLY` transaction, so they all describe one moment and a posting that commits halfway
through cannot show up as fake drift. It checks that the journal sums to zero per currency, balance against journal,
held against active holds, sequence gaps, `version` against the last sequence, the `balance_after` chain and missing
outbox events. A second transaction stores one exception row per finding and ends the run `CLEAN` or `DRIFT_FOUND`;
a run that can't finish ends `FAILED`. It never corrects anything: drift means something unexplained happened, and a
correction goes through the journal. `POST /admin/reconcile` starts a run on a background thread (runs queue, one at a
time) and answers `202` with its id; `GET /admin/reconciliation-runs/{id}` gives the status, counts and up to 1,000
findings, `?account_id=` narrowing them to one account. A run covers every tenant. V1 had no exception kind for an
unbalanced journal, so `V3__journal_unbalanced_exception.sql` adds `JOURNAL_UNBALANCED` (DECISIONS L-D-21).

## 8. Test plan

Fast to slow. Everything except the crash test, the large invariant run and the benchmark runs on CI at every push.

**Conventions.** Tests run against a real PostgreSQL 16 started by Testcontainers (never H2: its locking and
isolation differ, so tests would pass that production would fail). One tenant per test, so tests never truncate the
journal, which the triggers forbid anyway. Balances are created by real postings from the tenant's `FUNDING`
account, never by setting `balance_minor`. Once `V2__roles.sql` exists, the service under test connects as
`ledger_app` and fixtures connect as the owner, so a missing grant fails a test instead of production.

1. **Unit tests, no Docker.** `RequestHasher` (key order and whitespace do not change the hash, a changed amount
   does, unknown fields rejected); amount validation (0, negative, 10^12 + 1, `Long.MAX_VALUE`, same account, bad
   currency); `RetryPolicy` (which errors are retried, backoff stays under the cap, stops at the limit, never retries
   a business error or a `55P03` from the key claim); `Signer` (a known HMAC vector, timestamp tolerance); the webhook
   backoff schedule.
2. **Schema tests (P5).** The eleven from the plan: a balanced transaction commits; an unbalanced one fails at
   commit; `UPDATE`, `DELETE` and `TRUNCATE` on `entries` fail; a cross-currency entry fails; an overdraft fails;
   `held > balance` fails; a one-line transaction fails at commit; a zero amount fails; two lines for one account in
   one transaction fail. Plus three: `ledger_app` cannot change the journal even with the triggers off; a second
   capture of one hold fails on `UNIQUE (hold_id)`; a second reversal gets no row back from `reversal_insert_tx`.
3. **Posting tests, run for each of the three strategies.** Happy path; insufficient funds stored and replayed;
   replay returns the original status and body; a reused key with a different payload is `422` and posts nothing; a
   transient failure is not stored; the two `lock_timeout` paths (a held key gives `409` after about 2 s and stores
   nothing; a held account lock is retried, ends in `503`, stores nothing, and the same key works once the lock is
   gone).
4. **Targeted concurrency tests.** Simultaneous duplicates (16 threads through a barrier with one key, 100 rounds);
   ping-pong (8 threads, half A→B and half B→A, zero deadlocks for PESSIMISTIC); single-account contention (balance
   1,000, 50 threads each debit 100: exactly 10 succeed, 40 get `INSUFFICIENT_FUNDS`, no database errors); hold race
   (capture, void and expiry together, 150 rounds, at most one winner).
5. **Randomized invariant suite.** 200 accounts, 24 threads, 10,000 operations on CI (200,000 in the nightly job),
   15% exact duplicates and 3% same key with a different payload, under uniform and hot-account traffic, plus a
   scarce-funds profile. The seed is printed so a failure can be replayed. Afterwards `InvariantChecker` reads one
   `REPEATABLE READ READ ONLY` snapshot and asserts every invariant in section 4, and asserts on outcomes: only
   `POSTED`, `REPLAY`, `MISMATCH`, `INSUFFICIENT_FUNDS`, `SAME_ACCOUNT`, `TRY_AGAIN` and `REQUEST_IN_PROGRESS` may
   appear. (The last one isn't in the plan's list, but it is a documented answer: a copy that waits longer than the
   lock timeout for its original gets `409`, stores nothing, and retries later.) Any database error, including a
   CHECK violation, fails the run. So does any key whose answers disagree, and any deadlock. Each test request carries its key in `transactions.description`, so a
   key that posted twice is found directly.
6. **Mutants**, in `src/test` only. Each must fail the suite, for the predicted reason:

   | Mutant | What it breaks | What should catch it |
   |---|---|---|
   | `NaiveStrategy` | Lost updates | Balance, chain and conservation checks |
   | `NoLockStrategy` | The funds check races | Only the outcome assertion (`CHECK_VIOLATION`), and only with scarce funds |
   | `UnorderedLockStrategy` | Deadlocks | The zero-deadlock assertion, in the ping-pong test and in the suite's hot-account runs |
   | `NoIdempotencyStrategy` | Double charge on retry | Only the duplicate-posting check: conservation of money cannot see a double charge |
   | `NoOutboxStrategy` | Missing events | `recon_outbox` |

7. **Crash test** (`chaos/CrashTest`, outside the JVM under test, against the Compose stack with Kafka; skipped unless
   `-Dchaos=true`; the nightly workflow runs it). A tenant from `ops/new-tenant.sql` and 20 funded customers; 16
   clients send transfers with unique keys (also written into the description, so the journal can be searched by
   key); the app's container is killed with `SIGKILL` 4 times at random moments and started again; then every request
   whose answer was lost (no answer, 503, 409 in flight) is sent again with its key and body until it gets a definite
   one. Afterwards: every request has a definite answer; every 201 is exactly the one transaction it names and every
   refusal posted nothing; no transfer exists that no client sent; the customer total is unchanged and nobody is below
   zero; reconciliation over the whole ledger is CLEAN; and once Kafka has caught up, every event of the tenant is
   published and recorded by the webhook consumer exactly once.

## 9. Open questions

- **How long to keep idempotency records.** v1 keeps them forever. `SCALING.md` covers monthly partitions and a
  retention window, and what a window means for a client that retries very late.
- **Holding a database transaction open while waiting for the Kafka ack.** Accepted at this scale; the alternative
  (mark rows in flight, publish outside the transaction, mark published afterwards) is a `SCALING.md` item.
- **Replay status.** Replays return the original status, as Stripe-style APIs do. Always returning `200` would be a
  one-line change; recorded as a decision either way.
