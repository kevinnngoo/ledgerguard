# LedgerGuard architecture

LedgerGuard is a **modular monolith**: one Spring Boot application and one PostgreSQL database, split into packages by business domain. PostgreSQL is the single source of truth, and every financial guarantee is enforced inside a database transaction.

## System

```mermaid
flowchart LR
    UI[React dashboard<br/>Vite + TypeScript] -->|HTTPS JSON<br/>HTTP Basic| NGINX[nginx]
    NGINX -->|/api| APP
    CLI[curl / Postman] --> APP
    subgraph APP[Spring Boot backend]
        direction TB
        SEC[security<br/>RBAC] --> TXN[transaction<br/>service + risk rules]
        TXN --> IDEM[idempotency]
        TXN --> LEDGER[ledger<br/>posting engine]
        TXN --> AUDIT[audit]
        TXN --> OUTBOX[outbox writer]
        ACC[account] --> LEDGER
        PUB[outbox publisher<br/>scheduled] --> BROKER[(simulated broker)]
        SIM[simulation lab] --> TXN
    end
    APP --> PG[(PostgreSQL 16)]
    PUB --> PG
```

| Package | Responsibility |
| --- | --- |
| `account` | Account lifecycle (ACTIVE ⇄ FROZEN → CLOSED), creation, balance view |
| `ledger` | Journal entries, row locking, posting engine, integrity checks, projection rebuild |
| `transaction` | Deposits, withdrawals, transfers, reversals, risk rules, transaction queries |
| `idempotency` | Persistent idempotency keys with request fingerprints |
| `audit` | Append-only audit trail written in the same DB transaction as the action |
| `outbox` | Transactional outbox, publisher with backoff, simulated broker and idempotent consumer |
| `security` | HTTP Basic, five demo roles, server-side authorization |
| `reconciliation` | CSV ingestion of external statements, deterministic matcher, exception workflow |
| `simulation` | Simulation Lab scenarios and per-thread failure injection (disabled by default) |
| `reporting` | Dashboard figures computed from live data |
| `common` | Money rules, Problem Details errors, correlation IDs, transaction runner with retry |

Controllers hold no financial logic. They validate input, take the principal, and call a service.

## Accounting model

The books are kept **from the institution's point of view**:

| Account | Type | Normal balance | Increases with |
| --- | --- | --- | --- |
| Customer cash account | LIABILITY (money owed to the customer) | CREDIT | credit |
| `SYS-CLEARING-USD` (simulated external clearing) | ASSET | DEBIT | debit |

| Operation | Debit | Credit |
| --- | --- | --- |
| Deposit $X | Clearing (asset ↑) | Customer (liability ↑) |
| Withdrawal $X | Customer (liability ↓) | Clearing (asset ↓) |
| Transfer $X A→B | A (liability ↓) | B (liability ↑) |
| Reversal | every original entry with its direction flipped | |

Debit and credit are not "minus" and "plus". `LockedBalance.deltaFor(leg)` turns a leg into a signed change using the account's normal balance.

## Data model

```mermaid
erDiagram
    accounts ||--|| account_balances : "projection"
    accounts ||--o{ journal_entries : "posted to"
    transactions ||--o{ journal_entries : "has 0 or 2+"
    transactions |o--o| transactions : "reverses (UNIQUE)"
    transactions |o--o{ idempotency_records : "result of"
    accounts {
        uuid id PK
        varchar account_number UK
        varchar account_type
        varchar normal_balance
        char currency
        varchar status
        bool allow_negative
    }
    account_balances {
        uuid account_id PK
        numeric balance "CHECK allow_negative OR balance >= 0"
        bigint entry_count
    }
    transactions {
        uuid id PK
        varchar reference UK
        varchar type
        varchar status "PENDING_APPROVAL | POSTED | REJECTED | REVERSED"
        numeric amount "CHECK > 0"
        uuid reverses_transaction_id UK
        varchar initiated_by
        varchar decided_by "CHECK <> initiated_by"
    }
    journal_entries {
        bigint id PK
        uuid transaction_id FK
        uuid account_id FK
        varchar direction
        numeric amount "CHECK > 0"
        char currency "FK (account_id, currency)"
    }
    idempotency_records {
        varchar client_id "UNIQUE (client_id, key)"
        varchar idempotency_key
        char request_hash
        int response_status
        jsonb response_body
    }
```

