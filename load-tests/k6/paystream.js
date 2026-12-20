// Phase 15 load workload (docs/phases/phase-15-performance.md §2.3, §2.8).
//
// OPEN MODEL (P15-1): every scenario is an arrival rate. k6 starts iterations at that rate whether
// or not earlier ones have finished; VUs are only the pool it draws from. If the pool runs dry k6
// counts dropped_iterations, and load-tests/run.sh marks the run INVALID: the load we claim was
// not offered.
//
// One iteration = one merchant's customer paying (blueprint §4.1):
//   POST /v1/payments (confirm: true)  ->  GET every 500 ms until terminal (at most 8)
//   30 % MANUAL capture  ->  POST /capture once AUTHORIZED
//   5 % of captured      ->  POST /refunds (partial)
//   cards: 85 % tok_visa, 10 % tok_decline_do_not_honor, 5 % tok_timeout_then_success (UNKNOWN path)
// A second scenario plays the merchants' dashboards (list + summary) at 1 request/s per 10 payments/s.
//
// Every acknowledged payment (201/202) is printed as "ACK <id>"; run.sh turns those lines into the
// list the Phase 14 invariant I3 checks ("no acknowledged payment is lost").
//
// Environment (set by run.sh):
//   BASE_URL        gateway, default http://localhost:8080
//   MERCHANTS_FILE  one LOCAL-ONLY test API key per line (made for this run, under var/)
//   SHAPE           constant | step | spike | noisy
//   RATE            payments/s (constant; spike's base; noisy's per-run rate for the quiet merchants)
//   WARMUP, DURATION                    e.g. 2m, 10m (constant, noisy)
//   STEP_START, STEP_ADD, STEP_EVERY, STEP_MAX   (step)  payments/s, payments/s, duration, payments/s
//   SPIKE_FACTOR, SPIKE_FOR             (spike)  e.g. 10, 60s
//   HOT_RATE                            (noisy)  payments/s for merchant 0, far over its limit
//   RUN             run id, for unique idempotency keys
import http from 'k6/http';
import { check, sleep } from 'k6';
import exec from 'k6/execution';
import { Counter, Trend } from 'k6/metrics';

const BASE = __ENV.BASE_URL || 'http://localhost:8080';
const KEYS = open(__ENV.MERCHANTS_FILE).split('\n').map((l) => l.trim()).filter((l) => l.length > 0);
const SHAPE = __ENV.SHAPE || 'constant';
const RATE = Number(__ENV.RATE || 1);
const WARMUP = __ENV.WARMUP || '2m';
const DURATION = __ENV.DURATION || '1m';
const RUN = __ENV.RUN || 'local';
if (KEYS.length === 0) throw new Error('MERCHANTS_FILE has no keys');

const acked = new Counter('payments_acked');
const refused = new Counter('payments_refused');
const toTerminal = new Trend('client_create_to_terminal', true);   // what a polling merchant waits

// --- duration helpers ("90s", "2m", "1h") ---
function seconds(d) {
  const m = /^(\d+)(s|m|h)$/.exec(d);
  if (!m) throw new Error(`bad duration ${d}`);
  return Number(m[1]) * { s: 1, m: 60, h: 3600 }[m[2]];
}
// VU pool: an iteration lasts up to ~9 s (create, 8 polls at 500 ms, capture, refund), so rate x 20 is
// ample. All of it is allocated before the test starts: k6 drops arrivals while it creates VUs
// mid-test, which the first T1 run showed (14 drops in its first minute). MAX_VUS overrides the
// pool only for the harness self-test (a starved pool must make the run INVALID).
const pool = (rate) => {
  const n = __ENV.MAX_VUS ? Number(__ENV.MAX_VUS) : Math.max(20, Math.ceil(rate * 20));
  return { preAllocatedVUs: n, maxVUs: n };
};

// --- scenarios per shape. Warm-up and the measured window are separate scenarios tagged
// phase=warmup|measure, so every threshold below reads only the measured window. ---
function constantPair(rate, exec, extraTags = {}) {
  return {
    [`${exec}_warmup`]: { executor: 'constant-arrival-rate', rate, timeUnit: '1s', duration: WARMUP, ...pool(rate),
      exec, tags: { phase: 'warmup', ...extraTags }, gracefulStop: '0s' },
    [`${exec}_measure`]: { executor: 'constant-arrival-rate', rate, timeUnit: '1s', duration: DURATION, ...pool(rate),
      exec, startTime: WARMUP, tags: { phase: 'measure', ...extraTags }, gracefulStop: '15s' },
  };
}
const dashRate = (payRate) => Math.max(1, Math.round(payRate / 10));

