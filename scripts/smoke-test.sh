#!/usr/bin/env bash
# End-to-end smoke test against a RUNNING stack (docker compose up). Exercises every main flow
# through the public entry point (nginx on :3000 by default) and fails loudly on any mismatch.
#
#   LEDGERGUARD_DEMO_PASSWORD=... ./scripts/smoke-test.sh [base-url]
#
# Creates its own uniquely named accounts; safe to run repeatedly against a demo database.
set -euo pipefail

BASE=${1:-http://localhost:3000}
PW=${LEDGERGUARD_DEMO_PASSWORD:?set LEDGERGUARD_DEMO_PASSWORD}
RUN=$(date +%s)
PASS=0

fail() { echo "FAIL: $*" >&2; exit 1; }
ok() { PASS=$((PASS + 1)); echo "  ok  $*"; }
key() { cat /proc/sys/kernel/random/uuid 2>/dev/null || uuidgen; }

# call USER METHOD PATH [BODY] [IDEMPOTENCY_KEY] -> sets STATUS, BODY_OUT, HEADERS_OUT
call() {
  local user=$1 method=$2 path=$3 body=${4:-} idem=${5:-}
  local args=(-s -u "$user:$PW" -X "$method" -D /tmp/lg_headers -o /tmp/lg_body -w '%{http_code}' -H 'Accept: application/json')
  [ -n "$body" ] && args+=(-H 'Content-Type: application/json' --data "$body")
  [ -n "$idem" ] && args+=(-H "Idempotency-Key: $idem")
  STATUS=$(curl "${args[@]}" "$BASE$path")
  BODY_OUT=$(cat /tmp/lg_body)
  HEADERS_OUT=$(tr -d '\r' < /tmp/lg_headers)
}
expect_status() { [ "$STATUS" = "$1" ] || fail "$2: expected HTTP $1, got $STATUS: $BODY_OUT"; ok "$2 (HTTP $STATUS)"; }
field() { echo "$BODY_OUT" | jq -r "$1"; }

echo "== LedgerGuard smoke test against $BASE (run $RUN)"

STATUS=$(curl -s -o /dev/null -w '%{http_code}' "$BASE/actuator/health")
[ "$STATUS" = 200 ] || fail "health check returned $STATUS"
ok "health endpoint"

call viewer GET /api/v1/accounts
expect_status 200 "viewer can list accounts"
STATUS=$(curl -s -o /dev/null -w '%{http_code}' "$BASE/api/v1/accounts")
[ "$STATUS" = 401 ] || fail "unauthenticated request returned $STATUS"
ok "unauthenticated request rejected (HTTP 401)"

call operator POST /api/v1/accounts "{\"name\":\"Smoke Alice $RUN\"}"
expect_status 201 "create account Alice"
ALICE=$(field .id)
call operator POST /api/v1/accounts "{\"name\":\"Smoke Bob $RUN\"}"
expect_status 201 "create account Bob"
BOB=$(field .id)

DEPOSIT_KEY=$(key)
call operator POST /api/v1/transactions/deposits "{\"accountId\":\"$ALICE\",\"amount\":\"1000.00\"}" "$DEPOSIT_KEY"
expect_status 201 "deposit 1000.00"
DEPOSIT_ID=$(field .id)
call operator POST /api/v1/transactions/deposits "{\"accountId\":\"$ALICE\",\"amount\":\"1000.00\"}" "$DEPOSIT_KEY"
expect_status 201 "retry deposit with same key"
echo "$HEADERS_OUT" | grep -qi '^Idempotent-Replayed: true' || fail "retry was not marked as replayed"
[ "$(field .id)" = "$DEPOSIT_ID" ] || fail "retry returned a different transaction"
ok "retry replayed the original transaction"

call operator POST /api/v1/transactions/deposits "{\"accountId\":\"$ALICE\",\"amount\":\"5.00\"}" "$DEPOSIT_KEY"
expect_status 422 "same key with a different payload"
[ "$(field .code)" = IDEMPOTENCY_KEY_REUSED ] || fail "expected IDEMPOTENCY_KEY_REUSED"

call operator POST /api/v1/transactions/transfers "{\"sourceAccountId\":\"$ALICE\",\"destinationAccountId\":\"$BOB\",\"amount\":\"250.00\"}" "$(key)"
expect_status 201 "transfer 250.00 Alice -> Bob"
TRANSFER_ID=$(field .id)
[ "$(field .balanced)" = true ] || fail "transfer journal not balanced"
[ "$(field '.entries | length')" = 2 ] || fail "transfer should have 2 entries"
ok "transfer has 2 balanced journal entries"

call operator POST /api/v1/transactions/withdrawals "{\"accountId\":\"$BOB\",\"amount\":\"999.00\"}" "$(key)"
expect_status 422 "withdrawal above balance is rejected"
[ "$(field .rejectionCode)" = INSUFFICIENT_FUNDS ] || fail "expected INSUFFICIENT_FUNDS"

call operator POST /api/v1/transactions/withdrawals "{\"accountId\":\"$BOB\",\"amount\":\"10.005\"}" "$(key)"
expect_status 400 "sub-cent amount is rejected, not rounded"

call viewer POST /api/v1/transactions/deposits "{\"accountId\":\"$BOB\",\"amount\":\"1.00\"}" "$(key)"
expect_status 403 "viewer cannot move money"

call operator POST "/api/v1/transactions/$TRANSFER_ID/reversals" '{"reason":"smoke"}' "$(key)"
expect_status 403 "operator cannot reverse"
call approver POST "/api/v1/transactions/$TRANSFER_ID/reversals" '{"reason":"smoke test reversal"}' "$(key)"
expect_status 201 "approver reverses the transfer"
call approver POST "/api/v1/transactions/$TRANSFER_ID/reversals" '{"reason":"again"}' "$(key)"
expect_status 409 "second reversal is refused"

call viewer GET "/api/v1/accounts/$ALICE/balance"
expect_status 200 "Alice balance"
[ "$(field .projectedBalance)" = "1000.00" ] || fail "Alice should be back to 1000.00, got $(field .projectedBalance)"
[ "$(field .consistent)" = true ] || fail "projection disagrees with ledger"
ok "Alice balance 1000.00 and projection matches ledger"

call operator POST /api/v1/accounts "{\"name\":\"Smoke Carol $RUN\"}"
expect_status 201 "create account Carol"
CAROL=$(field .id)
call operator POST /api/v1/transactions/deposits "{\"accountId\":\"$CAROL\",\"amount\":\"20000.00\"}" "$(key)"
expect_status 201 "deposit 20000.00 to Carol (deposits are never held)"
call operator POST /api/v1/transactions/withdrawals "{\"accountId\":\"$CAROL\",\"amount\":\"15000.00\"}" "$(key)"
expect_status 202 "withdrawal above the review threshold waits for approval"
[ "$(field .status)" = PENDING_APPROVAL ] && [ "$(field '.entries | length')" = 0 ] || fail "expected PENDING_APPROVAL with no entries: $BODY_OUT"
PENDING_ID=$(field .id)
call operator POST "/api/v1/transactions/$PENDING_ID/approval" '{}' "$(key)"
expect_status 403 "operator cannot approve"
call admin POST "/api/v1/transactions/$PENDING_ID/approval" '{"note":"smoke"}' "$(key)"
expect_status 200 "a different user (admin) approves"
[ "$(field .status)" = POSTED ] && [ "$(field .decidedBy)" = admin ] && [ "$(field '.entries | length')" = 2 ] || fail "approval did not post: $BODY_OUT"
call approver POST "/api/v1/transactions/$PENDING_ID/approval" '{}' "$(key)"
expect_status 409 "second approval is refused"
call viewer GET "/api/v1/accounts/$CAROL/balance"
[ "$(field .projectedBalance)" = "5000.00" ] && [ "$(field .consistent)" = true ] || fail "Carol should have 5000.00: $BODY_OUT"
ok "approved withdrawal posted once; Carol balance 5000.00"

call admin PATCH "/api/v1/accounts/$BOB/status" '{"status":"FROZEN","reason":"smoke"}'
expect_status 200 "admin freezes Bob"
call operator POST /api/v1/transactions/deposits "{\"accountId\":\"$BOB\",\"amount\":\"1.00\"}" "$(key)"
expect_status 422 "deposit to frozen account is rejected"
[ "$(field .rejectionCode)" = ACCOUNT_FROZEN ] || fail "expected ACCOUNT_FROZEN"

call operator POST /api/v1/simulations/concurrent-withdrawals '{"startingBalance":"1000.00","withdrawalAmounts":["800.00","600.00"]}'
expect_status 200 "simulation: concurrent withdrawals"
[ "$(field .posted)" = 1 ] && [ "$(field .rejected)" = 1 ] && [ "$(field .ledgerHealthy)" = true ] || fail "unexpected race result: $BODY_OUT"
ok "800/600 race: exactly one posted, final balance $(field .finalBalance)"

call operator POST /api/v1/simulations/duplicate-submissions '{"amount":"250.00","concurrentRequests":100}'
expect_status 200 "simulation: 100 duplicate submissions"
[ "$(field .executed)" = 1 ] && [ "$(field .replayed)" = 99 ] || fail "unexpected duplicate result: $BODY_OUT"
ok "100 duplicates: executed 1, replayed 99"

call operator POST /api/v1/simulations/rollback '{"amount":"300.00"}'
expect_status 200 "simulation: rollback"
[ "$(field .requestFailed)" = true ] && [ "$(field .destinationEntriesAfter)" = 0 ] && [ "$(field .followUpTransferStatus)" = POSTED ] || fail "unexpected rollback result: $BODY_OUT"
ok "injected failure left no partial entries"

call operator POST /api/v1/simulations/event-recovery '{"amount":"100.00"}'
expect_status 200 "simulation: broker outage"
[ "$(field .eventuallyPublished)" = true ] || fail "event was not recovered: $BODY_OUT"
ok "outbox event recovered after outage"

call viewer GET /api/v1/ledger/integrity
expect_status 200 "integrity report"
[ "$(field .healthy)" = true ] || fail "ledger integrity check failed: $BODY_OUT"
ok "whole ledger healthy: $(field .journalEntries) entries, debits $(field .totalDebits) = credits $(field .totalCredits)"

call auditor GET '/api/v1/audit-events?size=5'
expect_status 200 "auditor reads audit trail"
STATUS=$(curl -s -u "admin:$PW" -H 'Accept: text/plain' -o /tmp/lg_metrics -w '%{http_code}' "$BASE/actuator/prometheus")
BODY_OUT=$(head -c 300 /tmp/lg_metrics)
expect_status 200 "admin reads Prometheus metrics"
grep -q '^ledgerguard_transactions_total' /tmp/lg_metrics || fail "transaction metric missing"
ok "ledgerguard_transactions_total metric exported"

echo "PASS: $PASS checks"