Also: `audit_events` (append-only), `outbox_events` (with a partial index on unpublished rows), and the reconciliation tables `reconciliation_runs`, `external_transaction_records` and `reconciliation_exceptions` (V4).

## Invariants and where each is enforced

| # | Invariant | Application | Database |
| --- | --- | --- | --- |
| 1 | Every journal transaction balances | `PostingEngine.requireBalanced` | Deferred constraint trigger `trg_journal_balanced` (checked at COMMIT) |
| 2 | Entries reference valid accounts in the same currency | lock query validates existence | FK `(account_id, currency) → accounts(id, currency)` |
| 3 | Amounts are positive | `Money.requireValidAmount` | `CHECK (amount > 0)` on entries and transactions |
| 4 | Unsupported currencies rejected | `Money.requireSupportedCurrency` | `CHECK (currency IN ('USD'))` |
| 5 | Posted entries are immutable | no update/delete code paths | `BEFORE UPDATE/DELETE/TRUNCATE` trigger |
| 6 | Corrections are new entries | reversal service | `reverses_transaction_id` link + status trigger |
| 7 | Projections agree with the ledger | updated in the same transaction | integrity check + rebuild endpoint |
| 8 | No unauthorized negative balance | funds check under row lock | `CHECK (allow_negative OR balance >= 0)` |
| 9 | No partial transfer | one DB transaction per operation | atomic commit + deferred balance trigger |
| 10 | No duplicate idempotent effect | idempotency claim in same transaction | `UNIQUE (client_id, idempotency_key)` |
| — | One reversal per transaction | row lock on the original | `UNIQUE (reverses_transaction_id)` |
| — | Only POSTED → REVERSED, PENDING_APPROVAL → POSTED and PENDING_APPROVAL → REJECTED transitions | service checks | `trg_transactions_guard_update` (V6) |
| — | Nobody decides a transaction they initiated | `TransactionService.lockPendingForDecision` | `CHECK (decided_by <> initiated_by)` |
| — | A pending transaction has no ledger effect | entries written only at approval | `CHECK ((status IN ('POSTED','REVERSED')) = (posted_at IS NOT NULL))` + integrity check |

`GET /api/v1/ledger/integrity` re-verifies 1, 7, 8, 9 and 10 from the ledger in one REPEATABLE READ snapshot.

## Transfer: transaction boundary and locking

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant S as TransactionService
    participant DB as PostgreSQL
    C->>S: POST /transfers (Idempotency-Key: K)
    S->>DB: BEGIN (READ COMMITTED)
    S->>DB: INSERT idempotency_records (client,K) ON CONFLICT DO NOTHING
    alt key already committed
        DB-->>S: no row
        S->>DB: SELECT stored response
        S-->>C: original status + body (Idempotent-Replayed: true)
    else key claimed
        S->>DB: SELECT ... FROM account_balances WHERE id IN (A,B) ORDER BY id FOR UPDATE
        S->>DB: SELECT accounts (fresh status after lock)
        S->>S: risk rules + funds check against locked balance
        alt business rejection
            S->>DB: INSERT transaction (REJECTED, reason)
        else allowed
            S->>DB: INSERT transaction (POSTED)
            S->>DB: INSERT 2 journal_entries
            S->>DB: UPDATE account_balances (both)
        end
        S->>DB: INSERT audit_events, outbox_events
        S->>DB: UPDATE idempotency_records SET response
        S->>DB: COMMIT (deferred balance trigger runs here)
        S-->>C: 201 POSTED or 422 REJECTED
    end