function scenarios() {
  if (SHAPE === 'constant') {
    return { ...constantPair(RATE, 'payment'), ...constantPair(dashRate(RATE), 'dashboard') };
  }
  if (SHAPE === 'noisy') {
    return { ...constantPair(RATE, 'payment'), ...constantPair(dashRate(RATE), 'dashboard'),
      ...constantPair(Number(__ENV.HOT_RATE || 250), 'hot', { merchant: 'hot' }) };
  }
  if (SHAPE === 'step') {
    const start = Number(__ENV.STEP_START || 10), add = Number(__ENV.STEP_ADD || 10);
    const max = Number(__ENV.STEP_MAX || 200), every = __ENV.STEP_EVERY || '2m';
    const stages = [];
    for (let r = start; r <= max; r += add) {
      stages.push({ target: r, duration: '10s' }, { target: r, duration: `${seconds(every) - 10}s` });
    }
    return {
      payment_measure: { executor: 'ramping-arrival-rate', startRate: start, timeUnit: '1s', stages,
        ...pool(max), exec: 'payment', tags: { phase: 'measure' }, gracefulStop: '15s' },
      dashboard_measure: { executor: 'constant-arrival-rate', rate: dashRate(start), timeUnit: '1s',
        duration: `${stages.reduce((s, st) => s + seconds(st.duration), 0)}s`, ...pool(dashRate(start)),
        exec: 'dashboard', tags: { phase: 'measure' }, gracefulStop: '15s' },
    };
  }
  if (SHAPE === 'spike') {
    const peak = RATE * Number(__ENV.SPIKE_FACTOR || 10), spikeFor = __ENV.SPIKE_FOR || '60s';
    return {
      payment_measure: { executor: 'ramping-arrival-rate', startRate: RATE, timeUnit: '1s', ...pool(peak),
        stages: [ { target: RATE, duration: '2m' }, { target: peak, duration: '5s' }, { target: peak, duration: spikeFor },
                  { target: RATE, duration: '5s' }, { target: RATE, duration: '3m' } ],
        exec: 'payment', tags: { phase: 'measure' }, gracefulStop: '15s' },
    };
  }
  throw new Error(`unknown SHAPE ${SHAPE}`);
}

const M = '{phase:measure}';
export const options = {
  scenarios: scenarios(),
  discardResponseBodies: false,
  summaryTrendStats: ['min', 'med', 'avg', 'p(90)', 'p(95)', 'p(99)', 'max', 'count'],
  // Blueprint §2.2 targets. Submetrics named here also appear in the summary run.sh reads; those
  // marked 'max>=0' are reported, not judged. k6's own verdict is informative: run.sh judges the run.
  thresholds: {
    [`http_req_duration{phase:measure,name:create}`]: ['p(99)<300'],
    [`http_req_duration{phase:measure,name:get}`]: ['p(99)<100'],
    [`http_req_duration{phase:measure,name:capture}`]: ['max>=0'],
    [`http_req_duration{phase:measure,name:refund}`]: ['max>=0'],
    [`http_req_duration{phase:measure,name:list}`]: ['max>=0'],
    [`http_req_duration{phase:measure,name:summary}`]: ['max>=0'],
    [`http_req_duration{phase:measure,name:create,merchant:quiet}`]: ['max>=0'],
    [`http_req_failed{phase:measure,merchant:quiet}`]: ['rate>=0'],
    [`http_req_failed${M}`]: ['rate<0.01'],
    [`http_req_failed{phase:measure,merchant:hot}`]: ['rate>=0'],
    [`http_reqs${M}`]: ['count>=0'],
    [`payments_acked${M}`]: ['count>=0'],
    [`payments_refused${M}`]: ['count>=0'],
    [`client_create_to_terminal${M}`]: ['max>=0'],
    dropped_iterations: ['count==0'],
  },
};

