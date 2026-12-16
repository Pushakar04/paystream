#!/usr/bin/env bash
# Phase 8 end-to-end check: captured payments land in the double-entry ledger and the merchant's
# balance (docs/phases/phase-08-ledger.md). Exit criteria (blueprint §19.2) and more:
#   - a capture becomes one balanced entry (3 lines, 2 % fee) and shows in GET /v1/balances;
#   - a partial manual capture books what was captured; a declined payment books nothing;
#   - GET /v1/balances: API keys only (dashboard token 403), GET only, empty for a new merchant;
#   - ledger down (kill -9) while payments are captured: payments still complete (the saga doesn't
#     wait for the ledger); after a restart every capture is booked once (§6.3, blueprint F7);
#   - DUPLICATES POST ONCE: the ledger's consumer group is rewound to the start of the payment topic
#     and every payment event is delivered again -> no new entry, the same balance;
#   - the invariant checker: 0 on a healthy ledger, and it notices a running balance edited behind
#     the ledger's back within one interval.
#
# Prerequisites:
#   make up-lite                              # or make up
#   merchant-service and api-gateway running with profile "local", built from this branch
#     (the gateway needs the /v1/balances route: restart it if it predates PR 8c)
#   BUILT but NOT running (this script starts them):
#     payment-service, authorization-service, acquirer-simulator, ledger-service
#     ./mvnw -B -DskipTests install
#   On a MySQL volume created before Phase 8: make db-grants (once)
# Then:  bash scripts/e2e/phase-08.sh      (Linux/macOS, or Git Bash on Windows)
#
# Timings used here: ledger invariant check every 2 s (default 60 s). Most of the run is Kafka
# noticing the killed consumer (session timeout 45 s), so it takes 2-3 minutes.
#
# Uses bash, curl, sed, grep, awk, java and docker.
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
GW="${GATEWAY_URL:-http://localhost:8080}"
PAYMENT_URL="${PAYMENT_URL:-http://localhost:8082}"
AUTH_HEALTH="${AUTHORIZATION_HEALTH_URL:-http://localhost:8183/actuator/health}"
LEDGER_MGMT="${LEDGER_MANAGEMENT_URL:-http://localhost:8184}"
SIM="${ACQUIRER_URL:-http://localhost:8090}"
JAR_VERSION="0.1.0-SNAPSHOT"
PAYMENT_JAR="$ROOT/services/payment-service/target/payment-service-$JAR_VERSION.jar"
AUTH_JAR="$ROOT/services/authorization-service/target/authorization-service-$JAR_VERSION.jar"
SIM_JAR="$ROOT/simulators/acquirer-simulator/target/acquirer-simulator-$JAR_VERSION.jar"
LEDGER_JAR="$ROOT/services/ledger-service/target/ledger-service-$JAR_VERSION.jar"
MYSQL="${MYSQL_CONTAINER:-paystream-mysql}"
K1="${KAFKA_CONTAINER:-paystream-kafka-1}"
BOOT="localhost:19092"
SOURCE_TOPIC="paystream.payment.events.v1"
GROUP="ledger-service"
PASSWORD="correct horse battery staple"
DIR="$(mktemp -d)"
PIDS=()
cleanup() {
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
start_ledger() {
  start ledger "$LEDGER_MGMT/actuator/health" "$LEDGER_JAR" --paystream.ledger.invariants.interval=2s
  local r=$?; LEDGER_PID=${PIDS[-1]}; return $r
}
# pay [CAPTURE_METHOD] [TOKEN] -> creates and confirms in one call; PAY_ID, STATUS
pay() {
  call POST /v1/payments "$KEY" \
    "{\"amount\":125000,\"currency\":\"INR\",\"capture_method\":\"${1:-AUTOMATIC}\",\"confirm\":true,\"payment_method\":{\"type\":\"card\",\"token\":\"${2:-tok_visa}\"}}" \
    "pay-$RUN-$RANDOM"
  PAY_ID=$(json id "$BODY")
}
# settle ID SECONDS -> waits until the payment leaves the in-flight states; sets STATE and BODY
settle() {
  SETTLING=$1
  wait_until "${2:-20}" 'call GET "/v1/payments/$SETTLING" "$KEY"; STATE=$(json status "$BODY");
    [[ $STATUS == 200 && ! $STATE =~ ^(CREATED|AUTHORIZATION_PENDING|OUTCOME_UNKNOWN|CAPTURE_PENDING|CAPTURE_UNKNOWN)$ ]]'
  call GET "/v1/payments/$1" "$KEY"; STATE=$(json status "$BODY")
}
# inr -> the merchant's INR payable from GET /v1/balances (empty if none or the call failed)
inr() { call GET /v1/balances "$KEY"; grep -o '"currency":"INR","amount":[0-9]*' <<<"$BODY" | cut -d: -f3; }
# The ledger stores the UUID behind pay_...; payment-service's outbox maps the public id to it.
uuid_of() { echo "(SELECT aggregate_id FROM payment_db.outbox_events WHERE partition_key = '$1' LIMIT 1)"; }
entries() { sql "SELECT COUNT(*) FROM ledger_db.journal_entries WHERE reference_id = $(uuid_of "$1")"; }
lines() {
  sql "SELECT GROUP_CONCAT(CONCAT(SUBSTRING_INDEX(a.code, ':', 1), ' ', l.direction, ' ', l.amount)
         ORDER BY l.id SEPARATOR ', ')
       FROM ledger_db.ledger_lines l JOIN ledger_db.accounts a ON a.id = l.account_id
       JOIN ledger_db.journal_entries e ON e.id = l.journal_entry_id
       WHERE e.reference_id = $(uuid_of "$1")"
}
merchant_entries() {
  sql "SELECT COUNT(*) FROM ledger_db.journal_entries
       WHERE merchant_id = (SELECT merchant_id FROM payment_db.payments WHERE id = $(uuid_of "$FIRST_ID"))"
}
metric() {
  curl -s "$LEDGER_MGMT/actuator/prometheus" | grep "^$1" | awk '{s += $2} END {print s + 0}'
}
lag() {
  docker exec "$K1" /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server "$BOOT" --describe --group "$GROUP" 2>/dev/null \
    | awk -v t="$SOURCE_TOPIC" '$2 == t && $6 ~ /^[0-9]+$/ { lag += $6 } END { print lag + 0 }'
}

