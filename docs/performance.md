# Query performance study (EXPLAIN ANALYZE)

All numbers below were measured; nothing is estimated. Reproduce them with:

```bash
createdb lg_perf
for f in backend/src/main/resources/db/migration/V*.sql; do psql -d lg_perf -f "$f"; done
psql -d lg_perf -v accounts=1000 -v transactions=1000000 -f scripts/generate-synthetic-data.sql   # ~90 s
PGDATABASE=lg_perf ./scripts/query-plan-study.sh                                                  # drops/recreates indexes
```

## Environment
- PostgreSQL 16.15 (Ubuntu 24.04), default config (`shared_buffers=128MB`, `work_mem=4MB`).
- Cloud development container with 2 vCPU and 7 GB RAM.
- Each figure is the median of 7 warm-cache runs after 1 discarded warm-up.

These are local development measurements, not production capacity claims.

## Dataset
`scripts/generate-synthetic-data.sql` produced:
- 1,000,000 transactions and 1,899,448 journal entries over 1,000 customer accounts (744 MB);
- each account funded by one deposit, then ~999k random transfers of $0.01–$100.00 over 90 days, ~5% of them REJECTED (no entries);
- every journal balanced, verified both set-wise and by the deferred trigger at COMMIT, with projections recomputed from the ledger.

Generation took 91 s. The sample account (`GEN-00000500`) has 1,945 entries and 18 outgoing transfers in the last 24 hours.

## Results

The queries are the application's own SQL.

| Query (where it runs) | No secondary indexes | V1 indexes | V1 + V3 partial index |
| --- | --- | --- | --- |
| Account history page: `journal_entries WHERE account_id ORDER BY id DESC LIMIT 50` (account screen) | 5.514 ms | **0.171 ms** | n/a |
| Account history count (pagination) | 70.856 ms | **0.382 ms** (index-only scan) | n/a |
| Account's transactions: `source OR destination … ORDER BY created_at DESC LIMIT 20` | 69.588 ms (parallel seq scan + sort) | **8.363 ms** | n/a |
| **24h outgoing-limit risk check** (every withdrawal/transfer, *while the balance row is locked*) | 96.722 ms | 1.608 ms | **0.086 ms** |
| Latest 20 transactions (transactions screen) | 127.316 ms (parallel seq scan + sort) | **0.132 ms** (incremental sort on `created_at` index) | n/a |
| Dashboard counts (aggregate over all transactions) | n/a | 171.967 ms (full scan) | n/a |
| Integrity check: unbalanced journals (all 1.9M entries) | n/a | 1,462.582 ms | n/a |

Full plans for every row are in [`docs/perf/plans/`](perf/plans/).

## Case study: the risk check inside the lock

**Problem.** `TransactionRepository.outgoingInLast24Hours` sums an account's posted outgoing transfers over the last 24 hours. It runs on every withdrawal and transfer *after* the balance row is locked, so its latency adds directly to lock hold time. Every concurrent request on the same account waits that long.

**Before (V1).** The `(source_account_id, created_at)` index finds all ~1,000 of the account's outgoing rows. The `posted_at`, `status` and `type` conditions are then rechecked on the heap: **1.608 ms**.

**Change.** Migration `V3__outgoing_limit_index.sql` adds a partial index:

```sql
CREATE INDEX ix_transactions_outgoing_posted ON transactions (source_account_id, posted_at)
 WHERE status = 'POSTED' AND type IN ('WITHDRAWAL', 'TRANSFER');
```

It matches the query exactly, so the index range contains only the 18 qualifying rows (21 buffer hits).

**After: 0.086 ms**, about 19× faster than V1 and ~1,100× faster than no index.

**Trade-offs.**
- The index is 37 MB at 1M transactions, because ~95% of the generated transfers are POSTED; the partial predicate only excludes rejected rows and deposits.
- Inserting 20,000 transaction headers took 501 / 507 ms without the index and 609 / 496 ms with it. Write overhead was within run-to-run noise at this scale.
- It is one more index to maintain on the hottest table.

**Verification.** The plan switched to `Bitmap Index Scan on ix_transactions_outgoing_posted` (see `perf/plans/daily_outgoing__V1_+_partial_outgoing_index.txt`). All existing tests still pass, because the query text is unchanged.

## What is still slow, and why that is acceptable for now
- **Dashboard counts, 172 ms.** A full scan on every overview page load. Fine for a demo; at scale, maintain counters in the posting transaction or refresh a materialized view.
- **Integrity check, 1.46 s at 1.9M entries.** It deliberately re-reads the whole ledger in one snapshot, so it should run as a scheduled job, not on a hot path. An incremental variant could check only entries since the last verified id.
- ~~**Account transactions, 8.4 ms.**~~ Fixed with a `UNION ALL` rewrite; see the next section.
- **Pagination counts** (`count(*)` for `totalItems`) grow with the table. Keyset pagination would remove them.

