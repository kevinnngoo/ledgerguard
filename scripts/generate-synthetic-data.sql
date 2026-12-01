-- Synthetic dataset generator for query-plan and load studies.
--
--   psql -d <disposable db> -v accounts=1000 -v transactions=100000 -f scripts/generate-synthetic-data.sql
--
-- Generates set-based, INVARIANT-PRESERVING data directly in SQL:
--   * `accounts` customer LIABILITY accounts, each funded by one $1,000,000.00 deposit from clearing
--   * the remaining transactions are transfers of $0.01-$100.00 between random distinct accounts,
--     spread over the last 90 days; ~5% are recorded as REJECTED (no journal entries)
--   * every posted transaction gets exactly one DEBIT and one CREDIT entry of equal amount
--   * balance projections are recomputed from the ledger at the end
-- Funding is far larger than any account's possible outgoing total, so no balance goes negative.
-- Run ONLY against a disposable database; it adds rows to the ledger tables.
\set ON_ERROR_STOP on
\timing on

BEGIN;

CREATE TEMP TABLE gen_accounts ON COMMIT DROP AS
SELECT i, gen_random_uuid() AS id
  FROM generate_series(1, :accounts) AS i;
CREATE INDEX ON gen_accounts (i);

INSERT INTO accounts (id, account_number, name, account_type, normal_balance, currency, status, owner_reference)
SELECT id, 'GEN-' || lpad(i::text, 8, '0'), 'Synthetic customer ' || i, 'LIABILITY', 'CREDIT', 'USD', 'ACTIVE', 'synthetic'
  FROM gen_accounts;

INSERT INTO account_balances (account_id, balance, allow_negative)
SELECT id, 0, FALSE FROM gen_accounts;

-- Funding deposits, 90 days ago.
CREATE TEMP TABLE gen_tx ON COMMIT DROP AS
SELECT gen_random_uuid() AS id,
       'GD-' || i AS reference,
       'DEPOSIT'::varchar AS type,
       'POSTED'::varchar AS status,
       1000000.00::numeric(19, 2) AS amount,
       NULL::uuid AS source,
       a.id AS destination,
       now() - interval '90 days' AS created_at
  FROM gen_accounts a;

-- Transfers between distinct random accounts.
-- random() is evaluated per row in the select list; di never equals si because the offset is 1..N-1.
INSERT INTO gen_tx
SELECT gen_random_uuid(),
       'GT-' || r.n,
       'TRANSFER',
       CASE WHEN r.reject < 0.05 THEN 'REJECTED' ELSE 'POSTED' END,
       round((0.01 + r.amt * 99.99)::numeric, 2),
       s.id,
       d.id,
       now() - (r.age * interval '90 days')
  FROM (SELECT n,
               1 + floor(random() * :accounts)::int AS si,
               1 + floor(random() * (:accounts - 1))::int AS off,
               random() AS reject, random() AS amt, random() AS age
          FROM generate_series(1, greatest(:transactions - :accounts, 0)) AS n) r
  JOIN gen_accounts s ON s.i = r.si
  JOIN gen_accounts d ON d.i = 1 + ((r.si - 1 + r.off) % :accounts);

INSERT INTO transactions (id, reference, type, status, amount, currency, source_account_id, destination_account_id,
                          description, rejection_code, rejection_reason, initiated_by, created_at, posted_at)
SELECT id, reference, type, status, amount, 'USD', source, destination, 'synthetic',
       CASE WHEN status = 'REJECTED' THEN 'DAILY_OUTGOING_LIMIT' END,
       CASE WHEN status = 'REJECTED' THEN 'Synthetic rejection' END,
       'generator', created_at,
       CASE WHEN status = 'POSTED' THEN created_at END
  FROM gen_tx;

-- Exactly one debit and one credit per posted transaction.
INSERT INTO journal_entries (transaction_id, account_id, direction, amount, currency, posted_at)
SELECT id, coalesce(source, '00000000-0000-0000-0000-000000000001'::uuid), 'DEBIT', amount, 'USD', created_at
  FROM gen_tx WHERE status = 'POSTED'
UNION ALL
SELECT id, destination, 'CREDIT', amount, 'USD', created_at
  FROM gen_tx WHERE status = 'POSTED'
 ORDER BY 1;

-- Set-wise balance check before COMMIT (the deferred trigger re-checks every entry at COMMIT too).
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM journal_entries e JOIN gen_tx g ON g.id = e.transaction_id
                GROUP BY e.transaction_id
               HAVING SUM(CASE WHEN e.direction = 'DEBIT' THEN e.amount ELSE -e.amount END) <> 0) THEN
        RAISE EXCEPTION 'generator produced an unbalanced journal';
    END IF;
END $$;

-- Projections from the authoritative ledger.
UPDATE account_balances b
   SET balance = x.ledger, entry_count = x.n, updated_at = now()
  FROM (SELECT a.id,
               COALESCE(SUM(CASE WHEN e.direction = a.normal_balance THEN e.amount ELSE -e.amount END), 0) AS ledger,
               count(e.id) AS n
          FROM accounts a LEFT JOIN journal_entries e ON e.account_id = a.id
         WHERE a.id IN (SELECT id FROM gen_accounts) OR a.id = '00000000-0000-0000-0000-000000000001'
         GROUP BY a.id) x
 WHERE b.account_id = x.id;

COMMIT;

ANALYZE accounts;
ANALYZE account_balances;
ANALYZE transactions;
ANALYZE journal_entries;

SELECT (SELECT count(*) FROM transactions) AS transactions,
       (SELECT count(*) FROM journal_entries) AS journal_entries,
       (SELECT count(*) FROM accounts) AS accounts,
       pg_size_pretty(pg_database_size(current_database())) AS database_size;
