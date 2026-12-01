#!/usr/bin/env bash
# EXPLAIN ANALYZE study of LedgerGuard's hot queries, with and without their indexes.
#
#   PGDATABASE=<db loaded by generate-synthetic-data.sql> ./scripts/query-plan-study.sh > results.md
#
# For each query and index configuration: 1 warm-up run, then RUNS measured runs of
# EXPLAIN (ANALYZE, BUFFERS); reports the median "Execution Time" and the top plan node.
# Warm-cache numbers on whatever machine runs it. It DROPS and RE-CREATES secondary indexes,
# so run it only against a disposable database.
set -euo pipefail
RUNS=${RUNS:-7}
P="psql -X -qAt -v ON_ERROR_STOP=1"
PLANS=${PLANS_DIR:-/tmp/ledgerguard-plans}
mkdir -p "$PLANS"

ACCOUNT=$($P -c "SELECT id FROM accounts WHERE account_number = 'GEN-00000500'")
[ -n "$ACCOUNT" ] || { echo "No synthetic data found (run generate-synthetic-data.sql first)" >&2; exit 1; }
# Make the 24h risk query meaningful: give the sample account recent outgoing activity.
RECENT=$($P -c "SELECT count(*) FROM transactions WHERE source_account_id = '$ACCOUNT' AND posted_at >= now() - interval '24 hours'")

declare -A Q
Q[history]="SELECT * FROM journal_entries WHERE account_id = '$ACCOUNT' ORDER BY id DESC LIMIT 50 OFFSET 0"
Q[history_count]="SELECT count(*) FROM journal_entries WHERE account_id = '$ACCOUNT'"
Q[account_transactions]="SELECT * FROM transactions WHERE (source_account_id = '$ACCOUNT' OR destination_account_id = '$ACCOUNT') ORDER BY created_at DESC, reference DESC LIMIT 20 OFFSET 0"
Q[daily_outgoing]="SELECT COALESCE(SUM(amount), 0) FROM transactions WHERE source_account_id = '$ACCOUNT' AND type IN ('WITHDRAWAL', 'TRANSFER') AND status = 'POSTED' AND posted_at >= now() - interval '24 hours'"
Q[latest_transactions]="SELECT * FROM transactions ORDER BY created_at DESC, reference DESC LIMIT 20 OFFSET 0"
Q[dashboard_counts]="SELECT count(*) FILTER (WHERE status = 'POSTED'), count(*) FILTER (WHERE status = 'REJECTED'), COALESCE(SUM(amount) FILTER (WHERE status IN ('POSTED','REVERSED') AND type <> 'REVERSAL'), 0) FROM transactions"
Q[integrity_unbalanced]="SELECT transaction_id FROM journal_entries GROUP BY transaction_id, currency HAVING SUM(CASE WHEN direction = 'DEBIT' THEN amount ELSE -amount END) <> 0 LIMIT 100"

measure() { # label query-key
  local label=$1 key=$2 times=() plan top
  $P -c "EXPLAIN (ANALYZE, BUFFERS) ${Q[$key]}" >/dev/null
  for _ in $(seq "$RUNS"); do
    plan=$($P -c "EXPLAIN (ANALYZE, BUFFERS) ${Q[$key]}")
    times+=("$(echo "$plan" | sed -n 's/^Execution Time: \([0-9.]*\) ms$/\1/p')")
  done
  echo "$plan" > "$PLANS/${key}__${label// /_}.txt"
  top=$(echo "$plan" | grep -E -o '(Seq Scan|Parallel Seq Scan|Index Scan Backward|Index Scan|Index Only Scan|Bitmap Heap Scan|Incremental Sort|Sort|HashAggregate|GroupAggregate|Finalize Aggregate|Aggregate|Limit)( on [a-z_]+)?( using [a-z_]+)?' | grep -v '^Limit$' | awk '!seen[$0]++' | head -2 | awk 'BEGIN{ORS=""} {if (NR > 1) print " → "; print}')
  local median
  median=$(printf '%s\n' "${times[@]}" | sort -n | awk '{a[NR]=$1} END {print a[int((NR+1)/2)]}')
  printf '| %s | %s | %s ms | %s |\n' "$key" "$label" "$median" "$top"
}