echo "Phase 8 E2E against $GW"
for jar in "$PAYMENT_JAR" "$AUTH_JAR" "$SIM_JAR" "$LEDGER_JAR"; do
  [[ -f $jar ]] || { fail "not built: $jar (./mvnw -B -DskipTests install)"; exit 1; }
done
for url in "$PAYMENT_URL/actuator/health" "$AUTH_HEALTH" "$SIM/actuator/health" "$LEDGER_MGMT/actuator/health"; do
  if curl -sf "$url" >/dev/null 2>&1; then fail "already running: $url (stop it, this script runs its own)"; exit 1; fi
done

ACQUIRER_LATENCY_MIN=10ms ACQUIRER_LATENCY_MAX=50ms start simulator "$SIM/actuator/health" "$SIM_JAR"
check '[[ $? == 0 ]]' "acquirer-simulator started"
start authorization "$AUTH_HEALTH" "$AUTH_JAR"
check '[[ $? == 0 ]]' "authorization-service started"
start payment "$PAYMENT_URL/actuator/health" "$PAYMENT_JAR"
check '[[ $? == 0 ]]' "payment-service started"
start_ledger
check '[[ $? == 0 ]]' "ledger-service started (invariant check every 2 s)"

echo "-- setup"
EMAIL="e2e-ledger-$RUN@example.com"
call POST /v1/merchants "" "{\"display_name\":\"E2E Ledger\",\"country\":\"IN\",\"default_currency\":\"INR\",\"owner\":{\"email\":\"$EMAIL\",\"password\":\"$PASSWORD\"}}"
check '[[ $STATUS == 201 ]]' "register merchant" "status $STATUS"
call POST /v1/auth/login "" "{\"email\":\"$EMAIL\",\"password\":\"$PASSWORD\"}"
ACCESS=$(json access_token "$BODY")
call POST /v1/api-keys "$ACCESS" '{"name":"e2e","mode":"test"}'
check '[[ $STATUS == 201 ]]' "create a test API key"
KEY=$(json secret "$BODY")

