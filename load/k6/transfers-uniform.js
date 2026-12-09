// Uniform traffic: each transfer between two accounts picked at random from ACCOUNTS. Conflicts are rare.
//   docker compose run --rm -e API_KEY=... -e FUNDING_ACCOUNT=... k6 run /scripts/transfers-uniform.js
import { newKey, scenarioOptions, setupLedger, summary, teardownLedger, transfer, countFirst } from './lib.js';

export const options = scenarioOptions('uniform');
export const setup = setupLedger;
export const teardown = teardownLedger;

export default function (data) {
  const accounts = data.accounts;
  const from = accounts[Math.floor(Math.random() * accounts.length)];
  let to = accounts[Math.floor(Math.random() * (accounts.length - 1))];
  if (to === from) to = accounts[accounts.length - 1];
  countFirst(transfer(from, to, newKey()));
}

export function handleSummary(data) {
  return summary('uniform', data);
}
