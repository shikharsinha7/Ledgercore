// Duplicates: every key is sent three times in a row, uniform traffic otherwise. The second and third answers must
// repeat the first exactly (same status, same body, Idempotent-Replay: true); anything else counts as wrong.
// Posted/s here counts first answers only, so it isn't comparable with the other two scenarios.
//   docker compose run --rm -e API_KEY=... -e FUNDING_ACCOUNT=... k6 run /scripts/duplicates.js
import {
  countFirst, countRepeat, newKey, randomAmount, scenarioOptions, setupLedger, summary, teardownLedger, transfer,
} from './lib.js';

export const options = scenarioOptions('duplicates');
export const setup = setupLedger;
export const teardown = teardownLedger;

export default function (data) {
  const accounts = data.accounts;
  const from = accounts[Math.floor(Math.random() * accounts.length)];
  let to = accounts[Math.floor(Math.random() * (accounts.length - 1))];
  if (to === from) to = accounts[accounts.length - 1];
  const key = newKey();
  const amount = randomAmount();
  const first = transfer(from, to, key, amount);
  countFirst(first);
  countRepeat(first, transfer(from, to, key, amount));
  countRepeat(first, transfer(from, to, key, amount));
}

export function handleSummary(data) {
  return summary('duplicates', data);
}