```

**Locking strategy.** This is pessimistic, row-level locking on `account_balances`, which is the row every posting must update anyway.
- Locks are taken in `account_id` order. A→B and B→A therefore both lock the same row first, so they queue instead of deadlocking.
- Account status is re-read after the lock is held. Status changes take the same lock, so a freeze cannot interleave with a posting.
- Transient failures (deadlock `40P01`, serialization failure `40001`) are retried up to 3 times by `TransactionRunner`. This is safe only because a failed attempt rolls back completely, idempotency claim included.
- Java `synchronized` is never used for consistency, because it would not protect a second application instance.

**Trade-off: the hot clearing account.** Every deposit and withdrawal locks `SYS-CLEARING-USD`, so they serialize on that one row. That is acceptable for a demo. Production designs shard clearing accounts or post to them asynchronously. See `BACKLOG.md`.

## Idempotency lifecycle

```mermaid
stateDiagram-v2
    [*] --> Claimed: INSERT ... ON CONFLICT DO NOTHING returns id
    Claimed --> Committed: work + store response, COMMIT
    Claimed --> [*]: any failure → ROLLBACK (key disappears, safe to retry)
    Committed --> Committed: same key + same payload → replay stored response
    Committed --> Rejected422: same key + different payload → IDEMPOTENCY_KEY_REUSED
```

Concurrent requests with the same key: PostgreSQL makes the second `INSERT` **wait** on the first transaction's uncommitted unique-index entry. If the first commits, the second sees the row and replays. If the first rolls back, the second inserts and does the work. No "in progress" state ever needs cleaning up.

Keys are scoped per authenticated user (`client_id`). Business rejections are stored and replayed too: a retry returns the original outcome and is not re-evaluated.

## Transactional outbox

```mermaid
sequenceDiagram
    participant T as Posting transaction
    participant DB as PostgreSQL
    participant P as OutboxPublisher (every 1s)
    participant B as Broker
    T->>DB: journal entries + outbox_events row (same COMMIT)
    loop poll
        P->>DB: SELECT ... WHERE published_at IS NULL FOR UPDATE SKIP LOCKED
        P->>B: publish(event)
        alt success
            P->>DB: SET published_at = now()
        else failure
            P->>DB: attempts+1, next_attempt_at = now() + 2^attempts s (cap 60s)
        end
    end
```

- The ledger and its event can never disagree: both commit together or neither does.
- Posting never waits for the broker. A broker outage only delays events.
- Delivery is **at-least-once**: the publisher can crash after publishing but before marking the row. Consumers de-duplicate by `eventId`. The demo consumer de-duplicates in memory; a real one would persist processed IDs. End-to-end exactly-once is **not** claimed.
- `SKIP LOCKED` lets several publisher instances share the table without double-claiming rows.

## Reconciliation

```mermaid
flowchart LR
    CSV[Statement CSV] --> PARSE[Strict parser<br/>whole file rejected on any bad line]
    PARSE --> TX
    subgraph TX[One REPEATABLE READ transaction]
        direction TB
        SNAP[SELECT now: fixes snapshot + cutoff] --> INT[Internal deposits/withdrawals<br/>in period and scope]
        INT --> MATCH[Deterministic matcher]
        MATCH --> WRITE[Run + external lines + exceptions<br/>+ audit + outbox]
    end
    WRITE --> WF[Exception workflow<br/>OPEN → INVESTIGATING → RESOLVED / DISMISSED]
