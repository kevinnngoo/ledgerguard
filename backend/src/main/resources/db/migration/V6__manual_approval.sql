-- Manual-approval queue (ROADMAP phase 6).
--
-- A withdrawal or transfer above ledgerguard.risk.manual-review-threshold that passes every other
-- rule is stored as PENDING_APPROVAL with NO journal entries. An APPROVER who did not initiate it
-- then approves it (it is posted at that moment, under the usual locks and funds check) or rejects
-- it. Both decisions are one-way: PENDING_APPROVAL -> POSTED or PENDING_APPROVAL -> REJECTED.

-- 'PENDING_APPROVAL' is 16 characters. Widening a VARCHAR is a catalog-only change in PostgreSQL
-- (no table rewrite, no index rebuild).
ALTER TABLE transactions ALTER COLUMN status TYPE VARCHAR(20);

ALTER TABLE transactions DROP CONSTRAINT transactions_status_check;
ALTER TABLE transactions ADD CONSTRAINT ck_tx_status
    CHECK (status IN ('PENDING_APPROVAL', 'POSTED', 'REJECTED', 'REVERSED'));

-- Only money leaving a customer account goes through review.
ALTER TABLE transactions ADD CONSTRAINT ck_tx_pending_type
    CHECK (status <> 'PENDING_APPROVAL' OR type IN ('WITHDRAWAL', 'TRANSFER'));

-- V1 said "posted_at is set unless REJECTED". A pending transaction is not posted either, so the
-- rule becomes: posted_at is set exactly when the transaction has journal entries.
ALTER TABLE transactions DROP CONSTRAINT ck_tx_posted_at;
ALTER TABLE transactions ADD CONSTRAINT ck_tx_posted_at
    CHECK ((status IN ('POSTED', 'REVERSED')) = (posted_at IS NOT NULL));

-- Who decided a pending transaction, when, and why. NULL for transactions that never needed review.
ALTER TABLE transactions
    ADD COLUMN decided_by    VARCHAR(64),
    ADD COLUMN decided_at    TIMESTAMPTZ,
    ADD COLUMN decision_note VARCHAR(255);

ALTER TABLE transactions ADD CONSTRAINT ck_tx_decision_complete
    CHECK ((decided_by IS NULL) = (decided_at IS NULL));
ALTER TABLE transactions ADD CONSTRAINT ck_tx_pending_undecided
    CHECK (status <> 'PENDING_APPROVAL' OR decided_by IS NULL);
-- Separation of duties, enforced by the database as well as by TransactionService.
ALTER TABLE transactions ADD CONSTRAINT ck_tx_decider_not_initiator
    CHECK (decided_by IS NULL OR decided_by <> initiated_by);

-- The approval queue lists pending transactions oldest first. Partial: the queue is tiny compared
-- with the table, and rows leave the index as soon as they are decided.
CREATE INDEX ix_transactions_pending ON transactions (created_at) WHERE status = 'PENDING_APPROVAL';

-- Replaces the V1 guard. Legal status transitions are now:
--   POSTED           -> REVERSED   (compensating reversal)
--   PENDING_APPROVAL -> POSTED     (approved; posted_at and the decision are set in the same UPDATE)
--   PENDING_APPROVAL -> REJECTED   (rejected by an approver, or a rule failed at approval time)
-- Financial fields never change. Posting, rejection and decision fields change only while a
-- pending transaction is being decided.
CREATE OR REPLACE FUNCTION guard_transaction_update() RETURNS trigger AS $$
DECLARE
    deciding BOOLEAN := OLD.status = 'PENDING_APPROVAL' AND NEW.status IN ('POSTED', 'REJECTED');
BEGIN
    IF (NEW.id, NEW.reference, NEW.type, NEW.amount, NEW.currency, NEW.source_account_id,
        NEW.destination_account_id, NEW.reverses_transaction_id, NEW.initiated_by, NEW.created_at)
       IS DISTINCT FROM
       (OLD.id, OLD.reference, OLD.type, OLD.amount, OLD.currency, OLD.source_account_id,
        OLD.destination_account_id, OLD.reverses_transaction_id, OLD.initiated_by, OLD.created_at) THEN
        RAISE EXCEPTION 'Financial fields of transaction % are immutable', OLD.id
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    IF NEW.status IS DISTINCT FROM OLD.status
       AND NOT (OLD.status = 'POSTED' AND NEW.status = 'REVERSED')
       AND NOT deciding THEN
        RAISE EXCEPTION 'Illegal transaction status transition % -> % for %', OLD.status, NEW.status, OLD.id
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    IF NOT deciding
       AND (NEW.posted_at, NEW.rejection_code, NEW.rejection_reason, NEW.decided_by, NEW.decided_at, NEW.decision_note)
           IS DISTINCT FROM
           (OLD.posted_at, OLD.rejection_code, OLD.rejection_reason, OLD.decided_by, OLD.decided_at, OLD.decision_note) THEN
        RAISE EXCEPTION 'Posting and decision fields of transaction % can only change when a pending transaction is decided', OLD.id
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    RETURN NEW;
END
$$ LANGUAGE plpgsql;
