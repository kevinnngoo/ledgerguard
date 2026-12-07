# LedgerGuard

**Financial integrity by design.** LedgerGuard is a double-entry ledger and transaction-processing service. It keeps balances correct under concurrent requests, duplicate submissions, mid-transaction failures and broker outages, and it proves each of those claims with automated tests against a real PostgreSQL database.

> LedgerGuard is an educational, portfolio project. It uses **synthetic data only**. It does not process real money, does not connect to any bank or payment network, and is not a regulated financial service.

![CI](https://github.com/kevinnngoo/ledgerguard/actions/workflows/ci.yml/badge.svg)

## Why it exists

Moving $250 from one account to another is easy until:
- two withdrawals of $800 and $600 hit a $1,000 account at the same moment;
- a client times out and retries the same transfer 100 times;
- the process crashes after debiting one account but before crediting the other;
- the bank's statement disagrees with your books.

LedgerGuard shows how a financial system prevents each of these failures, using database transactions, row-level locking, persistent idempotency, a double-entry ledger and a transactional outbox.

## Key features

- **Genuine double-entry ledger.** Every posting writes balanced debit and credit entries. A deferred PostgreSQL trigger rejects any unbalanced journal at COMMIT, even one written by raw SQL.
- **Concurrency-safe posting.** `SELECT … FOR UPDATE` on balance rows, taken in `account_id` order to avoid deadlocks, with automatic retry of transient failures.
- **Persistent idempotency.** Keys are claimed with a unique constraint in the *same* transaction as the money movement. In tests, 100 concurrent duplicates produce one transfer.
- **Atomic operations.** The transaction header, journal entries, balance projections, audit record, outbox event and idempotency result all commit together or not at all.
- **Manual-approval queue.** Withdrawals and transfers above a configurable threshold (default $10,000.00) that pass every other rule wait as `PENDING_APPROVAL` with no journal entries. An approver who did not initiate them approves (it posts then, after the funds and limit checks run again under the locks) or rejects with a note. Concurrent decisions resolve to exactly one; the database refuses self-approval and illegal transitions too.
- **Reversals, never edits.** Posted entries are append-only (enforced by a trigger). Corrections are compensating journal transactions, at most one per original, with separation of duties.
- **Integrity verification.** One endpoint recomputes every balance from the ledger and checks every invariant inside one consistent snapshot. Projections can be rebuilt from the ledger.
- **Transactional outbox.** Events commit with the ledger change and are published with retry and backoff (at-least-once, consumer de-duplication).
- **RBAC.** Viewer, operator, approver, auditor and admin roles, enforced server-side. Errors are RFC 9457 Problem Details, and every request carries a correlation ID.
- **Reconciliation.** Upload a synthetic bank or custodian statement (CSV). A deterministic matcher compares it with the ledger, read from one consistent snapshot, and flags each discrepancy: missing lines on either side, amount, currency or type mismatches, duplicates. People then work the exceptions through an audited workflow. Reconciliation never edits the books.
- **Simulation Lab.** A UI that runs the failure scenarios live and shows what actually happened: concurrent withdrawals, duplicate submissions, mid-posting failure, broker outage, and reconciliation with planted discrepancies.
- **Measured performance.** EXPLAIN ANALYZE study on 1 million generated transactions, and k6 load tests in CI that fail on any broken invariant. See [docs/performance.md](docs/performance.md).

## Screenshots

Captured by the Playwright end-to-end tests against the real stack in CI. The data was created by those tests.

| Simulation Lab | Reconciliation |
| --- | --- |
| ![Simulation Lab](docs/screenshots/06-simulation-lab.png) | ![Reconciliation](docs/screenshots/09-reconciliation.png) |
| **Overview** | **Transaction journal** |
| ![Overview](docs/screenshots/01-overview.png) | ![Transaction detail](docs/screenshots/04-transaction-detail.png) |

More in [docs/screenshots/](docs/screenshots/).

## Architecture

A modular monolith (Spring Boot 3.5, Java 21) on PostgreSQL 16, with a React + TypeScript operations dashboard. See [ARCHITECTURE.md](ARCHITECTURE.md) for diagrams, the accounting model, the invariant matrix, transaction boundaries, the locking strategy and the outbox design.

```mermaid
flowchart LR
    UI[React dashboard] --> NGINX[nginx] --> API[Spring Boot API]
    API --> PG[(PostgreSQL 16)]
    API -. outbox publisher .-> BROKER[(simulated broker)]
```

| Layer | Technology |
| --- | --- |
| Backend | Java 21, Spring Boot 3.5 (Web, Security, Validation, JDBC, Actuator), Flyway, springdoc-openapi |
| Database | PostgreSQL 16: constraints, deferred triggers, row locks, partial indexes |
| Frontend | React 19, TypeScript, Vite, Tailwind CSS, Recharts, lucide-react |
| Testing | JUnit 5, AssertJ, MockMvc, Testcontainers (real PostgreSQL), Vitest, Playwright, k6, SQL-level concurrency script |
| Ops | Docker, Docker Compose, GitHub Actions, Micrometer, Prometheus, Grafana (provisioned dashboard), structured (ECS) logs |

## Quick start (Docker)

```bash
cp .env.example .env          # then set your own passwords
docker compose up --build
```

- Dashboard: <http://localhost:3000>. Sign in as `operator`, `approver`, `viewer`, `auditor` or `admin`, using `LEDGERGUARD_DEMO_PASSWORD` from your `.env`.
- API docs: <http://localhost:8080/swagger-ui.html>
- Health: <http://localhost:8080/actuator/health>

Optional monitoring: `docker compose --profile observability up --build` also starts Prometheus (<http://localhost:9090>) and Grafana (<http://localhost:3001>, user `admin`, password `GRAFANA_ADMIN_PASSWORD`), with a provisioned **LedgerGuard Operations** dashboard covering throughput, latency percentiles, business rejections vs technical errors, the DB pool, JVM, outbox and reconciliation.

## Local development

```bash
# Database
docker compose up -d postgres

# Backend (Java 21, Maven)
cd backend
export LEDGERGUARD_DB_PASSWORD=... LEDGERGUARD_DEMO_PASSWORD=... LEDGERGUARD_SIMULATION_ENABLED=true
mvn spring-boot:run

# Frontend (Node 22)
cd frontend && npm install && npm run dev     # http://localhost:5173, proxies /api to :8080
```

## API

See [docs/api-examples.md](docs/api-examples.md) for curl examples of every endpoint. Main endpoints:

| Method | Path | Role |
| --- | --- | --- |
| POST | `/api/v1/accounts` | OPERATOR |
| GET | `/api/v1/accounts`, `/{id}`, `/{id}/balance`, `/{id}/entries` | VIEWER |
| PATCH | `/api/v1/accounts/{id}/status` | ADMIN |
| POST | `/api/v1/transactions/deposits`, `/withdrawals`, `/transfers` (Idempotency-Key) | OPERATOR |
| POST | `/api/v1/transactions/{id}/reversals` (Idempotency-Key) | APPROVER |
| POST | `/api/v1/transactions/{id}/approval`, `/{id}/rejection` (Idempotency-Key; rejection needs a note) | APPROVER, not the initiator |
| GET | `/api/v1/transactions`, `/api/v1/transactions/{id}` | VIEWER |
| GET | `/api/v1/ledger/entries`, `/api/v1/ledger/integrity` | VIEWER |
| POST | `/api/v1/ledger/projections/rebuild` | ADMIN |
| GET | `/api/v1/reports/overview` | VIEWER |
| GET | `/api/v1/audit-events` | AUDITOR, ADMIN |
| POST | `/api/v1/reconciliation/runs` (multipart CSV) | OPERATOR |
| GET | `/api/v1/reconciliation/runs`, `/runs/{id}`, `/exceptions` | VIEWER |
| PATCH | `/api/v1/reconciliation/exceptions/{id}` (closing requires a note) | OPERATOR |
| POST | `/api/v1/simulations/*` (only when enabled) | OPERATOR |

**Response semantics.** `201` means posted. `202` means the request is valid but above the review threshold, so it is `PENDING_APPROVAL` and nothing has been posted. `422` means a business rejection, which is recorded with a reason. A retry with the same key returns the original response with `Idempotent-Replayed: true`. Reusing a key with a different payload returns `422 IDEMPOTENCY_KEY_REUSED`.

## Testing

```bash
cd backend && mvn verify                 # unit + integration tests (needs Docker for Testcontainers)
cd frontend && npm run lint && npm run typecheck && npm test && npm run build
PGHOST=localhost PGUSER=postgres PGPASSWORD=... ./scripts/verify-db-concurrency.sh   # SQL-level proof (disposable DB)

# Against a running stack (docker compose up)
LEDGERGUARD_DEMO_PASSWORD=... ./scripts/smoke-test.sh http://localhost:3000         # 41 API checks through nginx
cd e2e && npm ci && npx playwright install chromium && LEDGERGUARD_DEMO_PASSWORD=... npx playwright test
docker run --rm --network host -v "$PWD/load-tests:/scripts" -e LEDGERGUARD_DEMO_PASSWORD=... grafana/k6 run /scripts/ledgerguard.js
```

| Suite | What it proves |
| --- | --- |
| `ConcurrencyIntegrationTest` | $800/$600 race on $1,000 (×5); 50 concurrent withdrawals never overdraw; 120 random transfers preserve total value; opposite-direction transfers don't deadlock |
| `IdempotencyIntegrationTest` | 100 concurrent duplicates produce 1 transfer; replay over HTTP; key reuse rejected; per-client scope; rejections replayed |
| `RollbackIntegrationTest` | Failure after the first entry leaves no trace; the same key can be retried |
| `DatabaseConstraintIntegrationTest` | Unbalanced journal rejected at COMMIT; entries and audit append-only; negative balances and illegal status changes blocked |
| `ApprovalIntegrationTest` | Threshold boundary; approve posts at approval time; reject needs a note; self-approval refused; 10 concurrent approve/reject attempts decide once; funds re-checked at approval; replayed approval; DB refuses self-approval and illegal transitions; HTTP roles |
| `ReversalIntegrationTest` | Compensating entries; reversal at most once (also under 10-way concurrency); separation of duties |
| `SecurityIntegrationTest` | 401/403 per role, Problem Details, correlation IDs, validation errors |
| `OutboxIntegrationTest` | Broker outage does not affect posting; events recover; duplicates ignored; a backlog larger than one batch drains in one run |
| `QueryRewriteIntegrationTest` | The `UNION ALL` account filter and the 14-day report return the same results as the original queries |
| `IntegrityIntegrationTest` | Projection drift detected and rebuilt from the ledger |
| `SimulationIntegrationTest` | Simulation Lab scenarios end-to-end over HTTP |
| `ReconciliationIntegrationTest` + matcher/parser unit tests | Every planted discrepancy found, ledger untouched, workflow rules, DB trigger, RBAC |
| `CachingAuthenticationProviderTest` | Credential cache: TTL, bounds, wrong passwords always re-checked |
| Playwright (`e2e/`) | 8 browser journeys on the real stack: sign-in, transfers, journal, integrity, every simulation, reconciliation, reversal, manual approval, audit, role-based navigation, Grafana |
| `scripts/smoke-test.sh` | 41 API checks through nginx on the real stack |
| k6 (`load-tests/`) | Mixed load, hot-account contention and duplicate storms; fails on any technical error or invariant violation |

### Verification status

| Check | Where | Status |
| --- | --- | --- |
| Java: unit + Testcontainers integration tests | CI `backend` job | **Passing** (132 tests, 0 failures, 0 skipped) |
| Full stack: smoke test (41 checks) + Playwright journeys | CI `e2e` job (`docker compose up`) | **Passing** |
| Prometheus scraping + Grafana dashboard (every panel query evaluates) | CI `e2e` job (`--profile observability`) | **Passing** |
| k6 load test with invariant checks | CI `load` job (manual dispatch) | **Passing** ([run 46754088508](https://github.com/kevinnngoo/ledgerguard/actions/runs/46754088508)) |
| SQL-level locking and idempotency proof | CI `database` job | **Passing** |
| Frontend lint, typecheck, unit tests, build | CI `frontend` job | **Passing** |
| EXPLAIN ANALYZE study (1M transactions) | local PostgreSQL 16 | Measured ([docs/performance.md](docs/performance.md)) |

## Measured results

All from [docs/case-studies.md](docs/case-studies.md) and [docs/performance.md](docs/performance.md); none are estimates.

| What | Result |
| --- | --- |
| 25 concurrent $100 withdrawals from $1,000, **no lock** | 25 approved, $2,500 paid out |
| Same, with `SELECT … FOR UPDATE` | exactly 10 approved |
| 100 concurrent requests with one idempotency key | 1 executed, 99 replayed |
| 24h outgoing-limit risk query (inside the lock), 1M transactions | 1.608 ms → **0.086 ms** with a partial index (V3) |
| k6 on a 4-vCPU CI runner: 100 transfers/s + 100 reads/s | transfer p50 **3.5 ms**, p99 182.8 ms; 0 technical errors (was p50 7.6 s before caching BCrypt checks) |
| k6: 50 VUs hammering one $1,000 account with $1 withdrawals | ~300–455 req/s on one locked row (two runs), exactly 1,000 posted, final balance $0.00 |

## Known limitations

- Single currency (USD). No FX, no multi-currency journals.
- No manual-approval queue yet (see [ROADMAP.md](ROADMAP.md)).
- Reconciliation covers deposits and withdrawals (external money movement); internal transfers are not reconciled.
- Load numbers come from a shared 4-vCPU CI runner, not production hardware.
- Successful credential checks are cached for 5 minutes, so a password change takes effect only after that delay.
- Demo authentication (HTTP Basic, five shared-password users). A real deployment would use an identity provider.
- The outbox broker and its de-duplicating consumer are in-process and in-memory. Kafka is deliberately deferred ([ADR 0006](docs/adr/0006-transactional-outbox-and-kafka-timing.md)).
- Every deposit and withdrawal locks the single clearing account, which is a throughput bottleneck by design for now.
- The audit trail is append-only through the application, but it is not tamper-proof against a database superuser.
- Idempotency records are never purged.

## Documentation map

- [ARCHITECTURE.md](ARCHITECTURE.md): diagrams, invariants, locking, idempotency, outbox, security
- [docs/adr/](docs/adr): architecture decision records
- [docs/case-studies.md](docs/case-studies.md): measured engineering case studies
- [docs/performance.md](docs/performance.md): EXPLAIN ANALYZE study and k6 load results
- [LEARNING_GUIDE.md](LEARNING_GUIDE.md): every concept mapped to the code, with exercises
- [INTERVIEW_GUIDE.md](INTERVIEW_GUIDE.md): how to explain the system, with hard questions
- [ROADMAP.md](ROADMAP.md), [BACKLOG.md](BACKLOG.md), [CLAUDE.md](CLAUDE.md)

## How this was built

LedgerGuard was implemented with substantial AI assistance (Claude) from a detailed specification written by the author. The author owns the design goals and the verification standard. The author also commits to reviewing the code, running the tests, and being able to explain every decision; the learning and interview guides exist for exactly that purpose.
