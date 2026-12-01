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
- **Account transactions, 8.4 ms.** `source OR destination` becomes a BitmapOr plus a sort of ~2,000 rows. A `UNION ALL` of two index-ordered scans with a `LIMIT` would avoid sorting everything.
- **Pagination counts** (`count(*)` for `totalItems`) grow with the table. Keyset pagination would remove them.
