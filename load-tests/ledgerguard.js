// k6 load test for LedgerGuard. Runs against a live stack:
//
//   docker run --rm --network host -v "$PWD/load-tests:/scripts" \
//     -e BASE_URL=http://localhost:8080 -e LEDGERGUARD_DEMO_PASSWORD=... grafana/k6 run /scripts/ledgerguard.js
//
// Scenarios (business rejections such as INSUFFICIENT_FUNDS are counted separately from technical errors):
//   transfers    constant 100 req/s of random transfers between 50 funded accounts, for 60 s
//   reads        concurrently, 100 req/s of account-history and transaction-list reads, for 60 s
//   hot_account  50 VUs for 30 s withdrawing $1.00 from ONE account holding $1,000.00 (lock contention)
//   duplicates   50 VUs send the same transfer with the same Idempotency-Key, 20 keys (1,000 requests)
// Teardown verifies invariants through the API (no overdraft, one execution per key, ledger healthy)
// and the run FAILS if any technical error or invariant violation occurred.
import http from 'k6/http'
import { check } from 'k6'
import encoding from 'k6/encoding'
import exec from 'k6/execution'
import { Counter } from 'k6/metrics'

const BASE = __ENV.BASE_URL || 'http://localhost:8080'
const PW = __ENV.LEDGERGUARD_DEMO_PASSWORD
const OPERATOR = { Authorization: 'Basic ' + encoding.b64encode(`operator:${PW}`), 'Content-Type': 'application/json' }
const VIEWER = { Authorization: 'Basic ' + encoding.b64encode(`viewer:${PW}`) }
const ACCOUNTS = 50
const DUP_KEYS = 20
const HOT_START = 1000

const technicalErrors = new Counter('technical_errors')
const invariantViolations = new Counter('invariant_violations')
const transfersPosted = new Counter('transfers_posted')
const transfersRejected = new Counter('transfers_business_rejected')
const hotPosted = new Counter('hot_withdrawals_posted')
const hotRejected = new Counter('hot_withdrawals_business_rejected')
const dupExecuted = new Counter('duplicates_executed')
const dupReplayed = new Counter('duplicates_replayed')

export const options = {
  summaryTrendStats: ['avg', 'med', 'p(95)', 'p(99)', 'max'],
  scenarios: {
    transfers: { executor: 'constant-arrival-rate', exec: 'transfers', rate: 100, timeUnit: '1s', duration: '60s', preAllocatedVUs: 50, maxVUs: 200 },
    reads: { executor: 'constant-arrival-rate', exec: 'reads', rate: 100, timeUnit: '1s', duration: '60s', preAllocatedVUs: 30, maxVUs: 100 },
    hot_account: { executor: 'constant-vus', exec: 'hotWithdrawals', vus: 50, duration: '30s', startTime: '65s' },
    duplicates: { executor: 'per-vu-iterations', exec: 'duplicates', vus: 50, iterations: DUP_KEYS, startTime: '100s', maxDuration: '90s' },
  },
  thresholds: {
    technical_errors: ['count<1'],
    invariant_violations: ['count<1'],
    'http_req_duration{scenario:transfers}': ['p(99)<10000'],
    'http_req_duration{scenario:reads}': ['p(99)<10000'],
    'http_req_duration{scenario:hot_account}': ['p(99)<10000'],
    'http_req_duration{scenario:duplicates}': ['p(99)<10000'],
  },
}

let counter = 0
function key(prefix) {
  // __VU/__ITER are not defined in setup() on k6 2.x, so use a per-VU counter plus randomness.
  counter++
  const vu = typeof __VU === 'undefined' ? 0 : __VU
  return `${prefix}-${vu}-${counter}-${Date.now()}-${Math.floor(Math.random() * 1e9)}`
}

function classify(res) {
  if (res.status === 0 || res.status >= 500) {
    technicalErrors.add(1)
    return 'technical'
  }
  if (res.status === 201) return 'posted'
  if (res.status === 422) return 'rejected'
  technicalErrors.add(1) // anything else is unexpected for these well-formed requests
  return 'technical'
}

function post(path, body, idem, tags) {
  return http.post(`${BASE}${path}`, JSON.stringify(body), { headers: { ...OPERATOR, 'Idempotency-Key': idem }, tags })
}

export function setup() {
  const runTag = Date.now()
  const create = (name) => {
    const res = http.post(`${BASE}/api/v1/accounts`, JSON.stringify({ name }), { headers: OPERATOR })
    if (res.status !== 201) throw new Error(`account creation failed: ${res.status} ${res.body}`)
    return res.json('id')
  }
  const fund = (id, amount) => {
    const res = post('/api/v1/transactions/deposits', { accountId: id, amount }, key('fund'))
    if (res.status !== 201) throw new Error(`funding failed: ${res.status} ${res.body}`)
  }
  const accounts = []
  for (let i = 0; i < ACCOUNTS; i++) {
    const id = create(`Load ${runTag} #${i}`)
    fund(id, '100000.00')
    accounts.push(id)
  }
  const hot = create(`Load ${runTag} hot`)
  fund(hot, `${HOT_START}.00`)
  const dupSource = create(`Load ${runTag} dup source`)
  fund(dupSource, '10000.00')
  const dupTarget = create(`Load ${runTag} dup target`)
  return { accounts, hot, dupSource, dupTarget, runTag }
}

