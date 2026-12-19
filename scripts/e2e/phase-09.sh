#!/usr/bin/env bash
# Phase 9 end-to-end check: refunds and reconciliation (docs/phases/phase-09-refunds-reconciliation.md).
# Exit criteria (blueprint §19.2) and more:
#   - CONCURRENT PARTIAL REFUNDS NEVER EXCEED THE CAPTURED AMOUNT: 10 refunds of 20,000 fired at
#     once at a 125,000 capture -> 6 accepted, 4 refused 422, 120,000 refunded at the bank, in the
#     ledger and on the payment (F9-a);
#   - AN UNKNOWN OUTCOME IS RESOLVED AUTOMATICALLY FROM THE ACQUIRER'S FILE: the bank's status
#     endpoint is down (simulator /_sim/status-outage), so an authorization and a refund whose
#     answers were lost go STUCK; the day's activity file is closed; reconciliation-service reads it,
#     announces reconciliation.outcome_resolved, payment-service applies it: the payment goes on to
#     CAPTURED, the refund ends SUCCEEDED resolved_via RECONCILIATION (F9-d);
#   - ledger, payments and bank agree: 0 open discrepancies for this merchant;
#   - a discrepancy made by hand (a refund's amount changed in reconciliation's projection) is
#     reported (reconciliation.discrepancy_detected) and closed again once put back.
#
# Prerequisites:
#   make up-lite                              # or make up
#   merchant-service and api-gateway running with profile "local", built from this branch
#   BUILT but NOT running (this script starts them):
#     acquirer-simulator, authorization-service, payment-service, ledger-service,
#     reconciliation-service
#     ./mvnw -B -DskipTests install
#   On a MySQL volume created before Phase 9: make db-grants (once)
# Then:  bash scripts/e2e/phase-09.sh      (Linux/macOS, or Git Bash on Windows)
#
# The simulator and reconciliation-service share the files directory (default ./var/acquirer-files,
# the one `make run-acquirer` and `make run-recon` use: reconciliation ingests each business date
# once, so a fresh directory would clash with dates it already has). Each run closes the open day
# and the next one: the simulator's calendar moves ahead of the wall clock by a day or two per run.
# That is the simulator's business, not reconciliation's; `rm -r var/acquirer-files` plus
# `make reset` start over.
#
# Timings used here: inquiries 1 s apart (4 of them) so STUCK comes in seconds; reconciliation
# polls the directory every 2 s. The run takes about 1-2 minutes.
#
# Uses bash, curl, sed, grep, awk, java and docker.
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
GW="${GATEWAY_URL:-http://localhost:8080}"
PAYMENT_URL="${PAYMENT_URL:-http://localhost:8082}"
AUTH_HEALTH="${AUTHORIZATION_HEALTH_URL:-http://localhost:8183/actuator/health}"
LEDGER_MGMT="${LEDGER_MANAGEMENT_URL:-http://localhost:8184}"
RECON_MGMT="${RECON_MANAGEMENT_URL:-http://localhost:8186}"
OPS_TOKEN="${PAYSTREAM_OPS_TOKEN:-pso_local_LOCAL-ONLY_operator_token_never_use_outside}"   # LOCAL-ONLY operator token (matches application-local.yml)
SIM="${ACQUIRER_URL:-http://localhost:8090}"
SIM_KEY="${ACQUIRER_API_KEY:-local-acquirer-key-change-me}"   # the simulator's local-only key
FILES="${ACQUIRER_FILES_DIR:-$ROOT/var/acquirer-files}"
JAR_VERSION="0.1.0-SNAPSHOT"
SIM_JAR="$ROOT/simulators/acquirer-simulator/target/acquirer-simulator-$JAR_VERSION.jar"
AUTH_JAR="$ROOT/services/authorization-service/target/authorization-service-$JAR_VERSION.jar"
PAYMENT_JAR="$ROOT/services/payment-service/target/payment-service-$JAR_VERSION.jar"
LEDGER_JAR="$ROOT/services/ledger-service/target/ledger-service-$JAR_VERSION.jar"
RECON_JAR="$ROOT/services/reconciliation-service/target/reconciliation-service-$JAR_VERSION.jar"
MYSQL="${MYSQL_CONTAINER:-paystream-mysql}"
PASSWORD="correct horse battery staple"
DIR="$(mktemp -d)"
PIDS=()
cleanup() {
  outage false >/dev/null 2>&1
  for pid in "${PIDS[@]}"; do kill "$pid" 2>/dev/null; wait "$pid" 2>/dev/null; done
  [[ ${#PIDS[@]} -gt 0 ]] && echo "  (services started by this script stopped; logs in $DIR)"
}
trap cleanup EXIT
FAILED=0
RUN="$(date +%s)-$RANDOM"

pass() { printf '  \033[32mPASS\033[0m %s\n' "$1"; }
fail() { printf '  \033[31mFAIL\033[0m %s\n' "$1"; FAILED=1; }
check() { if eval "$1"; then pass "$2"; else fail "$2${3:+ ($3)}"; fi; }
json() { grep -o "\"$1\":\"[^\"]*\"" <<<"$2" | head -1 | sed "s/^\"$1\":\"//; s/\"$//"; }
num() { grep -o "\"$1\":[0-9]*" <<<"$2" | head -1 | cut -d: -f2; }
# call METHOD PATH TOKEN [JSON] [IDEMPOTENCY_KEY] -> STATUS, BODY
call() {
  local args=(-s -o "$DIR/body" -w '%{http_code}' -X "$1" "$GW$2")
  [[ -n "${3:-}" ]] && args+=(-H "Authorization: Bearer $3")
  [[ -n "${4:-}" ]] && args+=(-H 'Content-Type: application/json' -d "$4")
  [[ -n "${5:-}" ]] && args+=(-H "Idempotency-Key: $5")
  STATUS=$(curl "${args[@]}"); BODY=$(cat "$DIR/body")
}
sql() { docker exec "$MYSQL" sh -c "mysql -uroot -p\"\$MYSQL_ROOT_PASSWORD\" -N -B -e \"$1\"" 2>/dev/null; }
wait_until() { for _ in $(seq 1 "$1"); do eval "$2" && return 0; sleep 1; done; return 1; }
# start NAME HEALTH_URL JAR ARGS... -> runs the jar in the background, waits until it is UP
start() {
  local name=$1 health=$2 jar=$3; shift 3
  java -jar "$jar" --spring.profiles.active=local "$@" >>"$DIR/$name.log" 2>&1 &
  PIDS+=($!)
  wait_until 90 "curl -sf '$health' 2>/dev/null | grep -q '\"UP\"'"
}
# pay [TOKEN] -> creates and confirms an AUTOMATIC payment of 125000; PAY_ID
pay() {
  call POST /v1/payments "$KEY" \
    "{\"amount\":125000,\"currency\":\"INR\",\"confirm\":true,\"payment_method\":{\"type\":\"card\",\"token\":\"${1:-tok_visa}\"}}" \
    "pay-$RUN-$RANDOM"
  PAY_ID=$(json id "$BODY")
}
state() { call GET "/v1/payments/$1" "$KEY"; json status "$BODY"; }
refund_state() { call GET "/v1/refunds/$1" "$KEY"; json status "$BODY"; }
# refund PAYMENT AMOUNT -> REFUND_ID, STATUS
refund() {
  call POST "/v1/payments/$1/refunds" "$KEY" "{\"amount\":$2}" "re-$RUN-$RANDOM"
  REFUND_ID=$(json id "$BODY")
}
uuid_of() { echo "(SELECT aggregate_id FROM payment_db.outbox_events WHERE partition_key = '$1' LIMIT 1)"; }
saga() { sql "SELECT CONCAT(status, ' ', current_step) FROM payment_db.saga_instances WHERE id = $(uuid_of "$1")"; }
refund_row() { sql "SELECT CONCAT(status, ' ', IFNULL(step, '-'), ' ', IFNULL(resolved_via, '-')) FROM payment_db.refunds WHERE payment_id = $(uuid_of "$1") AND sequence = ${2:-1}"; }
open_discrepancies() {
  sql "SELECT COUNT(*) FROM recon_db.discrepancies d JOIN recon_db.payments p ON p.payment_id = d.payment_id
       WHERE d.status = 'OPEN' AND p.merchant_id = UNHEX('$MERCHANT')"
}
open_list() {
  sql "SELECT GROUP_CONCAT(CONCAT(d.kind, ' ', d.request_id) SEPARATOR '; ') FROM recon_db.discrepancies d
       JOIN recon_db.payments p ON p.payment_id = d.payment_id
       WHERE d.status = 'OPEN' AND p.merchant_id = UNHEX('$MERCHANT')"
}
# the newest open day of the simulator's activity files (activity-<date>.csv.part)
open_day() { ls "$FILES" 2>/dev/null | sed -n 's/^activity-\(.*\)\.csv\.part$/\1/p' | sort | tail -1; }
close_day() { curl -s -o "$DIR/close" -w '%{http_code}' -H "X-Api-Key: $SIM_KEY" -X POST "$SIM/_sim/files/close?date=$1"; }
outage() { curl -s -H "X-Api-Key: $SIM_KEY" -X POST "$SIM/_sim/status-outage?enabled=$1"; }
rescan() { curl -s -X POST "$RECON_MGMT/actuator/reconciliation" -H "Authorization: Bearer $OPS_TOKEN" -H 'Content-Type: application/json' -d '{}'; }

echo "Phase 9 E2E against $GW (activity files in $FILES)"
for jar in "$SIM_JAR" "$AUTH_JAR" "$PAYMENT_JAR" "$LEDGER_JAR" "$RECON_JAR"; do
  [[ -f $jar ]] || { fail "not built: $jar (./mvnw -B -DskipTests install)"; exit 1; }
done
for url in "$SIM/actuator/health" "$AUTH_HEALTH" "$PAYMENT_URL/actuator/health" "$LEDGER_MGMT/actuator/health" "$RECON_MGMT/actuator/health"; do
  if curl -sf "$url" >/dev/null 2>&1; then fail "already running: $url (stop it, this script runs its own)"; exit 1; fi
done
mkdir -p "$FILES"

ACQUIRER_FILES_DIR="$FILES" ACQUIRER_LATENCY_MIN=10ms ACQUIRER_LATENCY_MAX=50ms \
  start simulator "$SIM/actuator/health" "$SIM_JAR"
check '[[ $? == 0 ]]' "acquirer-simulator started (files in $FILES)"
start authorization "$AUTH_HEALTH" "$AUTH_JAR"
check '[[ $? == 0 ]]' "authorization-service started"
start payment "$PAYMENT_URL/actuator/health" "$PAYMENT_JAR" --paystream.saga.inquiry-backoff=1s,1s,1s,1s
check '[[ $? == 0 ]]' "payment-service started (inquiries 1 s apart, 4 of them)"
start ledger "$LEDGER_MGMT/actuator/health" "$LEDGER_JAR"
check '[[ $? == 0 ]]' "ledger-service started"
RECON_FILES_DIR="$FILES" RECON_POLL_INTERVAL=2s start recon "$RECON_MGMT/actuator/health" "$RECON_JAR"
check '[[ $? == 0 ]]' "reconciliation-service started (polls every 2 s)"

echo "-- setup"
EMAIL="e2e-recon-$RUN@example.com"
call POST /v1/merchants "" "{\"display_name\":\"E2E Recon\",\"country\":\"IN\",\"default_currency\":\"INR\",\"owner\":{\"email\":\"$EMAIL\",\"password\":\"$PASSWORD\"}}"
check '[[ $STATUS == 201 ]]' "register merchant" "status $STATUS"
call POST /v1/auth/login "" "{\"email\":\"$EMAIL\",\"password\":\"$PASSWORD\"}"
ACCESS=$(json access_token "$BODY")
call POST /v1/api-keys "$ACCESS" '{"name":"e2e","mode":"test"}'
check '[[ $STATUS == 201 ]]' "create a test API key"
KEY=$(json secret "$BODY")

echo "-- concurrent partial refunds never exceed the captured amount (F9-a)"
pay; BURST_ID=$PAY_ID
MERCHANT=$(sql "SELECT HEX(merchant_id) FROM payment_db.payments WHERE id = $(uuid_of "$BURST_ID")")
wait_until 20 '[[ $(state "$BURST_ID") == CAPTURED ]]'
check '[[ $(state "$BURST_ID") == CAPTURED ]]' "$BURST_ID: CAPTURED 125000"
BURST=()
for i in $(seq 1 10); do
  curl -s -o /dev/null -w '%{http_code}\n' -X POST "$GW/v1/payments/$BURST_ID/refunds" \
    -H "Authorization: Bearer $KEY" -H 'Content-Type: application/json' \
    -H "Idempotency-Key: burst-$RUN-$i" -d '{"amount":20000}' >>"$DIR/burst" &
  BURST+=($!)
done
wait "${BURST[@]}"   # not a bare wait: the services started above are background jobs too
OK=$(grep -c '^202$' "$DIR/burst"); REFUSED=$(grep -c '^422$' "$DIR/burst")
check '[[ $OK == 6 && $REFUSED == 4 ]]' "10 refunds of 20000 at once: 6 accepted (202), 4 refused (422 refund_exceeds_available)" \
  "$(sort "$DIR/burst" | uniq -c | tr '\n' ' ')"
wait_until 30 '[[ $(sql "SELECT amount_refunded FROM payment_db.payments WHERE id = $(uuid_of "$BURST_ID")") == 120000 ]]'
TOTALS=$(sql "SELECT CONCAT_WS(' ', status, amount_refunded, amount_refund_pending) FROM payment_db.payments WHERE id = $(uuid_of "$BURST_ID")")
check '[[ $TOTALS == "PARTIALLY_REFUNDED 120000 0" ]]' \
  "  all 6 succeeded at the bank: PARTIALLY_REFUNDED, 120000 refunded, 0 pending" "$TOTALS"
wait_until 20 '[[ $(sql "SELECT COUNT(*) FROM ledger_db.journal_entries WHERE reference_id = $(uuid_of "$BURST_ID")") == 7 ]]'
check '[[ $(sql "SELECT COUNT(*) FROM ledger_db.journal_entries WHERE reference_id = $(uuid_of "$BURST_ID")") == 7 ]]' \
  "  ledger: 1 capture + 6 refund entries"

echo "-- the bank's status endpoint is down: lost answers go STUCK (F9-d)"
check '[[ $(outage true) == *'"'"'"status_outage":true'"'"'* ]]' "simulator: GET /status now answers 503"
pay tok_refund_timeout; REFUNDED_ID=$PAY_ID
wait_until 20 '[[ $(state "$REFUNDED_ID") == CAPTURED ]]'
refund "$REFUNDED_ID" 40000; STUCK_REFUND=$REFUND_ID
check '[[ $STATUS == 202 ]]' "$STUCK_REFUND: refund of 40000 accepted (the bank refunds it, its answer is lost)" "status $STATUS"
pay tok_timeout_then_success; STUCK_ID=$PAY_ID
wait_until 40 '[[ $(saga "$STUCK_ID") == "STUCK INQUIRE" ]]'
check '[[ $(saga "$STUCK_ID") == "STUCK INQUIRE" && $(state "$STUCK_ID") == OUTCOME_UNKNOWN ]]' \
  "$STUCK_ID: the bank approved, the answer was lost, 4 inquiries failed: saga STUCK, payment OUTCOME_UNKNOWN" "$(saga "$STUCK_ID")"
wait_until 40 '[[ $(refund_row "$REFUNDED_ID") == "PENDING STUCK -" ]]'
check '[[ $(refund_row "$REFUNDED_ID") == "PENDING STUCK -" && $(refund_state "$STUCK_REFUND") == pending ]]' \
  "$STUCK_REFUND: STUCK, still pending for the merchant" "$(refund_row "$REFUNDED_ID")"
outage false >/dev/null

echo "-- the day's activity file resolves them"
DAY=$(open_day); CLOSED=$([[ -n $DAY ]] && close_day "$DAY")
check '[[ $CLOSED == 200 ]]' "closed the simulator's open day $DAY: $(cat "$DIR/close" 2>/dev/null)" "status $CLOSED"
START=$(date +%s)
wait_until 60 '[[ $(state "$STUCK_ID") == CAPTURED ]]'
check '[[ $(state "$STUCK_ID") == CAPTURED ]]' \
  "$STUCK_ID: CAPTURED $(( $(date +%s) - START )) s after the file was closed (ingest, match, outcome_resolved, saga, capture)" "$(state "$STUCK_ID")"
check '[[ $(saga "$STUCK_ID") == "COMPLETED DONE" ]]' "  saga COMPLETED" "$(saga "$STUCK_ID")"
call GET "/v1/payments/$STUCK_ID" "$KEY"
check '[[ $(json last4 "$BODY") == 4242 && $(json brand "$BODY") == visa ]]' "  card details taken from the file (visa 4242)"
wait_until 30 '[[ $(refund_state "$STUCK_REFUND") == succeeded ]]'
check '[[ $(refund_row "$REFUNDED_ID") == "SUCCEEDED - RECONCILIATION" && $(refund_state "$STUCK_REFUND") == succeeded ]]' \
  "$STUCK_REFUND: SUCCEEDED, resolved_via RECONCILIATION" "$(refund_row "$REFUNDED_ID")"
ANNOUNCED=$(sql "SELECT COUNT(*) FROM recon_db.outbox_events WHERE event_type = 'reconciliation.outcome_resolved' AND partition_key IN ('$STUCK_ID', '$REFUNDED_ID')")
check '[[ $ANNOUNCED == 2 ]]' "  reconciliation announced exactly 2 outcome_resolved events" "$ANNOUNCED"

echo "-- ledger, payments and bank agree"
DAY=$(open_day)   # the capture made after the close went to the next day: file it too
[[ -n $DAY ]] && close_day "$DAY" >/dev/null
wait_until 60 '[[ $(open_discrepancies) == 0 ]]'
check '[[ $(open_discrepancies) == 0 ]]' "0 open discrepancies for this merchant" "$(open_list)"

echo "-- a discrepancy made by hand is reported"
FIRST="$BURST_ID:refund:1"
sql "UPDATE recon_db.money_movements SET amount = amount + 1 WHERE request_id = '$FIRST'"
rescan >/dev/null
wait_until 10 '[[ $(open_list) == "AMOUNT_MISMATCH $FIRST" ]]'
check '[[ $(open_list) == "AMOUNT_MISMATCH $FIRST" ]]' \
  "1 paisa added to a refund in reconciliation's projection: AMOUNT_MISMATCH $FIRST" "$(open_list)"
REPORTED=$(sql "SELECT COUNT(*) FROM recon_db.outbox_events WHERE event_type = 'reconciliation.discrepancy_detected' AND partition_key = '$BURST_ID'")
check '[[ $REPORTED -ge 1 ]]' "  reconciliation.discrepancy_detected written for $BURST_ID" "$REPORTED"
sql "UPDATE recon_db.money_movements SET amount = amount - 1 WHERE request_id = '$FIRST'"
rescan >/dev/null
wait_until 10 '[[ $(open_discrepancies) == 0 ]]'
check '[[ $(open_discrepancies) == 0 ]]' "  put back: closed by the next run, 0 open" "$(open_list)"

echo "-- nothing dead-lettered, nothing left unpublished"
check '[[ $(curl -s "$PAYMENT_URL/actuator/prometheus" | grep "^paystream_consumer_dlt_total" | awk "{s += \$2} END {print s + 0}") == 0 ]]' \
  "payment-service dead-lettered nothing (replies and resolutions)"
check '[[ $(sql "SELECT COUNT(*) FROM recon_db.outbox_events WHERE published_at IS NULL") == 0 && $(sql "SELECT COUNT(*) FROM recon_db.resolutions WHERE emitted_at IS NULL") == 0 ]]' \
  "reconciliation outbox drained, no resolution left unannounced"

echo
if [[ $FAILED == 0 ]]; then echo "Phase 9 E2E: all checks passed"; else echo "Phase 9 E2E: FAILURES above"; fi
exit $FAILED