echo "-- GET /v1/balances"
call GET /v1/balances "$KEY"
check '[[ $STATUS == 200 && $BODY == *'"'"'"object":"balance","livemode":false,"payable":[]'"'"'* ]]' \
  "a new merchant: 200, livemode false, payable []" "status $STATUS $BODY"
call GET /v1/balances "$ACCESS"
check '[[ $STATUS == 403 ]]' "a dashboard token: 403 (API keys only)" "status $STATUS"
call GET /v1/balances ""
check '[[ $STATUS == 401 ]]' "no credential: 401" "status $STATUS"
call POST /v1/balances "$KEY" '{}'
check '[[ $STATUS == 404 ]]' "POST: 404 (the gateway routes GET only)" "status $STATUS"

echo "-- a capture is booked"
pay; FIRST_ID=$PAY_ID; settle "$PAY_ID"
check '[[ $STATE == CAPTURED ]]' "$PAY_ID: CAPTURED" "$STATE"
START=$(date +%s%3N)
wait_until 20 '[[ $(inr) == 122500 ]]'
MS=$(( $(date +%s%3N) - START ))
check '[[ $(inr) == 122500 ]]' \
  "balance INR 122500 (1,250.00 - 2 %), visible ${MS} ms after CAPTURED was seen (one laptop run incl. polling, not a benchmark)" "$(inr)"
check '[[ $(entries "$FIRST_ID") == 1 ]]' "  one journal entry"
check '[[ "$(lines "$FIRST_ID")" == "acquirer_receivable DEBIT 125000, merchant_payable CREDIT 122500, fee_revenue CREDIT 2500" ]]' \
  "  lines: receivable DEBIT 125000 = payable CREDIT 122500 + fee CREDIT 2500" "$(lines "$FIRST_ID")"
check '[[ $(sql "SELECT COUNT(*) FROM ledger_db.outbox_events WHERE partition_key = '"'"'$FIRST_ID'"'"' AND published_at IS NOT NULL") == 1 ]]' \
  "  ledger.entry_posted published (ledger outbox, keyed by the payment)"

echo "-- partial manual capture; a decline"
pay MANUAL; settle "$PAY_ID"; MANUAL_ID=$PAY_ID
call POST "/v1/payments/$MANUAL_ID/capture" "$KEY" '{"amount":50000}' "capture-$RUN"
settle "$MANUAL_ID"
check '[[ $STATE == CAPTURED ]]' "$MANUAL_ID: 50000 of 125000 captured" "$STATE"
wait_until 20 '[[ $(inr) == 171500 ]]'
check '[[ $(inr) == 171500 ]]' "balance 171500: what was captured is booked (50000 - 1000 fee), not what was authorized" "$(inr)"
pay AUTOMATIC tok_decline_insufficient_funds; settle "$PAY_ID"; DECLINED_ID=$PAY_ID
check '[[ $STATE == DECLINED ]]' "$DECLINED_ID: DECLINED" "$STATE"
sleep 2
check '[[ $(entries "$DECLINED_ID") == 0 && $(inr) == 171500 ]]' "  no entry, balance unchanged"

echo "-- ledger down while payments are captured (blueprint F7)"
kill -9 "$LEDGER_PID"; wait "$LEDGER_PID" 2>/dev/null
DOWN=()
for i in 1 2 3; do pay; DOWN+=("$PAY_ID"); done
ALL=1; for id in "${DOWN[@]}"; do settle "$id"; [[ $STATE == CAPTURED ]] || ALL=0; done
check '[[ $ALL == 1 ]]' "3 payments CAPTURED with the ledger down: the saga doesn't wait for it (P8-5)"
call GET /v1/balances "$KEY"
check '[[ $STATUS =~ ^5 ]]' "  GET /v1/balances fails loudly (status $STATUS), no stale number" "status $STATUS"
START=$(date +%s)
start_ledger
check '[[ $? == 0 ]]' "ledger-service restarted"
wait_until 120 '[[ $(inr) == 539000 ]]'
check '[[ $(inr) == 539000 ]]' "all 3 booked $(( $(date +%s) - START )) s after the restart: balance 171500 + 3 x 122500 = 539000" "$(inr)"
ONCE=1; for id in "${DOWN[@]}"; do [[ $(entries "$id") == 1 ]] || ONCE=0; done
check '[[ $ONCE == 1 && $(merchant_entries) == 5 ]]' "  one entry per capture, 5 for this merchant" "$(merchant_entries)"

