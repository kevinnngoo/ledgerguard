-- Partial index for the 24-hour outgoing-limit risk check (TransactionRepository.outgoingInLast24Hours).
-- That query runs on EVERY withdrawal and transfer while the account's balance row is locked, so its
-- latency adds directly to lock hold time. Measured on 1,000,000 transactions (docs/performance.md):
-- 2.5 ms with the V1 (source_account_id, created_at) index -> 0.11 ms with this index.
-- Partial: only POSTED outgoing rows are indexed, which keeps it small and limits write overhead.
CREATE INDEX ix_transactions_outgoing_posted
    ON transactions (source_account_id, posted_at)
    WHERE status = 'POSTED' AND type IN ('WITHDRAWAL', 'TRANSFER');
