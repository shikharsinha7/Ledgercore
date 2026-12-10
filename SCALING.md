# Scaling notes

What LedgerCore handles today, what would break first with ten and a hundred times the load, and what I'd change.
Lines marked **measured** come from a run with its date and machine. Everything else is reasoning: where I'd expect
the limit to be, and what I'd measure to find out.

## Handles today

**Measured** on my laptop, 9 Dec 2026 (i7-1260P, 16 GB, WSL2; the app and PostgreSQL limited to 2 CPUs each; the load
generator on the same machine; full table and raw output in the README's Benchmarks section):

- About 810 transfers a second with row locks on uniform traffic, p99 93 ms; 730 with optimistic version checks, 660
  with SERIALIZABLE.
- With half the traffic on one account: about 390 a second with row locks, every request answered; 230 and 210 with
  the other two, and about a fifth of their requests ending in `503` after their retries ran out.
- No wrong answer in 36 runs: 1,003,552 postings, 570,456 repeated keys answered with the stored answer, and a clean
  reconciliation of the whole ledger after every run.

**Measured** in the build sandbox (row sizes don't depend on the machine): a posting writes about 2.8 KB, indexes
included. Its outbox event is about 1,360 bytes, its idempotency record 770, its two entries 520, its transaction
160. So a million postings is about 2.8 GB.

## At 10x: what breaks first, and what I'd change

1. **Hot accounts.** One row can only be changed by one transaction at a time. The benchmark's hot account halved
   throughput even with row locks (813 to 393 a second), and real ledgers have accounts like that: the fee account,
   the funding account, a big merchant. At ten times the traffic they become the whole system's limit.
   *Change:* split each hot account into N sub-accounts, post to one picked at random, and sum them for the balance.
   Overdraft checks then need care: a sub-account can run dry while the total has money, so refusals need a rule
   (try another sub-account, or keep hot accounts allowed to go negative, as funding and fee accounts already are).

2. **The outbox table grows forever.** Published events are never deleted, and at about 1.4 KB each they're half of
   what a posting writes. *Change:* delete or archive published rows after a few days, or partition the table by day
   and drop old partitions. Beyond that, read events from PostgreSQL's write-ahead log with change data capture
   (Debezium, for example) instead of polling.

3. **Connections.** Each app instance keeps 16 connections, and several instances would pass PostgreSQL's 100.
   *Change:* PgBouncer in transaction-pooling mode. Two things need care: the outbox publisher's advisory lock is held
   by a session, so the publisher must keep its own direct connection to PostgreSQL (it already has a connection of its
   own, outside the pool); and the driver's server-side prepared statements need the pooler's support for them, or
   have to be turned off.

4. **Reconciliation reads the whole journal.** It runs in one snapshot over every entry, so it gets slower as history
   grows. *Change:* make it incremental: remember the last entry checked per account, and check only what came after
   (the per-account sequence and the `balance_after` chain make that possible).

5. **The outbox publisher holds a transaction open while Kafka answers.** Fine for one publisher and short batches.
   *Change:* mark a batch as in flight, publish outside the transaction, then mark it published, so a slow broker
   doesn't hold locks in PostgreSQL.

What I'd measure first: the benchmark at 64 and 128 clients, with the dashboard open, to see whether PostgreSQL's CPU,
the connection pool (`hikaricp_connections_pending`) or commit latency gives out first.

## At 100x: what breaks first, and what I'd change

1. **One PostgreSQL primary.** Every posting is a write and a commit on one machine. *Change:* partition the ledger
   by tenant (each tenant's accounts on one shard), so a transfer inside a tenant stays one transaction. A transfer
   between shards can't be one transaction any more: it becomes a saga through clearing accounts (debit the sender
   into an outgoing clearing account on one shard, credit the receiver from an incoming one on the other, each step
   with its own idempotency key), and reconciliation gains a job: the clearing accounts must net to zero. Two-phase
   commit would keep it atomic, but a coordinator that dies mid-commit leaves locks held until someone resolves it.

2. **Idempotency keys must live with the money.** The key and the posting are one transaction today; with shards, the
   key has to be routed to the same shard as the accounts it touches, which means routing by tenant before the claim.

3. **Reads.** Balances and statements could go to read replicas, with the catch that a replica can be a moment behind:
   a client that just made a transfer should read its own write from the primary.

4. **Kafka.** One broker becomes three or more, with a replication factor of 3 and `min.insync.replicas=2`, so an
   acknowledged event survives a broker's loss; more partitions, keyed as now by aggregate id, so order per transaction
   holds.

5. **Webhooks.** A slow tenant endpoint shouldn't delay everyone else's deliveries. *Change:* a delivery worker pool
   with a concurrency limit per endpoint, and deliveries sent through an egress proxy (which also closes the DNS
   rebinding gap in the README's limitations).

6. **Idempotency records,** at 770 bytes each: monthly partitions, dropped after the retry window (DECISIONS L-D-14).

## What I deliberately did not build, and why

- **Sharding, multiple regions, read replicas.** One PostgreSQL makes every rule above a single transaction, which is
  the point of the project. The sections above say what each would cost.
- **Currency conversion.** Entries carry a currency and a transfer must be in one; converting needs rates, rounding
  rules and a holding account per currency pair.
- **The hybrid strategy** (optimistic, then locks after repeated conflicts): the benchmark shows why it would help
  OPTIMISTIC on hot accounts, and also that row locks already win both kinds of traffic (DECISIONS L-D-15).
- **A test that kills PostgreSQL itself mid-load.** Its behaviour is PostgreSQL's write-ahead log; the crash test
  kills the app.
- **Regulatory reporting, user accounts, a UI.** Out of scope: this is the ledger underneath them.