echo "-- duplicates post once: every payment event delivered again"
DUP_BEFORE=$(metric 'paystream_ledger_entries_duplicate_total')
kill "$LEDGER_PID"; wait "$LEDGER_PID" 2>/dev/null   # graceful: the group must be empty to rewind it
wait_until 60 'docker exec "$K1" /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server "$BOOT" --describe --group "$GROUP" 2>&1 | grep -q "has no active members"'
docker exec "$K1" /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server "$BOOT" --group "$GROUP" \
  --topic "$SOURCE_TOPIC" --reset-offsets --to-earliest --execute >"$DIR/reset.log" 2>&1
check '[[ $? == 0 && $(lag) -gt 0 ]]' "consumer group rewound to the start of $SOURCE_TOPIC (lag $(lag))" "$(tail -1 "$DIR/reset.log")"
start_ledger
check '[[ $? == 0 ]]' "ledger-service restarted on the rewound group"
wait_until 120 '[[ $(lag) == 0 ]]'
check '[[ $(lag) == 0 ]]' "  the whole topic consumed again"
DUP=$(metric 'paystream_ledger_entries_duplicate_total')
check '[[ $(merchant_entries) == 5 && $(inr) == 539000 ]]' \
  "  still 5 entries and balance 539000 for this merchant" "$(merchant_entries), $(inr)"
check '[[ $DUP -ge 5 ]]' "  $DUP captures seen again and ignored (paystream_ledger_entries_duplicate_total since the restart; $DUP_BEFORE before)"

echo "-- invariant checker"
sleep 3
check '[[ $(metric paystream_ledger_unbalanced_entries) == 0 && $(metric paystream_ledger_trial_balance_mismatches) == 0 && $(metric paystream_ledger_balance_drift_accounts) == 0 ]]' \
  "healthy ledger: unbalanced 0, trial balance mismatches 0, drifted balances 0"
CODE="(SELECT id FROM ledger_db.accounts WHERE account_type = 'MERCHANT_PAYABLE' AND owner_id = (SELECT merchant_id FROM payment_db.payments WHERE id = $(uuid_of "$FIRST_ID")))"
sql "UPDATE ledger_db.account_balances SET balance = balance + 1 WHERE account_id = $CODE"
wait_until 10 '[[ $(metric paystream_ledger_balance_drift_accounts) == 1 ]]'
check '[[ $(metric paystream_ledger_balance_drift_accounts) == 1 ]]' \
  "1 paisa added to the balance by hand (as root): drift gauge 1 within one interval, logged with the account"
sql "UPDATE ledger_db.account_balances SET balance = balance - 1 WHERE account_id = $CODE"
wait_until 10 '[[ $(metric paystream_ledger_balance_drift_accounts) == 0 ]]'
check '[[ $(metric paystream_ledger_balance_drift_accounts) == 0 ]]' "  put back: drift gauge 0 again"

echo "-- nothing dead-lettered, nothing left unpublished"
check '[[ $(metric paystream_consumer_dlt_total) == 0 ]]' "no payment event dead-lettered by the ledger"
check '[[ $(sql "SELECT COUNT(*) FROM ledger_db.outbox_events WHERE published_at IS NULL") == 0 ]]' "ledger outbox drained"

echo
if [[ $FAILED == 0 ]]; then echo "Phase 8 E2E: all checks passed"; else echo "Phase 8 E2E: FAILURES above"; fi
exit $FAILED