// --- one payment attempt ---
const DONE_AUTO = new Set(['CAPTURED', 'DECLINED', 'FAILED', 'CANCELLED', 'EXPIRED']);
const DONE_MANUAL = new Set(['AUTHORIZED', 'DECLINED', 'FAILED', 'CANCELLED', 'EXPIRED']);

function card() {
  const r = Math.random();
  return r < 0.85 ? 'tok_visa' : r < 0.95 ? 'tok_decline_do_not_honor' : 'tok_timeout_then_success';
}
function headers(key, idem) {
  const h = { Authorization: `Bearer ${key}`, 'Content-Type': 'application/json' };
  if (idem) h['Idempotency-Key'] = idem;
  return { headers: h };
}
function poll(key, id, done, tags) {
  let status = null;
  for (let i = 0; i < 8; i++) {
    sleep(0.5);
    const r = http.get(`${BASE}/v1/payments/${id}`, { ...headers(key), tags: { ...tags, name: 'get' } });
    if (r.status === 200) { status = r.json('status'); if (done.has(status)) break; }
  }
  return status;
}

function attempt(key, tags) {
  const n = exec.scenario.iterationInTest;
  const idem = `ld-${RUN}-${exec.scenario.name}-${n}`;
  const manual = Math.random() < 0.30;
  const body = JSON.stringify({ amount: 125000, currency: 'INR', capture_method: manual ? 'MANUAL' : 'AUTOMATIC',
    confirm: true, payment_method: { type: 'card', token: card() } });
  const started = Date.now();
  const res = http.post(`${BASE}/v1/payments`, body, { ...headers(key, idem), tags: { ...tags, name: 'create' } });
  const ok = check(res, { 'create answered 201/202': (r) => r.status === 201 || r.status === 202 });
  if (!ok) { refused.add(1, { status: String(res.status) }); return; }
  const id = res.json('id');
  acked.add(1);
  console.log(`ACK ${id}`);

  let status = poll(key, id, manual ? DONE_MANUAL : DONE_AUTO, tags);
  if (status !== null && (manual ? DONE_MANUAL : DONE_AUTO).has(status)) toTerminal.add(Date.now() - started);

  if (manual && status === 'AUTHORIZED') {
    const c = http.post(`${BASE}/v1/payments/${id}/capture`, '', { ...headers(key, `${idem}-c`), tags: { ...tags, name: 'capture' } });
    if (c.status === 202 || c.status === 200) status = poll(key, id, DONE_AUTO, tags);
  }
  if (status === 'CAPTURED' && Math.random() < 0.05) {
    http.post(`${BASE}/v1/payments/${id}/refunds`, JSON.stringify({ amount: 25000 }),
      { ...headers(key, `${idem}-r`), tags: { ...tags, name: 'refund' } });
  }
}

export function payment() {
  // merchants 1..n-1 in noisy (0 is the hot one); every merchant otherwise
  const quiet = SHAPE === 'noisy' ? KEYS.slice(1) : KEYS;
  attempt(quiet[exec.scenario.iterationInTest % quiet.length], { merchant: 'quiet' });
}
export function hot() { attempt(KEYS[0], { merchant: 'hot' }); }

export function dashboard() {
  const key = KEYS[exec.scenario.iterationInTest % KEYS.length];
  if (exec.scenario.iterationInTest % 2 === 0) {
    http.get(`${BASE}/v1/payments?limit=20`, { ...headers(key), tags: { name: 'list' } });
  } else {
    const today = new Date().toISOString().slice(0, 10);   // from/to are required; today, UTC days
    http.get(`${BASE}/v1/reports/summary?from=${today}&to=${today}&timezone=UTC`, { ...headers(key), tags: { name: 'summary' } });
  }
}

// The full summary, plus a flat "metric<TAB>stat<TAB>value" file the report reads with awk (no jq).
export function handleSummary(data) {
  const rows = [];
  for (const [name, m] of Object.entries(data.metrics)) {
    for (const [stat, v] of Object.entries(m.values || {})) rows.push(`${name}\t${stat}\t${v}`);
  }
  return { '/out/k6-summary.json': JSON.stringify(data, null, 1), '/out/k6-metrics.tsv': rows.join('\n') + '\n' };
}
