// k6 load test: each iteration is one checkout, i.e. quote -> commit -> partial refund.
// Run against `docker compose up`; see the README. All data is synthetic.
import http from 'k6/http';
import { check, fail } from 'k6';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const RATE = Number(__ENV.RATE || 40);
const DURATION = __ENV.DURATION || '60s';

function arrivals(rate, duration, startTime, phase) {
  return {
    executor: 'constant-arrival-rate',
    rate, duration, startTime,
    timeUnit: '1s',
    preAllocatedVUs: 50,
    maxVUs: 200,
    tags: { phase },
  };
}

export const options = {
  // Open model: arrivals don't slow down when the service does, so queueing shows up in the percentiles.
  scenarios: {
    warmup: arrivals(10, '30s', '0s', 'warmup'),
    steady: arrivals(RATE, DURATION, '35s', 'steady'),
  },
  summaryTrendStats: ['avg', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    checks: ['rate==1'],
    dropped_iterations: ['count==0'],
    // Generous: this gates against regressions of kind on a shared runner. Measured numbers are in the README.
    'http_req_duration{phase:steady,name:quote}': ['p(99)<1500'],
    'http_req_duration{phase:steady,name:commit}': ['p(99)<1500'],
    'http_req_duration{phase:steady,name:refund}': ['p(99)<1500'],
  },
};

const quoteBody = JSON.stringify({
  currency: 'USD',
  transactionDate: '2026-01-15',
  lines: [{ id: 'seat', taxCode: 'SAAS', unitPrice: '100.00' }],
  shipTo: { line1: '100 Sample Street', city: 'Sampleville', region: 'WA', postalCode: '98000', country: 'US' },
});
const refundBody = JSON.stringify({ currency: 'USD', lines: [{ lineId: 'seat', amount: '25.00' }] });

function params(name, key) {
  const headers = { 'Content-Type': 'application/json' };
  if (key) headers['Idempotency-Key'] = key;
  return { headers, tags: { name } };
}

export default function () {
  const key = `k6-${Date.now()}-${__VU}-${__ITER}-${Math.random().toString(36).slice(2)}`;

  const quote = http.post(`${BASE_URL}/v1/transactions`, quoteBody, params('quote', key));
  if (!check(quote, {
    'quote is 201': (r) => r.status === 201,
    'quote came from the provider': (r) => r.status === 201 && r.json('provider') === 'vertex' && !r.json('estimated'),
  })) fail(`quote: ${quote.status} ${quote.body}`);
  const url = `${BASE_URL}/v1/transactions/${quote.json('id')}`;

  const commit = http.post(`${url}/commit`, null, params('commit'));
  if (!check(commit, { 'commit is 200': (r) => r.status === 200 })) fail(`commit: ${commit.status} ${commit.body}`);

  const refund = http.post(`${url}/refunds`, refundBody, params('refund', `${key}-refund`));
  check(refund, {
    'refund is 201': (r) => r.status === 201,
    'refund credits a quarter of the tax': (r) => r.status === 201 && r.json('refunds.0.totalTax') === '2.53',
  });
}

export function handleSummary(data) {
  const row = (label, metric) => {
    const v = data.metrics[metric].values;
    const ms = (x) => `${x.toFixed(1)} ms`;
    return `| ${label} | ${ms(v.med)} | ${ms(v['p(95)'])} | ${ms(v['p(99)'])} |`;
  };
  const lines = [
    `Steady phase: ${RATE} checkouts/s (${RATE * 3} requests/s) for ${DURATION}, after a 30 s warm-up.`,
    '',
    '| Endpoint | p50 | p95 | p99 |',
    '|----------|----:|----:|----:|',
    ...['quote', 'commit', 'refund'].map((n) => row(n, `http_req_duration{phase:steady,name:${n}}`)),
    '',
    `Checks passed: ${data.metrics.checks.values.passes}, failed: ${data.metrics.checks.values.fails}.`,
  ];
  const text = `${lines.join('\n')}\n`;
  return { stdout: text, '/results/summary.md': text };
}
