// Hot-account traffic: half the transfers involve one account (the first), as sender or receiver; the rest are
// uniform. Every strategy has to queue or retry on that one row.
//   docker compose run --rm -e API_KEY=... -e FUNDING_ACCOUNT=... k6 run /scripts/transfers-hot.js
import { newKey, scenarioOptions, setupLedger, summary, teardownLedger, transfer, countFirst } from './lib.js';

export const options = scenarioOptions('hot');
export const setup = setupLedger;
export const teardown = teardownLedger;

export default function (data) {
  const accounts = data.accounts;
  const hot = accounts[0];
  const other = accounts[1 + Math.floor(Math.random() * (accounts.length - 1))];
  let from;
  let to;
  if (Math.random() < 0.5) {
    [from, to] = Math.random() < 0.5 ? [hot, other] : [other, hot];
  } else {
    from = other;
    to = accounts[1 + Math.floor(Math.random() * (accounts.length - 1))];
    if (to === from) to = hot;
  }
  countFirst(transfer(from, to, newKey()));
}

export function handleSummary(data) {
  return summary('hot', data);
}
