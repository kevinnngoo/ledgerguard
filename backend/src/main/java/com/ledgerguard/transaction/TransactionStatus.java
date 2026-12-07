package com.ledgerguard.transaction;

/**
 * Transaction state machine.
 * <pre>
 *   (request) --validation/risk/funds fail--> REJECTED          (committed, no journal entries)
 *   (request) --posted atomically----------> POSTED            (committed with balanced entries)
 *   (request) --above review threshold-----> PENDING_APPROVAL  (committed, no journal entries)
 *   PENDING_APPROVAL --approved, rules pass--> POSTED          (entries written at approval time)
 *   PENDING_APPROVAL --rejected, or a rule fails at approval--> REJECTED
 *   POSTED    --compensating reversal-------> REVERSED          (original entries untouched)
 * </pre>
 * Technical failures (e.g. database errors) roll back completely and leave NO transaction row;
 * the client retries with the same Idempotency-Key. There is deliberately no RECEIVED/VALIDATING
 * state: posting is synchronous, so a transaction is never visible before its outcome is committed.
 * PENDING_APPROVAL is an outcome too: the request is complete, and a separate person decides later.
 * The legal transitions are also enforced by a database trigger (V6__manual_approval.sql).
 */
public enum TransactionStatus {
    PENDING_APPROVAL,
    POSTED,
    REJECTED,
    REVERSED
}