drop_secondary() {
  $P -c "DROP INDEX IF EXISTS ix_journal_entries_account, ix_transactions_source, ix_transactions_destination, ix_transactions_created_at, ix_transactions_outgoing_posted"
}
create_v1() {
  $P -c "CREATE INDEX IF NOT EXISTS ix_journal_entries_account ON journal_entries (account_id, id DESC)"
  $P -c "CREATE INDEX IF NOT EXISTS ix_transactions_created_at ON transactions (created_at DESC)"
  $P -c "CREATE INDEX IF NOT EXISTS ix_transactions_source ON transactions (source_account_id, created_at DESC)"
  $P -c "CREATE INDEX IF NOT EXISTS ix_transactions_destination ON transactions (destination_account_id, created_at DESC)"
  $P -c "ANALYZE transactions; ANALYZE journal_entries"
}
create_outgoing() {
  $P -c "CREATE INDEX IF NOT EXISTS ix_transactions_outgoing_posted ON transactions (source_account_id, posted_at) WHERE status = 'POSTED' AND type IN ('WITHDRAWAL', 'TRANSFER')"
  $P -c "ANALYZE transactions"
}

echo "Dataset: $($P -c "SELECT count(*) FROM transactions") transactions, $($P -c "SELECT count(*) FROM journal_entries") journal entries, $($P -c "SELECT count(*) FROM accounts") accounts; $($P -c "SELECT pg_size_pretty(pg_database_size(current_database()))")"
echo "Sample account GEN-00000500: $($P -c "SELECT count(*) FROM journal_entries WHERE account_id = '$ACCOUNT'") entries, $RECENT outgoing transfers in the last 24h"
echo "Server: $($P -c "SHOW server_version"), shared_buffers=$($P -c "SHOW shared_buffers"), work_mem=$($P -c "SHOW work_mem"); median of $RUNS warm runs"
echo
echo "| Query | Indexes | Median execution | Plan |"
echo "| --- | --- | --- | --- |"

drop_secondary
$P -c "ANALYZE transactions; ANALYZE journal_entries"
for k in history history_count account_transactions daily_outgoing latest_transactions; do measure "none (PK only)" "$k"; done

create_v1
for k in history history_count account_transactions daily_outgoing latest_transactions dashboard_counts integrity_unbalanced; do measure "V1 indexes" "$k"; done

create_outgoing
measure "V1 + partial outgoing index" daily_outgoing

# Write cost of the extra index: insert 20k posted transfers with and without it (rolled back).
write_cost() {
  local start end
  start=$(date +%s%N)
  $P -c "BEGIN; INSERT INTO transactions (id, reference, type, status, amount, currency, source_account_id, destination_account_id, initiated_by, created_at, posted_at)
         SELECT gen_random_uuid(), 'WC-' || n, 'TRANSFER', 'POSTED', 1, 'USD', '$ACCOUNT', (SELECT id FROM accounts WHERE account_number = 'GEN-00000501'), 'study', now(), now()
           FROM generate_series(1, 20000) n; ROLLBACK;" >/dev/null
  end=$(date +%s%N)
  echo $(( (end - start) / 1000000 ))
}
W1=$(write_cost); W1b=$(write_cost)
$P -c "DROP INDEX ix_transactions_outgoing_posted"
W0=$(write_cost); W0b=$(write_cost)
echo
echo "Write cost (insert 20,000 transaction headers, rolled back, 2 runs each): without partial index ${W0} / ${W0b} ms; with it ${W1} / ${W1b} ms"
echo "Index sizes: $($P -c "SELECT string_agg(indexrelname || '=' || pg_size_pretty(pg_relation_size(indexrelid)), ', ' ORDER BY indexrelname) FROM pg_stat_user_indexes WHERE relname IN ('transactions','journal_entries')")"
create_outgoing
echo "Plans saved to $PLANS"
