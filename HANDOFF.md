# Handoff: from claude.ai to Claude Code

Last updated Dec 1, 2026 at the end of the second claude.ai working session. **Claude Code: read CLAUDE.md first** (stack, invariants, commands, gotchas), then this file.

## Where things stand
- Repo: https://github.com/kevinnngoo/ledgerguard (`main`).
- CI is green on every job. Jobs that run on every push:
  - **backend**: 116 tests, 0 failures, 0 skipped: unit tests plus Testcontainers integration tests against PostgreSQL 16;
  - **frontend**: lint, typecheck, Vitest, build;
  - **database**: SQL-level concurrency proof;
  - **e2e**: real `docker compose --profile observability` stack. A 34-check API smoke test through nginx, Playwright journeys, then the Prometheus scrape and Grafana dashboard verification.
- **load** (k6) runs only on manual dispatch: `gh workflow run ci.yml`. It fails on any technical error or invariant violation. The last result: 100 transfers/s + 100 reads/s sustained on a 4-vCPU runner, transfer p50 3.5 ms, p99 182.8 ms, 0 errors.

## Done (ROADMAP phases 1–5 and 8)
- Double-entry ledger with DB-enforced invariants; deposits, withdrawals, transfers, reversals; ordered row locks; idempotency; risk rules; integrity check and projection rebuild; transactional outbox; RBAC; Problem Details; correlation IDs; metrics.
- **Reconciliation** (V4):
  - CSV upload with strict parsing;
  - deterministic matcher (duplicates → reference match → attribute match → leftovers);
  - one REPEATABLE READ snapshot per run;
  - exception workflow with required notes and terminal states enforced by a trigger;
  - UI page, plus Simulation Lab scenario 5.
- **Performance**:
  - 1M-transaction synthetic generator and EXPLAIN ANALYZE study (`docs/performance.md`);
  - V3 partial index for the risk query run inside the lock: 1.608 → 0.086 ms;
  - k6 load test, which found the BCrypt-per-request ceiling, fixed with `CachingAuthenticationProvider` (p50 7.6 s → 3.5 ms).
- **Observability**: Prometheus + provisioned Grafana dashboard (`--profile observability`).
- **Real screenshots** in `docs/screenshots/`, captured by Playwright in CI.

## Next, in priority order
1. **Manual-approval queue (phase 6).**
   - Add a risk outcome MANUAL_REVIEW above a configurable amount, and a new status `PENDING_APPROVAL`. This needs a V5 migration that extends the status CHECK and the status-transition trigger.
   - An APPROVER who did not initiate approves or rejects; posting happens at approval time under the usual locks and funds check.
   - Integration tests are required for: approve, reject, self-approval refused, a concurrent double-approval posting only once, and insufficient funds at approval time.
2. **Clearing-account hotspot.**
   - Every deposit and withdrawal locks `SYS-CLEARING-USD`. Measure it first with a k6 scenario of only deposits across many accounts.
   - Then try N sharded clearing accounts (pick by hash of account id) and measure again.
   - Keep the integrity checks green.
3. **Token auth (OIDC/JWT)** to replace HTTP Basic plus the credential cache.
4. Run `gh workflow run ci.yml` once and pull `10-grafana.png` from the e2e log into `docs/screenshots/`, then add it to the README. The capture was switched from full-page, which came out blank, to the visible viewport, which has not been checked yet. Locally you can open `e2e/screenshots/` after `npx playwright test`.
5. Smaller items in BACKLOG.md: idempotency-record retention, persistent consumer de-dup table, keyset pagination, incremental integrity check, dashboard counters, alerting rules.

Rules that still apply:
- No fabricated results; every number in the docs comes from a run.
- Every new invariant gets a Testcontainers test.
- Update the docs and guides when behaviour changes.
- Never edit applied migrations, never commit `.env`, never force-push.

## Resume bullets (all verified as of this handoff)
- Built a double-entry ledger and transaction-processing service in Java 21/Spring Boot and PostgreSQL where each transfer commits as one database transaction. Balanced entries, append-only history and no-overdraft rules are enforced by database constraints and triggers.
- Prevented double spending with ordered row-level locking. Measured on PostgreSQL 16: unlocked logic approved 25 of 25 concurrent $100 withdrawals from a $1,000 account; locked logic approved exactly 10. Under k6 load, an account hit by 50 concurrent clients processed roughly 300–450 requests/s and never overdrew.
- Made retries safe with idempotency keys stored in the same transaction as the money movement. 100 concurrent duplicate requests produce exactly one transfer, verified in integration and load tests.
- Built a deterministic reconciliation engine that compares uploaded statement CSVs with the ledger from a consistent database snapshot. It detected all five planted discrepancy types without modifying financial records, and routes them through an audited exception workflow.
- Used EXPLAIN ANALYZE on 1M generated transactions and k6 load tests to find and fix two bottlenecks: a partial index cut the in-lock risk query from 1.6 ms to 0.09 ms, and caching password checks cut median transfer latency under load from 7.6 s to 3.5 ms.
- Wrote 116 automated backend tests (JUnit, Testcontainers) plus Playwright end-to-end journeys, all run in GitHub Actions against the full Docker Compose stack with Prometheus and Grafana.

Pick 3–4 bullets for a one-page resume. The first three plus the performance bullet is a strong set for backend and fintech roles.
