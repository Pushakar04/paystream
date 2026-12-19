#!/usr/bin/env bash
# Phase 12 end-to-end check: CQRS reporting (docs/phases/phase-12-cqrs-reporting.md).
# Exit criteria (blueprint §19.2) and more:
#   - A PROJECTION REBUILD PRODUCES IDENTICAL RESULTS: verify (replay the archive into shadow tables
#     and compare) reports 0 differences; a rebuild swaps in rebuilt tables; verify agrees again;
#   - A LAG METRIC IS EXPOSED: event age and Kafka records lag on reporting's /actuator/prometheus;
#   - the list (GET /v1/payments) shows payments a moment after they happen (the observed lag is
#     printed: one sample on a laptop, not a measurement), with ledger fees;
#   - the daily summary matches what this script did, in UTC and in Asia/Kolkata;
#   - reporting down: the list answers 503, payments are still created and read (F12-h); started
#     again, it catches up from Kafka.
#
# Prerequisites:
#   make up-lite                              # or make up
#   merchant-service and api-gateway running with profile "local", built from this branch
#   BUILT but NOT running (this script starts them):
#     acquirer-simulator, authorization-service, payment-service, ledger-service, reporting-service
#     ./mvnw -B -DskipTests install
#   On a MySQL volume created before Phase 12c: make db-grants (once)
# Then:  bash scripts/e2e/phase-12.sh      (Linux/macOS, or Git Bash on Windows)
#
# The run takes about 1-2 minutes. Uses bash, curl, sed, grep, awk and date.
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
GW="${GATEWAY_URL:-http://localhost:8080}"
PAYMENT_URL="${PAYMENT_URL:-http://localhost:8082}"
AUTH_HEALTH="${AUTHORIZATION_HEALTH_URL:-http://localhost:8183/actuator/health}"
LEDGER_MGMT="${LEDGER_MANAGEMENT_URL:-http://localhost:8184}"
REPORTING_MGMT="${REPORTING_MANAGEMENT_URL:-http://localhost:8187}"
OPS_TOKEN="${PAYSTREAM_OPS_TOKEN:-pso_local_LOCAL-ONLY_operator_token_never_use_outside}"   # LOCAL-ONLY operator token (matches application-local.yml)
SIM="${ACQUIRER_URL:-http://localhost:8090}"
JAR_VERSION="0.1.0-SNAPSHOT"
SIM_JAR="$ROOT/simulators/acquirer-simulator/target/acquirer-simulator-$JAR_VERSION.jar"
AUTH_JAR="$ROOT/services/authorization-service/target/authorization-service-$JAR_VERSION.jar"
PAYMENT_JAR="$ROOT/services/payment-service/target/payment-service-$JAR_VERSION.jar"
LEDGER_JAR="$ROOT/services/ledger-service/target/ledger-service-$JAR_VERSION.jar"
REPORTING_JAR="$ROOT/services/reporting-service/target/reporting-service-$JAR_VERSION.jar"
PASSWORD="correct horse battery staple"
DIR="$(mktemp -d)"
PIDS=()
REPORTING_PID=""
cleanup() {
  [[ -n $REPORTING_PID ]] && { kill "$REPORTING_PID" 2>/dev/null; wait "$REPORTING_PID" 2>/dev/null; }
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
# sum FIELD JSON -> the sum of every numeric "FIELD": n in JSON
sum() { grep -o "\"$1\":[0-9]*" <<<"$2" | cut -d: -f2 | awk '{s+=$1} END{print s+0}'; }
# call METHOD PATH TOKEN [JSON] [IDEMPOTENCY_KEY] -> STATUS, BODY
call() {
  local args=(-s -o "$DIR/body" -w '%{http_code}' -X "$1" "$GW$2")
  [[ -n "${3:-}" ]] && args+=(-H "Authorization: Bearer $3")
  [[ -n "${4:-}" ]] && args+=(-H 'Content-Type: application/json' -d "$4")
  [[ -n "${5:-}" ]] && args+=(-H "Idempotency-Key: $5")
  STATUS=$(curl "${args[@]}"); BODY=$(cat "$DIR/body")
}
wait_until() { for _ in $(seq 1 "$1"); do eval "$2" && return 0; sleep 1; done; return 1; }
launch() {
  local name=$1 jar=$2; shift 2
  java -jar "$jar" --spring.profiles.active=local "$@" >>"$DIR/$name.log" 2>&1 &
  LAUNCHED=$!
}
start() {
  local name=$1 health=$2 jar=$3; shift 3
  launch "$name" "$jar" "$@"; PIDS+=($LAUNCHED)
  wait_until 90 "curl -sf '$health' 2>/dev/null | grep -q '\"UP\"'"
}
start_reporting() {
  launch reporting "$REPORTING_JAR"; REPORTING_PID=$LAUNCHED
  wait_until 90 "curl -sf '$REPORTING_MGMT/actuator/health' 2>/dev/null | grep -q '\"UP\"'"
}
# pay TOKEN -> creates and confirms an AUTOMATIC payment of 125000; PAY_ID
pay() {
  call POST /v1/payments "$KEY" \
    "{\"amount\":125000,\"currency\":\"INR\",\"confirm\":true,\"payment_method\":{\"type\":\"card\",\"token\":\"$1\"}}" \
    "pay-$RUN-$RANDOM"
  PAY_ID=$(json id "$BODY")
}
status_of() { call GET "/v1/payments/$1" "$KEY"; json status "$BODY"; }
# listed ID STATUS -> true when the list shows ID with STATUS
listed() {
  call GET "/v1/payments?limit=100" "$KEY"
  [[ $STATUS == 200 ]] && grep -q "\"id\":\"$1\",\"object\":\"payment\",\"livemode\":false,\"status\":\"$2\"" <<<"$BODY"
}
ops() { curl -s -X POST "$REPORTING_MGMT/actuator/projections" -H "Authorization: Bearer $OPS_TOKEN" -H 'Content-Type: application/json' -d "{\"action\":\"$1\"}"; }

echo "Phase 12 E2E against $GW (reporting management on $REPORTING_MGMT)"
for jar in "$SIM_JAR" "$AUTH_JAR" "$PAYMENT_JAR" "$LEDGER_JAR" "$REPORTING_JAR"; do
  [[ -f $jar ]] || { fail "not built: $jar (./mvnw -B -DskipTests install)"; exit 1; }
done
for url in "$SIM/actuator/health" "$AUTH_HEALTH" "$PAYMENT_URL/actuator/health" "$LEDGER_MGMT/actuator/health" "$REPORTING_MGMT/actuator/health"; do
  if curl -s -o /dev/null "$url" 2>/dev/null; then fail "already running: $url (stop it, this script runs its own)"; exit 1; fi
done

ACQUIRER_LATENCY_MIN=10ms ACQUIRER_LATENCY_MAX=50ms start simulator "$SIM/actuator/health" "$SIM_JAR"
check '[[ $? == 0 ]]' "acquirer-simulator started"
start authorization "$AUTH_HEALTH" "$AUTH_JAR"
check '[[ $? == 0 ]]' "authorization-service started"
start payment "$PAYMENT_URL/actuator/health" "$PAYMENT_JAR"
check '[[ $? == 0 ]]' "payment-service started"
start ledger "$LEDGER_MGMT/actuator/health" "$LEDGER_JAR"
check '[[ $? == 0 ]]' "ledger-service started"
start_reporting
check '[[ $? == 0 ]]' "reporting-service started"

echo "-- setup"
EMAIL="e2e-reporting-$RUN@example.com"
call POST /v1/merchants "" "{\"display_name\":\"E2E Reporting\",\"country\":\"IN\",\"default_currency\":\"INR\",\"owner\":{\"email\":\"$EMAIL\",\"password\":\"$PASSWORD\"}}"
check '[[ $STATUS == 201 ]]' "register merchant" "status $STATUS"
call POST /v1/auth/login "" "{\"email\":\"$EMAIL\",\"password\":\"$PASSWORD\"}"
ACCESS=$(json access_token "$BODY")
call POST /v1/api-keys "$ACCESS" '{"name":"e2e","mode":"test"}'
check '[[ $STATUS == 201 ]]' "create a test API key"
KEY=$(json secret "$BODY")

echo "-- payments appear in the list, a moment later (eventual consistency, §2.8)"
START=$(date +%s%N)
pay tok_visa; P1=$PAY_ID
wait_until 30 "listed $P1 CAPTURED"
LAG_MS=$(( ($(date +%s%N) - START) / 1000000 ))
check 'listed $P1 CAPTURED' "$P1 listed as CAPTURED ${LAG_MS} ms after the request (one sample on this machine)"
pay tok_visa; P2=$PAY_ID
pay tok_visa; P3=$PAY_ID
pay tok_decline_insufficient_funds; P4=$PAY_ID
wait_until 30 '[[ $(status_of $P3) == CAPTURED ]]'
call POST "/v1/payments/$P3/refunds" "$KEY" '{"amount":25000}' "re-$RUN"
check '[[ $STATUS == 201 || $STATUS == 202 ]]' "refund 25000 of $P3 requested" "status $STATUS: $BODY"
wait_until 45 "listed $P2 CAPTURED && listed $P4 DECLINED && listed $P3 PARTIALLY_REFUNDED"
check 'listed $P2 CAPTURED && listed $P4 DECLINED' "$P2 CAPTURED and $P4 DECLINED listed"
check 'listed $P3 PARTIALLY_REFUNDED' "$P3 listed as PARTIALLY_REFUNDED"
call GET "/v1/payments?limit=100" "$KEY"
ROW1=$(grep -o "\"id\":\"$P1\"[^}]*" <<<"$BODY")
check '[[ $(num fee "$ROW1") == 2500 && $(num net "$ROW1") == 122500 ]]' \
  "  $P1: fee 2500 and net 122500, from the ledger's entry (2 %)" "$ROW1"
call GET "/v1/payments?limit=2" "$KEY"
FIRST_PAGE="$BODY"
call GET "/v1/payments?limit=2&starting_after=$(grep -o '"id":"pay_[^"]*"' <<<"$FIRST_PAGE" | tail -1 | cut -d'"' -f4)" "$KEY"
check '[[ $(grep -o "\"id\":\"pay_" <<<"$FIRST_PAGE$BODY" | wc -l) == 4 && $FIRST_PAGE == *'"'"'"has_more":true'"'"'* ]]' \
  "  two pages of 2 with starting_after: 4 different payments, has_more on the first"

echo "-- the daily summary matches, in UTC and in Asia/Kolkata (§2.5)"
# A window around today that covers today in both zones (IST is UTC's date or the next one).
FROM=$(date -u -d yesterday +%F); TO=$(date -u -d '+2 days' +%F)
for TZNAME in UTC Asia/Kolkata; do
  call GET "/v1/reports/summary?from=$FROM&to=$TO&timezone=$TZNAME" "$KEY"
  check '[[ $STATUS == 200 && $(sum payments_created "$BODY") == 4 && $(sum captured_count "$BODY") == 3 && $(sum authorizations_failed "$BODY") == 1 && $(sum refunded_amount "$BODY") == 25000 && $(sum fee_amount "$BODY") == 7500 ]]' \
    "$TZNAME $FROM..$TO: 4 created, 3 captured, 1 failed authorization, 25000 refunded, 7500 fees" "status $STATUS"
done

echo "-- lag metrics (exit criterion)"
PROM=$(curl -s "$REPORTING_MGMT/actuator/prometheus")
check '[[ $PROM == *paystream_projection_event_age_seconds_count* && $PROM == *paystream_projection_last_applied_timestamp_seconds* ]]' \
  "event-age histogram and last-applied gauge on /actuator/prometheus"
check '[[ $PROM == *kafka_consumer_fetch_manager_records_lag_max* ]]' "Kafka records lag on /actuator/prometheus"

echo "-- verify and rebuild (exit criterion)"
R=$(ops verify)
check '[[ $(json status "$R") == ok && $R == *'"'"'"differences":[]'"'"'* ]]' \
  "verify: the archive replayed into shadow tables equals the live tables ($(num events "$R") events, $(num duration_ms "$R") ms)" "$R"
R=$(ops rebuild)
check '[[ $(json status "$R") == swapped ]]' \
  "rebuild: swapped ($(num events "$R") events, consumers held $(num locked_ms "$R") ms)" "$R"
R=$(ops verify)
check '[[ $(json status "$R") == ok ]]' "verify after the rebuild: ok" "$R"
check 'listed $P3 PARTIALLY_REFUNDED' "  the list still shows everything after the swap"
R=$(curl -s -X POST "$REPORTING_MGMT/actuator/projections" -H "Authorization: Bearer $OPS_TOKEN" -H 'Content-Type: application/json' -d '{"action":"drop"}' -o /dev/null -w '%{http_code}')
check '[[ $R == 400 ]]' "an unknown action is refused (400)" "$R"
check '[[ $(curl -s -o /dev/null -w "%{http_code}" -X POST "$GW/actuator/projections") == 404 ]]' \
  "  the endpoint is not reachable through the gateway (404)"
check '[[ $(curl -s -o /dev/null -w "%{http_code}" -X POST "$REPORTING_MGMT/actuator/projections" -H "Content-Type: application/json" -d "{\"action\":\"verify\"}") == 401 ]]' \
  "  without an operator token the endpoint refuses (401, phase 13)"

echo "-- reporting down: the list fails, payments don't (F12-h)"
kill "$REPORTING_PID" 2>/dev/null; wait "$REPORTING_PID" 2>/dev/null; REPORTING_PID=""
for _ in $(seq 1 12); do call GET /v1/payments "$KEY"; done # breaker: 10 calls, 50 % failed
check '[[ $STATUS == 503 ]]' "GET /v1/payments: 503 (the reporting breaker is open)" "status $STATUS"
pay tok_visa; P5=$PAY_ID
check '[[ -n $P5 ]]' "POST /v1/payments still works: $P5" "$BODY"
wait_until 30 '[[ $(status_of $P5) == CAPTURED ]]'
check '[[ $(status_of $P5) == CAPTURED ]]' "GET /v1/payments/$P5 still works: CAPTURED"

echo "-- reporting back: it catches up from Kafka"
start_reporting
check '[[ $? == 0 ]]' "reporting-service started again"
wait_until 45 "listed $P5 CAPTURED"
check 'listed $P5 CAPTURED' "$P5, created while reporting was down, is listed"
R=$(ops verify)
check '[[ $(json status "$R") == ok ]]' "verify: ok" "$R"

echo
if [[ $FAILED == 0 ]]; then echo "Phase 12 E2E: all checks passed"; else echo "Phase 12 E2E: FAILURES (logs in $DIR)"; fi
exit $FAILED
