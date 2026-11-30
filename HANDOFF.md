# Handoff: from claude.ai to Claude Code

Written Nov 30, 2026 at the end of the claude.ai session that built LedgerGuard. **Claude Code: read CLAUDE.md first**, then this file.

## Where things stand

- Repo: https://github.com/kevinnngoo/ledgerguard (branch `main`, 3 commits).
- CI: all 4 jobs pass (backend, frontend, database, docker). [Run 45954950981](https://github.com/kevinnngoo/ledgerguard/actions/runs/45954950981):
  - backend: **92 tests, 0 failures, 0 skipped** (31 unit tests, 61 Testcontainers integration tests against real PostgreSQL 16);
  - SQL-level concurrency proof (`scripts/verify-db-concurrency.sh`);
  - frontend lint, typecheck, Vitest and build;
  - both Docker images build.
- One CI fix was needed: Testcontainers pinned to 1.21.4 in `backend/pom.xml`, because GitHub runners use Docker Engine 29, which rejects the 1.21.3 that Spring Boot ships.

### Implemented (phases 1–4 of ROADMAP.md)
- Double-entry ledger with DB-enforced invariants: deferred balance trigger, append-only entries and audit log, negative-balance CHECK, unique reversal link, status-transition guard.
- Deposits, withdrawals, transfers and reversals. Each is one DB transaction with ordered `SELECT … FOR UPDATE` row locks and a retry on transient failures.
- Persistent idempotency keys claimed in the same transaction as the money movement.
- Risk rules (per-transaction limit, 24h outgoing limit, frozen/closed accounts, insufficient funds), recorded as REJECTED transactions.
- Integrity check in one REPEATABLE READ snapshot, plus projection rebuild.
- Transactional outbox with a `SKIP LOCKED` publisher and backoff; in-memory simulated broker with consumer de-dup.
- RBAC (viewer/operator/approver/auditor/admin, HTTP Basic), Problem Details errors, correlation IDs, Micrometer metrics, ECS logs.
- Simulation Lab (concurrent withdrawals, duplicate submissions, mid-posting rollback, broker outage): API and React UI.
- React/TypeScript dashboard: overview, accounts, transactions, ledger and integrity, simulation, audit.
- Docs: README, ARCHITECTURE, 7 ADRs, case studies (measured), API examples, LEARNING_GUIDE, INTERVIEW_GUIDE, ROADMAP, BACKLOG.

### Measured results (real, keep using only these)
- PostgreSQL 16.15, 2 vCPU dev container, 25 concurrent $100 withdrawals from $1,000:
  - no lock → 25/25 approved ($2,500 paid out);
  - `FOR UPDATE` → 10/25 approved.
- 100 concurrent requests with one idempotency key → 1 executed, 99 replayed.

### Not done yet
- `docker compose up --build` has **never been run end-to-end** (images build in CI, but the full stack was never started). Do this first.
- The UI was only checked against mock data, not against the real backend.
- Reconciliation engine (CSV upload, matching, exceptions), manual-approval queue, k6 load tests, EXPLAIN ANALYZE study and synthetic data generator, Prometheus/Grafana in compose, Playwright E2E, formatting check, Kafka. See BACKLOG.md.
- GitHub Actions warns that actions/*@v4 run on deprecated Node 20. Bump them when convenient.

## Suggested order for Claude Code
1. `cp .env.example .env` (set passwords) → `docker compose up --build` → sign in at http://localhost:3000 as `operator` → run all 4 Simulation Lab scenarios → fix anything that breaks. Take real screenshots for the README.
2. Phase 5 reconciliation (BACKLOG.md, top section). A new migration is `V3__…`; never edit V1/V2.
3. Synthetic data generator + EXPLAIN ANALYZE before/after → update docs/case-studies.md with real numbers.
4. k6 load tests → record hardware, settings and actual results.
5. Prometheus + Grafana compose services.

Rules that still apply: no fabricated results, every new invariant gets a Testcontainers test, update the docs when behaviour changes, never commit `.env`, never force-push.

## Resume bullets (verified as of this handoff)
- Built a double-entry ledger service in Java/Spring Boot and PostgreSQL where each transfer commits as one database transaction. Balanced entries and append-only history are enforced by database constraints and triggers, so a transfer can never be partly saved.
- Prevented double spending by locking account balance rows in a consistent order, which also avoids deadlocks. Measured on PostgreSQL 16: unlocked logic approved 25 of 25 concurrent $100 withdrawals from a $1,000 account; locked logic approved exactly 10.
- Made retries safe with idempotency keys saved in the same database transaction as the money movement. Integration tests confirm 100 concurrent duplicate requests produce exactly one transfer.
- Wrote 92 automated tests (JUnit, Testcontainers against real PostgreSQL) covering concurrency, rollback, reversals and role-based access. They run in a GitHub Actions pipeline alongside the React dashboard build and Docker image builds.

Do not add throughput or latency claims until k6 numbers exist.
