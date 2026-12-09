// load/k6/lib.js: what the three scenarios share. Each run:
//   setup     creates ACCOUNTS customer accounts, funds each from the tenant's FUNDING account, waits for the outbox to
//             drain (so one run's events aren't published during the next), and reads the app's counters
//   the load  VUS virtual users for SECONDS seconds, each sending requests one after another, as fast as answers come
//   teardown  reads the counters again (retries by reason, from /actuator/prometheus), and runs a reconciliation:
//             any finding is a wrong outcome
//   summary   a few lines for a person, then a COLUMNS and a RESULT line for load/bench.sh
//
// Settings come from the environment: BASE_URL, API_KEY and FUNDING_ACCOUNT (printed by ops/new-tenant.sql),
// ADMIN_TOKEN, ACCOUNTS, VUS, SECONDS (per run), RUN_LABEL.
import http from 'k6/http';
import { fail, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';

export const BASE = __ENV.BASE_URL || 'http://app:8080';
const API_KEY = __ENV.API_KEY || fail('API_KEY is required: the key ops/new-tenant.sql printed');
const FUNDING = Number(__ENV.FUNDING_ACCOUNT || fail('FUNDING_ACCOUNT is required: the id ops/new-tenant.sql printed'));
const ADMIN = { Authorization: `Bearer ${__ENV.ADMIN_TOKEN || 'dev-admin-token'}` };
const AUTH = { Authorization: `Bearer ${API_KEY}`, 'Content-Type': 'application/json' };
export const ACCOUNTS = Number(__ENV.ACCOUNTS || 1000);
export const VUS = Number(__ENV.VUS || 32);
export const SECONDS = Number(__ENV.SECONDS || 60);
const FUNDS = 10000000;   // each account starts with 1,00,000.00 rupees, and transfers are at most 10.00: refusals are rare

// Request keys only have to be unique per tenant: the VU's number, its iteration and this VU's start time do that.
const STARTED = Date.now();
export function newKey() {
  return `bench-${STARTED}-${__VU}-${__ITER}`;
}

export function scenarioOptions(scenario) {
  return {
    scenarios: {
      [scenario]: { executor: 'constant-vus', vus: VUS, duration: `${SECONDS}s`, gracefulStop: '10s' },
    },
    setupTimeout: '10m',
    teardownTimeout: '10m',
    summaryTrendStats: ['med', 'p(99)', 'max', 'count'],
    discardResponseBodies: false,
  };
}

// ---- what each request ended as ----
const posted = new Counter('posted');           // 201, a new posting
const refused = new Counter('refused');         // 422, a business refusal (insufficient funds): a right answer
const tryAgain = new Counter('try_again');      // 503: retries ran out
const replayed = new Counter('replayed');       // a stored answer returned again (duplicates scenario)
export const wrong = new Counter('wrong');      // anything else: a 500, an unexpected status, a replay that differs
const latency = new Trend('transfer_ms', true); // every transfer request, whatever its answer
// ---- filled by teardown, from the app's own counters and a reconciliation run ----
const retries = {
  serialization: new Counter('serialization_failures'),
  optimistic: new Counter('optimistic_conflicts'),
  lockTimeout: new Counter('lock_timeouts'),
  deadlock: new Counter('deadlocks'),
  exhausted: new Counter('retry_exhausted'),
};
const findings = new Counter('reconciliation_findings');

/** An amount between 0.01 and 10.00 rupees. */
export function randomAmount() {
  return 1 + Math.floor(Math.random() * 1000);
}

/** One transfer. Returns the response, and records its time. */
export function transfer(from, to, key, amount = randomAmount()) {
  const res = http.post(`${BASE}/v1/transfers`,
    JSON.stringify({ from_account_id: from, to_account_id: to, amount_minor: amount, currency: 'INR' }),
    { headers: Object.assign({ 'Idempotency-Key': key }, AUTH), tags: { name: 'transfer' },
      responseCallback: http.expectedStatuses(201, 422, 503) });
  latency.add(res.timings.duration);
  return res;
}

/** Counts a first answer (not a replay). */
export function countFirst(res) {
  if (res.status === 201) {
    posted.add(1);
  } else if (res.status === 422 && res.body && res.body.includes('INSUFFICIENT_FUNDS')) {
    refused.add(1);
  } else if (res.status === 503) {
    tryAgain.add(1);
  } else {
    wrong.add(1);
    console.error(`unexpected answer ${res.status}: ${String(res.body).slice(0, 200)}`);
  }
}

/**
 * Counts a repeat of a key: right if it repeats the stored answer, with Idempotent-Replay: true. The body is compared
 * as JSON, not as text: it comes back from a jsonb column, which keeps the content but not the spacing or key order.
 */
export function countRepeat(first, again) {
  const stored = first.status === 201 || first.status === 422;
  if (!stored) {
    countFirst(again);   // a 503 stores nothing, so the repeat is a fresh request
    return;
  }
  if (again.status === first.status && sameJson(again.body, first.body)
      && again.headers['Idempotent-Replay'] === 'true') {
    replayed.add(1);
  } else {
    wrong.add(1);
    console.error(`replay differs: first ${first.status}, again ${again.status} ${String(again.body).slice(0, 200)}`);
  }
}

function sameJson(a, b) {
  try {
    return canonical(JSON.parse(a)) === canonical(JSON.parse(b));
  } catch (e) {
    return false;
  }
}

/** JSON text with every object's keys sorted, so two equal values give the same text. */
function canonical(value) {
  if (Array.isArray(value)) return '[' + value.map(canonical).join(',') + ']';
  if (value !== null && typeof value === 'object') {
    return '{' + Object.keys(value).sort().map((k) => JSON.stringify(k) + ':' + canonical(value[k])).join(',') + '}';
  }
  return JSON.stringify(value);
}

export function setupLedger() {
  const accounts = [];
  for (let start = 0; start < ACCOUNTS; start += 50) {
    const batch = [];
    for (let i = start; i < Math.min(start + 50, ACCOUNTS); i++) {
      batch.push(['POST', `${BASE}/v1/accounts`, JSON.stringify({ currency: 'INR' }), { headers: AUTH }]);
    }
    for (const res of http.batch(batch)) {
      if (res.status !== 201) fail(`creating an account answered ${res.status}: ${res.body}`);
      accounts.push(res.json('id'));
    }
  }
  // Every deposit debits the one FUNDING account, which under OPTIMISTIC and SERIALIZABLE means conflicts and some
  // 503s. A 503 stores nothing, so sending the same request again with the same key is safe: that's the API's promise.
  for (let start = 0; start < accounts.length; start += 10) {
    let pending = accounts.slice(start, start + 10).map((id, i) => ['POST', `${BASE}/v1/transfers`,
      JSON.stringify({ from_account_id: FUNDING, to_account_id: id, amount_minor: FUNDS, currency: 'INR' }),
      { headers: Object.assign({ 'Idempotency-Key': `fund-${STARTED}-${start + i}` }, AUTH) }]);
    for (let attempt = 1; pending.length > 0; attempt++) {
      const answers = http.batch(pending);
      const again = pending.filter((request, i) => answers[i].status === 503);
      answers.forEach((res) => {
        if (res.status !== 201 && res.status !== 503) fail(`funding an account answered ${res.status}: ${res.body}`);
      });
      if (again.length > 0 && attempt === 20) fail('funding kept answering 503 after 20 tries');
      pending = again;
    }
  }
  waitForOutbox();
  const before = scrape();
  return { accounts, before, strategy: before.strategy };
}

export function teardownLedger(data) {
  const after = scrape();
  const delta = (name) => (after[name] || 0) - (data.before[name] || 0);
  retries.serialization.add(delta('ledger_serialization_failures_total{request="transfer"}'));
  retries.optimistic.add(delta('ledger_optimistic_conflicts_total{request="transfer"}'));
  retries.lockTimeout.add(delta('ledger_lock_timeout_total{stage="account"}'));
  retries.deadlock.add(delta('ledger_deadlocks_total{request="transfer"}'));
  retries.exhausted.add(delta('ledger_retry_exhausted_total{request="transfer"}'));
  findings.add(reconcile());
}

/** The ledger_* counters and gauges, keyed by name and labels without the strategy label; plus the strategy. */
function scrape() {
  const res = http.get(`${BASE}/actuator/prometheus`);
  if (res.status !== 200) fail(`/actuator/prometheus answered ${res.status}`);
  const values = {};
  for (const line of res.body.split('\n')) {
    if (!line.startsWith('ledger_')) continue;
    const strategy = line.match(/strategy="([A-Z]+)"/);
    if (strategy) values.strategy = strategy[1];
    const name = line.slice(0, line.lastIndexOf(' ')).replace(/,?strategy="[A-Z]+"/, '').replace('{,', '{')
      .replace('{}', '');
    values[name] = Number(line.slice(line.lastIndexOf(' ') + 1));
  }
  return values;
}

/** Waits (up to two minutes) until every outbox event has been published. Without Kafka it just stops waiting. */
function waitForOutbox() {
  for (let i = 0; i < 120; i++) {
    if (!(scrape()['ledger_outbox_unpublished'] > 0)) return;
    sleep(1);
  }
  console.warn('the outbox still has events waiting after 2 minutes; going on anyway');
}

/** Runs a reconciliation over the whole ledger and returns how many findings it had. */
function reconcile() {
  const started = http.post(`${BASE}/admin/reconcile`, null, { headers: ADMIN });
  if (started.status !== 202) fail(`/admin/reconcile answered ${started.status}: ${started.body}`);
  const id = started.json('run_id');
  for (let i = 0; i < 600; i++) {
    const run = http.get(`${BASE}/admin/reconciliation-runs/${id}`, { headers: ADMIN });
    const status = run.json('status');
    if (status === 'CLEAN') return 0;
    if (status === 'DRIFT_FOUND') return run.json('exceptions_found');
    if (status === 'FAILED') fail(`reconciliation run ${id} failed`);
    sleep(1);
  }
  fail(`reconciliation run ${id} didn't finish in 10 minutes`);
}

export const RESULT_COLUMNS = 'strategy,shape,vus,seconds,accounts,label,posted,posted_per_s,refused,try_again,replayed,'
  + 'wrong,p50_ms,p99_ms,serialization_failures,optimistic_conflicts,lock_timeouts,deadlocks,retry_exhausted,'
  + 'reconciliation_findings';

/** A short summary for a person, and the RESULT line load/bench.sh collects. */
export function summary(shape, data) {
  const count = (name) => (data.metrics[name] ? data.metrics[name].values.count : 0);
  const trend = data.metrics.transfer_ms ? data.metrics.transfer_ms.values : {};
  const strategy = data.setup_data && data.setup_data.strategy ? data.setup_data.strategy : 'unknown';
  const row = {
    strategy, shape, vus: VUS, seconds: SECONDS, accounts: ACCOUNTS, label: __ENV.RUN_LABEL || 'run',
    posted: count('posted'), posted_per_s: (count('posted') / SECONDS).toFixed(1), refused: count('refused'),
    try_again: count('try_again'), replayed: count('replayed'), wrong: count('wrong'),
    p50_ms: (trend.med || 0).toFixed(1), p99_ms: (trend['p(99)'] || 0).toFixed(1),
    serialization_failures: count('serialization_failures'), optimistic_conflicts: count('optimistic_conflicts'),
    lock_timeouts: count('lock_timeouts'), deadlocks: count('deadlocks'), retry_exhausted: count('retry_exhausted'),
    reconciliation_findings: count('reconciliation_findings'),
  };
  const lines = [
    `${strategy} ${shape}: ${VUS} VUs for ${SECONDS} s over ${ACCOUNTS} accounts (${row.label})`,
    `  posted ${row.posted} (${row.posted_per_s}/s), refused ${row.refused}, 503 ${row.try_again}, `
      + `replayed ${row.replayed}, wrong ${row.wrong}`,
    `  transfer latency: p50 ${row.p50_ms} ms, p99 ${row.p99_ms} ms`,
    `  failed attempts: serialization ${row.serialization_failures}, optimistic ${row.optimistic_conflicts}, `
      + `lock timeouts ${row.lock_timeouts}, deadlocks ${row.deadlocks}; gave up ${row.retry_exhausted}`,
    `  reconciliation findings afterwards: ${row.reconciliation_findings}`,
    'COLUMNS,' + RESULT_COLUMNS,
    'RESULT,' + RESULT_COLUMNS.split(',').map((c) => row[c]).join(','),
  ];
  return { stdout: lines.join('\n') + '\n' };
}
