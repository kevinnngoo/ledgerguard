# ADR 0008: Manual approval posts at decision time, with no funds hold

**Status:** Accepted (Dec 7, 2026)

## Context
Large outgoing payments usually need a second person (maker-checker). LedgerGuard already has separation of duties for reversals. Phase 6 adds the same control before money leaves a customer account.

## Decision
- Withdrawals and transfers **above** `ledgerguard.risk.manual-review-threshold` (default 10,000.00) that pass every other rule are committed as `PENDING_APPROVAL` with **no journal entries** and HTTP 202. Deposits are never held.
- An APPROVER who is not the initiator approves or rejects with an `Idempotency-Key`. Rejection requires a note.
- **Posting happens at approval time**, inside the normal transaction boundary: lock the transaction row, check it is still pending, lock the balance rows in `account_id` order, re-run the account, limit and funds rules, then post. A failed rule makes the transaction `REJECTED` with that rule's code (422), and the approver is recorded as the decider.
- The same row stays the same transaction: its reference and id do not change when it is approved. `posted_at`, `decided_by`, `decided_at` and `decision_note` are set by one UPDATE.
- The V6 trigger allows only `POSTED → REVERSED`, `PENDING_APPROVAL → POSTED` and `PENDING_APPROVAL → REJECTED`, and lets posting/decision fields change only during a decision. `CHECK (decided_by <> initiated_by)` backs up the separation-of-duties check.
- Idempotency records of decision requests are **not linked** to the transaction, because the integrity check treats two records linked to one transaction as a duplicated effect.

## Alternatives considered
- **Reserve (hold) the funds when the request arrives.** Prevents an approval failing for funds, but needs an "available balance" separate from the ledger balance, a hold table or column, and rules for expiry and release. That is a real feature with its own invariants; it is in the backlog.
- **Post immediately and reverse if the approver rejects.** Money would move before anyone approved it, which defeats the control.
- **A separate `approval_requests` table.** Cleaner history if one transaction could be reviewed several times, but here a transaction is decided exactly once, so columns on `transactions` are simpler and keep one row per money movement.

## Consequences
- A pending transaction can be rejected at approval time with `INSUFFICIENT_FUNDS` if the money was spent while it waited. The UI says so before the approver clicks.
- The 24-hour outgoing limit counts only posted transactions, so it is re-checked at approval time.
- Verified by `ApprovalIntegrationTest` (including 10 concurrent approve/reject attempts → exactly one decision), the smoke test and a Playwright journey.
