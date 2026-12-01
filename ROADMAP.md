# Roadmap

| Phase | Scope | Status |
| --- | --- | --- |
| 1. Foundation | Repo structure, Spring Boot, React, PostgreSQL, Flyway, Docker Compose, CI, docs | Done (all CI jobs passing) |
| 2. Core ledger | Accounts, BigDecimal rules, double-entry journal, projections, deposits/withdrawals/transfers, validation | Done |
| 3. Transaction integrity | Row locking, retries, idempotency, reversals, concurrency tests, failure injection, integrity checks | Done |
| 4. Operational dashboard | Overview, accounts, transactions, ledger explorer, Simulation Lab | Done |
| 5. Reconciliation & auditing | Audit trail ✔ · CSV ingestion ✔ · deterministic matching ✔ · exception workflow ✔ · reconciliation UI ✔ · simulation ✔ | Done |
| 6. Security | RBAC ✔ · separation of duties on reversals ✔ · manual approval queue · rate limiting · dependency scanning | Partly done |
| 7. Reliability & events | Transactional outbox ✔ · backoff ✔ · consumer de-dup ✔ (in-memory) · persistent consumer · job claiming for reconciliation | Partly done |
| 8. Observability & performance | Micrometer metrics ✔ · ECS logs ✔ · synthetic data generator ✔ · EXPLAIN ANALYZE study ✔ · k6 load tests ✔ · Prometheus + Grafana ✔ | Done |
| 9. Extensions | Kafka, multi-instance test, multi-currency, settlement, trade reconciliation, cloud deploy | Not started; evaluate only after 5–8 |

Next highest-value steps: the **manual-approval queue** (phase 6), then the **clearing-account hotspot** measured before/after with k6, then **token-based auth** to replace the credential cache.
