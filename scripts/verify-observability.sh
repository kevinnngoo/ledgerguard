#!/usr/bin/env bash
# Verifies the optional observability profile end to end: Prometheus scrapes the backend with
# credentials from a Docker secret, LedgerGuard business metrics are present, and Grafana has the
# provisioned dashboard. Run after `docker compose --profile observability up` and some traffic.
set -euo pipefail
PROM=${PROM:-http://localhost:9090}
GRAFANA=${GRAFANA:-http://localhost:3001}
GPW=${GRAFANA_ADMIN_PASSWORD:-${LEDGERGUARD_DEMO_PASSWORD:?set LEDGERGUARD_DEMO_PASSWORD}}

fail() { echo "FAIL: $*" >&2; exit 1; }
query() { curl -fsS --get "$PROM/api/v1/query" --data-urlencode "query=$1" | jq -r '.data.result[0].value[1] // "none"'; }

for i in $(seq 30); do
  health=$(curl -fsS "$PROM/api/v1/targets" | jq -r '.data.activeTargets[] | select(.labels.job=="ledgerguard") | .health')
  [ "$health" = up ] && break
  sleep 2
done
[ "$health" = up ] || fail "Prometheus target ledgerguard is '$health': $(curl -fsS "$PROM/api/v1/targets" | jq -c '.data.activeTargets[].lastError')"
echo "  ok  Prometheus scrapes the backend (target up, authenticated via secret)"

for i in $(seq 15); do
  total=$(query 'sum(ledgerguard_transactions_total)')
  [ "$total" != none ] && [ "${total%.*}" -gt 0 ] && break
  sleep 2
done
[ "$total" != none ] && [ "${total%.*}" -gt 0 ] || fail "ledgerguard_transactions_total not scraped"
echo "  ok  ledgerguard_transactions_total = $total"
for m in ledgerguard_transaction_duration_seconds_bucket ledgerguard_outbox_backlog hikaricp_connections_active http_server_requests_seconds_count jvm_memory_used_bytes; do
  [ "$(query "count($m)")" != none ] || fail "metric $m missing"
done
echo "  ok  latency histogram, outbox backlog, Hikari, HTTP and JVM metrics present"

curl -fsS "$GRAFANA/api/health" | jq -e '.database == "ok"' >/dev/null || fail "Grafana unhealthy"
title=$(curl -fsS -u "admin:$GPW" "$GRAFANA/api/dashboards/uid/ledgerguard-ops" | jq -r '.dashboard.title')
[ "$title" = "LedgerGuard Operations" ] || fail "dashboard not provisioned (got '$title')"
panels=$(curl -fsS -u "admin:$GPW" "$GRAFANA/api/dashboards/uid/ledgerguard-ops" | jq '.dashboard.panels | length')
echo "  ok  Grafana dashboard '$title' provisioned with $panels panels"
# Every panel query must be valid PromQL and evaluate without error.
curl -fsS -u "admin:$GPW" "$GRAFANA/api/dashboards/uid/ledgerguard-ops" | jq -r '.dashboard.panels[].targets[].expr' |
while read -r expr; do
  status=$(curl -sS --get "$PROM/api/v1/query" --data-urlencode "query=$expr" | jq -r .status)
  [ "$status" = success ] || fail "panel query failed: $expr"
done
echo "  ok  every dashboard query evaluates in Prometheus"
echo "PASS: observability stack verified"