```

**Matching rules**, implemented in `ReconciliationMatcher`, which is a pure function unit-tested without a database:
1. A line whose `external_id` or `transaction_reference` already appeared earlier in the file → `DUPLICATE_EXTERNAL`.
2. A line with a reference → the internal transaction with that reference. The first disagreement in type, currency or amount becomes `TYPE_MISMATCH`, `CURRENCY_MISMATCH` or `AMOUNT_MISMATCH` (difference = external − internal). An unknown reference → `MISSING_INTERNAL`.
3. A line without a reference → the first still-unmatched internal record (by reference) with the same type, amount, currency and date, one-to-one. No match → `MISSING_INTERNAL`.
4. Internal records nothing matched → `MISSING_EXTERNAL`.

**Consistency.** The run's first statement fixes both the snapshot and the cutoff, so every internal record compared comes from one instant. A posting that commits during the run belongs to the next run and cannot show up as a false `MISSING_EXTERNAL`.

**No automatic fixes.** Reconciliation writes only its own tables. Closing an exception requires a note. `RESOLVED` and `DISMISSED` are terminal, a state also enforced by a trigger. Exception rows are locked during an update, and every change is audited. Correcting the books is an ordinary authorized transaction or reversal.

## Manual-approval queue

```mermaid
stateDiagram-v2
    [*] --> REJECTED: a rule fails
    [*] --> POSTED: rules pass, amount <= threshold
    [*] --> PENDING_APPROVAL: rules pass, withdrawal/transfer > threshold
    PENDING_APPROVAL --> POSTED: approver approves, rules pass again
    PENDING_APPROVAL --> REJECTED: approver rejects (note required), or a rule fails at approval
    POSTED --> REVERSED: compensating reversal
```

- **Request (202).** Every rule runs under the balance locks as usual. If all pass and the amount is above `ledgerguard.risk.manual-review-threshold` (default 10,000.00; `LEDGERGUARD_MANUAL_REVIEW_THRESHOLD`), the transaction is committed as `PENDING_APPROVAL` with no journal entries, plus an audit record and a `TransactionPendingApproval` outbox event. Deposits are never held.
- **Decision.** `POST /transactions/{id}/approval` or `/rejection`, by an APPROVER who is not the initiator, with an `Idempotency-Key`. One database transaction: lock the transaction row (this serializes concurrent decisions), check it is still pending, lock the balance rows in `account_id` order, run the account, limit and funds rules again, then either post the entries and set `POSTED` (200) or set `REJECTED` with the rule's code (422). A rejection by the approver is `REJECTED_BY_APPROVER` (200).
- **No funds hold.** Nothing is reserved while a transaction waits, so a smaller withdrawal can still spend the money and the approval is then rejected with `INSUFFICIENT_FUNDS`. A hold would need an "available vs ledger balance" split; see ADR 0008.
- **Idempotency.** Decision requests are idempotent like any mutation, but their idempotency records are not linked to the transaction (`transaction_id` stays NULL): the integrity check counts two records linked to one transaction as a duplicated effect, and a decision does not create a transaction.
- **Queue.** `GET /transactions?status=PENDING_APPROVAL`, served by the partial index `ix_transactions_pending`. The overview shows the count and links to it.

## Security model

| Role | Can |
| --- | --- |
| VIEWER | Read accounts, transactions, ledger, reports, integrity |
| OPERATOR | + create accounts, post deposits/withdrawals/transfers, run reconciliations and work exceptions, run simulations |
| APPROVER | + reverse transactions and approve or reject pending ones (never their own: separation of duties) |
| AUDITOR | + read the audit trail |
| ADMIN | All of the above + freeze/unfreeze/close accounts, rebuild projections, actuator metrics |

- Authentication is stateless HTTP Basic with BCrypt-hashed demo users. The shared password comes from the environment and is never committed.
- CSRF protection is disabled. The API issues no cookies, and a cross-site page cannot attach an `Authorization` header.
- Errors use RFC 9457 Problem Details and never include SQL or stack traces.
- Every response carries `X-Correlation-Id`, which is stored on transactions, audit events and outbox events.

## Failure behaviour

| Failure | Result |
| --- | --- |
| Exception after the first journal entry | Full rollback: no entries, no balance change, no transaction row, no outbox event, no idempotency key |
| Process killed mid-transaction | PostgreSQL rolls back the open transaction; the client retries with the same key |
| Deadlock / serialization failure | Retried up to 3 times, then 503 `RETRY_LATER` (nothing committed) |
| Broker down | Posting unaffected; events stay pending and are retried with backoff |
| Projection drift (e.g. a manual SQL edit) | Integrity check reports it; `POST /ledger/projections/rebuild` recomputes from the ledger under locks |