## Case study: account transactions and the 14-day report

**Measured on 2026-11-30, in a separate local study,** not in the cloud container above. Raw output: [dataset](perf/local-2026-11-30/dataset.txt), [before](perf/local-2026-11-30/explain-before.txt), [after](perf/local-2026-11-30/explain-after.txt). Those files also contain queries from a reconciliation prototype that was not merged; only the rows below apply to this codebase.

- **Environment:** a disposable `postgres:16-alpine` container (16.16, default settings) on Docker Desktop with WSL2. The host was a Ryzen 7 3700X with 32 GB of RAM.
- **Dataset:** 1,001,000 transactions and 1,961,908 entries over 90 days.
- **Method:** median of 7 `EXPLAIN (ANALYZE, BUFFERS)` runs after a warm-up and `VACUUM ANALYZE`.

| Query | Before | After | Change |
| --- | --- | --- | --- |
| Transactions of an account with **no** history (`GET /transactions?accountId=`) | 1,210 ms | **0.28 ms** | rewrite |
| Transactions of an active account (same endpoint) | 11.1 ms | **0.54 ms** | rewrite |
| 14-day volume report (`GET /reports/overview`) | 475 ms | **88 ms** | rewrite + covering index (`V5`) |

1. **`source = X OR destination = X … ORDER BY created_at DESC LIMIT 20`.** The planner walked `ix_transactions_created_at` from the newest row, filtering each one and hoping to find 20 matches early (the plan in `perf/plans/account_transactions__V1_indexes.txt` above shows the same thing). For an account with no history it read the whole index: 1.2 s.
   - The fix in `TransactionRepository.page` is a `UNION ALL` of two branches. Each branch uses its own `(account, created_at)` index and is limited to `offset + size` rows.
   - The branches never overlap, because `ck_tx_distinct_accounts` forbids source = destination.
2. **14-day report.** The per-day range join was estimated at 111 million rows. That pushed its cost past PostgreSQL's JIT threshold, and **213 ms of the 475 ms was JIT compilation**.
   - Aggregating the window once, then joining it to the calendar, removed the JIT time.
   - `V5__report_covering_index.sql` then makes `ix_transactions_created_at` cover `status` and `amount`, which allows an index-only scan with 0 heap fetches.

**Verification:** `QueryRewriteIntegrationTest` checks that the rewrite returns the same rows as before:
- both directions;
- order across pages;
- status filters;
- an empty account;
- today's report counts.

**Trade-off:** the `created_at` index is wider, so every insert costs slightly more. That cost was not measured separately.

---

# Load test (k6)

`load-tests/ledgerguard.js` runs on a **manual** CI dispatch (`gh workflow run ci.yml`) against the full Docker Compose stack. Business rejections (422) are counted separately from technical errors. The run **fails** on any technical error, or on any invariant violation found in teardown:
- negative balance, or projection ≠ ledger;
- more than one execution per idempotency key;
- an unhealthy integrity report.

## Environment
GitHub-hosted `ubuntu-latest` runner with 4 vCPU (AMD EPYC) and 16 GB RAM. k6, nginx, the Spring Boot app (Hikari pool 20) and PostgreSQL 16 all share that one machine. k6 2.4.0 calls the backend directly on :8080. These are shared CI-runner numbers, not production capacity.

## Scenarios
| Scenario | Load |
| --- | --- |
| transfers | 100 random transfers/s between 50 funded accounts, for 60 s |
| reads | concurrently, 100 account-history / transaction-list reads per second |
| hot_account | 50 VUs for 30 s withdrawing $1.00 from ONE account holding $1,000.00 |
| duplicates | 50 VUs × 20 keys: every key sent 50 times concurrently |

## Results: before and after caching credential checks