export function transfers(data) {
  const a = Math.floor(Math.random() * data.accounts.length)
  let b = Math.floor(Math.random() * (data.accounts.length - 1))
  if (b >= a) b++
  const amount = (1 + Math.floor(Math.random() * 5000) / 100).toFixed(2)
  const res = post('/api/v1/transactions/transfers',
    { sourceAccountId: data.accounts[a], destinationAccountId: data.accounts[b], amount }, key('t'))
  const kind = classify(res)
  if (kind === 'posted') transfersPosted.add(1)
  if (kind === 'rejected') transfersRejected.add(1)
  check(res, { 'transfer 201/422': (r) => r.status === 201 || r.status === 422 })
}

export function reads(data) {
  const id = data.accounts[Math.floor(Math.random() * data.accounts.length)]
  const path = Math.random() < 0.5 ? `/api/v1/accounts/${id}/entries?size=20` : `/api/v1/transactions?accountId=${id}&size=20`
  const res = http.get(`${BASE}${path}`, { headers: VIEWER })
  if (res.status !== 200) technicalErrors.add(1)
  check(res, { 'read 200': (r) => r.status === 200 })
}

export function hotWithdrawals(data) {
  const res = post('/api/v1/transactions/withdrawals', { accountId: data.hot, amount: '1.00' }, key('h'))
  const kind = classify(res)
  if (kind === 'posted') hotPosted.add(1)
  if (kind === 'rejected') hotRejected.add(1)
  check(res, { 'withdrawal 201/422': (r) => r.status === 201 || r.status === 422 })
}

export function duplicates(data) {
  // Every VU uses the same key for its Nth iteration IN THIS SCENARIO, so each key is sent 50 times.
  // (__ITER counts across scenarios when k6 reuses a VU, which produced extra keys in the first run.)
  const n = exec.vu.iterationInScenario
  const res = post('/api/v1/transactions/transfers',
    { sourceAccountId: data.dupSource, destinationAccountId: data.dupTarget, amount: '1.00' }, `dup-${data.runTag}-${n}`)
  if (classify(res) === 'posted') {
    if (res.headers['Idempotent-Replayed'] === 'true') dupReplayed.add(1)
    else dupExecuted.add(1)
  }
  check(res, { 'duplicate 201': (r) => r.status === 201 })
}

export function teardown(data) {
  const get = (path) => http.get(`${BASE}${path}`, { headers: VIEWER }).json()
  const violation = (ok, message) => {
    if (!ok) {
      invariantViolations.add(1)
      console.error(`INVARIANT VIOLATION: ${message}`)
    }
  }
  const hot = get(`/api/v1/accounts/${data.hot}/balance`)
  violation(Number(hot.projectedBalance) >= 0, `hot account negative: ${hot.projectedBalance}`)
  violation(hot.consistent === true, 'hot account projection differs from ledger')
  const dupTarget = get(`/api/v1/accounts/${data.dupTarget}/balance`)
  violation(dupTarget.projectedBalance === `${DUP_KEYS}.00`, `duplicate target received ${dupTarget.projectedBalance}, expected ${DUP_KEYS}.00`)
  const dupTransfers = get(`/api/v1/transactions?accountId=${data.dupTarget}&type=TRANSFER&size=1`)
  violation(dupTransfers.totalItems === DUP_KEYS, `expected ${DUP_KEYS} transfers for ${DUP_KEYS} keys, found ${dupTransfers.totalItems}`)
  const integrity = get('/api/v1/ledger/integrity')
  violation(integrity.healthy === true, 'ledger integrity check failed')
  console.log(`TEARDOWN hot_final_balance=${hot.projectedBalance} dup_target_balance=${dupTarget.projectedBalance} dup_transfers=${dupTransfers.totalItems} ledger_entries=${integrity.journalEntries} debits=${integrity.totalDebits} credits=${integrity.totalCredits} healthy=${integrity.healthy}`)
}

export function handleSummary(data) {
  const m = data.metrics
  const count = (name) => (m[name] ? m[name].values.count : 0)
  const trend = (name) => {
    const v = m[name] && m[name].values
    return v ? `med ${v.med.toFixed(1)} ms | p95 ${v['p(95)'].toFixed(1)} ms | p99 ${v['p(99)'].toFixed(1)} ms | max ${v.max.toFixed(1)} ms` : 'n/a'
  }
  const reqs = (name) => (m[name] ? m[name].values.count : 0)
  const lines = [
    'LEDGERGUARD_LOAD_SUMMARY_BEGIN',
    `total http requests: ${count('http_reqs')} (${m.http_reqs ? m.http_reqs.values.rate.toFixed(1) : 0}/s over the whole run incl. setup)`,
    `technical errors: ${count('technical_errors')} | invariant violations: ${count('invariant_violations')}`,
    `transfers (100/s for 60s): posted ${count('transfers_posted')}, business-rejected ${count('transfers_business_rejected')} | latency ${trend('http_req_duration{scenario:transfers}')}`,
    `reads (100/s for 60s, concurrent with transfers): latency ${trend('http_req_duration{scenario:reads}')}`,
    `hot account (50 VUs, 30s, $1 withdrawals from $${HOT_START}): posted ${count('hot_withdrawals_posted')}, business-rejected ${count('hot_withdrawals_business_rejected')} | latency ${trend('http_req_duration{scenario:hot_account}')}`,
    `duplicates (50 VUs x ${DUP_KEYS} keys): executed ${count('duplicates_executed')}, replayed ${count('duplicates_replayed')} | latency ${trend('http_req_duration{scenario:duplicates}')}`,
    `dropped iterations (arrival rate not sustained): ${count('dropped_iterations')}`,
    `checks passed: ${m.checks ? (m.checks.values.rate * 100).toFixed(2) : 0}%`,
    'LEDGERGUARD_LOAD_SUMMARY_END',
  ]
  return { stdout: lines.join('\n') + '\n', '/scripts/results/summary.json': JSON.stringify(data, null, 2) }
}
