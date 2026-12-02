-- The 14-day volume report (ReportController) needs only created_at, status and amount for the
-- window. Covering those columns lets it run as an index-only scan instead of visiting every
-- transaction row in the window (docs/performance.md, "Report and account-list rewrites").
-- It replaces the plain created_at index, which still serves ORDER BY created_at DESC listings.
--
-- Plain CREATE INDEX (not CONCURRENTLY): Flyway runs this in a transaction and the demo database
-- is small. On a large live table, build CONCURRENTLY in a non-transactional migration.
DROP INDEX ix_transactions_created_at;
CREATE INDEX ix_transactions_created_at ON transactions (created_at DESC) INCLUDE (status, amount);