| | Before ([run 46752907616](https://github.com/kevinnngoo/ledgerguard/actions/runs/46752907616)) | After ([run 46754088508](https://github.com/kevinnngoo/ledgerguard/actions/runs/46754088508)) |
| --- | --- | --- |
| Runner CPU | 4 × AMD EPYC 7763 | 4 × AMD EPYC 9V74 |
| Transfers posted (6,000 offered) | 1,584 | **6,000** |
| Transfer latency med / p95 / p99 | 7,572 / 12,532 / 14,726 ms | **3.5 / 33.7 / 182.8 ms** |
| Read latency med / p95 / p99 | 7,186 / 11,868 / 13,794 ms | **1.3 / 3.3 / 43.5 ms** |
| Iterations dropped (rate not sustained) | 9,568 | **1** |
| Hot account: requests in 30 s | 1,143 | **13,639** (~455/s on one locked row) |
| Hot account: posted / rejected (insufficient funds) | 1,000 / 143 | 1,000 / 12,639 |
| Hot account latency med / p95 / p99 | 1,338 / 1,704 / 1,999 ms | **88.9 / 192.4 / 343.6 ms** |
| Duplicates: executed / replayed | 24 / 976 (*test-script bug, see below*) | **20 / 980** |
| Technical errors | 0 | 0 |
| Final hot-account balance | $0.00 | $0.00 |
| **Repeat of "after"** ([run 46755885256](https://github.com/kevinnngoo/ledgerguard/actions/runs/46755885256), EPYC 9V74) | | transfers 6,001 posted, p50/p95/p99 4.3 / 86.3 / 161.5 ms; reads 1.8 / 4.0 / 36.6 ms; hot account 9,240 requests in 30 s (~308/s), exactly 1,000 posted; duplicates 20 / 980; 0 dropped; 0 technical errors |
| Ledger integrity after run | healthy | healthy (14,144 entries, debits = credits) |

Hot-account throughput varied between the two "after" runs (~455/s and ~308/s), so treat it as a range on a shared runner. The two runs being compared landed on different CPU models (GitHub assigns runners). That cannot explain a ~2,000× change in median latency, but it means the "after" numbers should not be compared precisely with other hardware.

## Case study: the BCrypt ceiling

**Symptom.** In the first run every scenario plateaued at a combined ~40–50 requests/s, with multi-second medians. That included **lock-free reads**, so database contention could not be the cause.

**Root cause.** The API is stateless HTTP Basic, so every request carries the password. Spring Security verified it with BCrypt each time. BCrypt is deliberately expensive: tens of milliseconds of CPU per check. On 4 shared vCPUs that caps the whole API at roughly 50 requests/s, whatever the endpoint does.

**Fix.** `security/CachingAuthenticationProvider` caches *successful* checks for 5 minutes, keyed by SHA-256(username, NUL, password).
- The plaintext password is never stored.
- Wrong passwords always go through BCrypt.
- The cache is bounded.
- Unit tests cover TTL, bounds, and wrong-password behaviour (`CachingAuthenticationProviderTest`).

**Trade-offs.**
- A password change takes effect only after the TTL.
- A fast hash of the password is held in memory.
- The production-grade answer is token-based auth (OIDC/JWT), which removes per-request password checks entirely.

**Result.** The arrival rate was sustained (1 dropped iteration instead of 9,568), and median transfer latency fell from 7.6 s to 3.5 ms, with zero technical errors and every invariant intact.

## Finding: a bug in the load test itself
The first run reported 24 executions for 20 idempotency keys. LedgerGuard was not at fault:
- The duplicate scenario built keys from k6's `__ITER`, which counts a VU's iterations across *all* scenarios. k6 reuses VUs between scenarios, so some VUs produced keys outside the intended 20.
- Switching to `exec.vu.iterationInScenario` gave exactly 20 executions and 980 replays.

The service-level evidence agrees: `IdempotencyIntegrationTest` (100 concurrent duplicates produce 1 execution) and `scripts/verify-db-concurrency.sh`.

## Finding: outbox delivery could not keep up

**Problem.** The outbox publisher sent one 50-event batch per 1 s poll, so it delivered at most ~50 events/s. The transfer scenario above offers 100 postings/s.

**Measured, locally on 2026-11-30.** Under k6 load at 105–150 postings/s on the Ryzen host above, the `ledgerguard_outbox_backlog` gauge peaked at **10,673** pending events. Postings were never affected; the events just waited.

**Fix.**
- `OutboxPublisher.drain()` publishes batch after batch while they come back full, up to `max-batches-per-run` (20) per poll. It stops at the first failure, so backoff still paces retries during a broker outage.
- Each delivered batch is marked published with one `UPDATE … WHERE id = ANY(…)` instead of one statement per event.

**After the drain loop**, under the same local transfer and deposit loads, the backlog peaked at **100**.
- The cost: throughput fell from 127.2 to 104 req/s for transfers and from 113.9 to 88.4 req/s for deposits. Publishing now competes for the same CPU and database instead of being postponed.
- The batched `UPDATE` came later. Its effect on throughput has **not been measured yet**, and neither change has been run through the CI load test.

**Verification:** `OutboxIntegrationTest` covers both behaviours.
- A 130-event backlog drains in one run.
- A broker outage stops the run after the first batch: 50 failures, the other 80 untouched, then full recovery.
