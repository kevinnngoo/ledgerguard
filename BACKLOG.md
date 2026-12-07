# Backlog

Ordered by value. Items are scoped so each can be one Claude Code or hands-on session.

## Reconciliation follow-ups
- [x] Phase 5 core: V4 schema, CSV upload, deterministic matcher, exception workflow, dashboard, simulation (done Dec 1, 2026).
- [ ] Assign exceptions to named operators and filter by assignee in the UI.
- [ ] Partial matching tolerance rules (e.g. fee within a configured threshold) with an explicit audit of the rule used.
- [ ] Scheduled reconciliation job using database job claiming (`FOR UPDATE SKIP LOCKED`) instead of upload-triggered runs.
- [ ] Reconcile the clearing account against an external settlement file (transfers are internal and are not reconciled today).

## Performance (Phase 8)
- [x] Synthetic data generator (`scripts/generate-synthetic-data.sql`) and EXPLAIN ANALYZE study (`docs/performance.md`).
- [x] k6 scenarios (`load-tests/ledgerguard.js`), run in CI on manual dispatch.
- [ ] Dashboard counters maintained in the posting transaction instead of full scans (172 ms at 1M rows).
- [ ] Incremental integrity check (entries since the last verified id) and run it as a scheduled job.
- [ ] Keyset pagination to drop `count(*)` on large tables.
- [x] Prometheus + Grafana (`--profile observability`), verified in CI.
- [ ] Alerting rules (technical error rate, outbox backlog growth, integrity check failures).

## Hardening
- [ ] Replace HTTP Basic + credential cache with token auth (OIDC/JWT); remove per-request password checks.
- [ ] Clearing-account hotspot: shard clearing accounts or batch-post clearing legs; measure the before/after with k6.
- [ ] Idempotency record retention (e.g. purge completed records older than 30 days in batches).
- [ ] Persistent consumer de-dup table (`processed_events`) and an example downstream projection.
- [x] Manual-approval queue for transactions above a threshold (PENDING_APPROVAL, separate APPROVER decision; done Dec 7, 2026).
- [ ] Funds hold for pending approvals (available vs ledger balance), so an approved transaction cannot fail for funds.
- [ ] Approval expiry: auto-reject pending transactions older than N days in a scheduled job.
- [ ] Rate limiting on mutation endpoints; dependency vulnerability scanning in CI (OWASP or `npm audit`).
- [ ] Code formatting check (Spotless / Prettier) in CI.
- [x] Playwright E2E journeys (`e2e/`), run in CI against the compose stack.
- [ ] Multi-instance test: two backend containers behind one proxy running the concurrency suite.
- [ ] Separate DB roles: application role without UPDATE/DELETE on `journal_entries` (defence in depth on top of triggers).
