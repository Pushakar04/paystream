#!/usr/bin/env bash
# Phase 7 end-to-end check: a confirmed payment goes through the authorization saga against the
# fake bank (docs/phases/phase-07-authorization-saga.md). Exit criteria (blueprint §19.2) and more:
#   7c - approve + automatic capture -> CAPTURED, each acquirer call made exactly once;
#      - decline -> DECLINED with the bank's code;
#      - the bank times out (UNKNOWN) -> inquiries -> CAPTURED, or DECLINED when it never processed it;
#      - confirm as its own call (202), MANUAL stops at AUTHORIZED, an expired payment is 422;
#      - capture declined on an automatic payment -> CANCELLED (capture_failed) + void (P7-7).
#   7d - the merchant captures a MANUAL payment (partial);
#      - cancel of an AUTHORIZED payment -> CANCELLED + void; the bank down for the first void ->
#        a new void request id (void:2) succeeds (P7-6);
#      - an authorization never captured expires -> EXPIRED + void (P7-11);
#      - chaos: authorization-service killed (kill -9) during a POST to the bank, and down while
#        payments are confirmed -> sagas overdue, nothing re-sent; after a restart every payment
#        completes and the bank saw each operation once (F7-d, F7-e).
#
# Prerequisites:
#   make up-lite                              # or make up
#   merchant-service and api-gateway running with profile "local", built from this branch
#   BUILT but NOT running (this script starts them with short timeouts):
#     payment-service, authorization-service, acquirer-simulator
#     ./mvnw -B -DskipTests install
# Then:  bash scripts/e2e/phase-07.sh      (Linux/macOS, or Git Bash on Windows)
#
# Timings used here (shorter than the defaults, so the run takes 2-3 minutes; most of it is Kafka
# noticing the killed consumer, session timeout 45 s):
#   simulator: latency 10-50 ms, slow tokens answer after 3 s (> the 2 s read timeout -> UNKNOWN)
#   authorization-service: a request unknown to the bank for 3 s counts as not processed
#   payment-service: inquiries after 1 s, 2 s, 4 s, 8 s; void retries after 1 s, 2 s; overdue
#   after 5 s; expiry sweeper every 1 s
#
# Uses bash, curl, sed, grep, java and docker.
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
GW="${GATEWAY_URL:-http://localhost:8080}"
PAYMENT_URL="${PAYMENT_URL:-http://localhost:8082}"
AUTH_HEALTH="${AUTHORIZATION_HEALTH_URL:-http://localhost:8183/actuator/health}"
SIM="${ACQUIRER_URL:-http://localhost:8090}"
JAR_VERSION="0.1.0-SNAPSHOT"
PAYMENT_JAR="$ROOT/services/payment-service/target/payment-service-$JAR_VERSION.jar"
AUTH_JAR="$ROOT/services/authorization-service/target/authorization-service-$JAR_VERSION.jar"
SIM_JAR="$ROOT/simulators/acquirer-simulator/target/acquirer-simulator-$JAR_VERSION.jar"
MYSQL="${MYSQL_CONTAINER:-paystream-mysql}"
SIM_KEY="${ACQUIRER_API_KEY:-local-acquirer-key-change-me}"   # the simulator's local-only key
PASSWORD="correct horse battery staple"
DIR="$(mktemp -d)"
PIDS=()
cleanup() {
  for pid in "${PIDS[@]}"; do kill "$pid" 2>/dev/null; wait "$pid" 2>/dev/null; done
  [[ ${#PIDS[@]} -gt 0 ]] && echo "  (simulator, authorization-service, payment-service stopped; logs in $DIR)"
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
sql() { docker exec "$MYSQL" sh -c "mysql -uroot -p\"\$MYSQL_ROOT_PASSWORD\" -N -B $1 -e \"$2\"" 2>/dev/null; }
wait_until() { for _ in $(seq 1 "$1"); do eval "$2" && return 0; sleep 1; done; return 1; }
# start NAME HEALTH_URL JAR ARGS... -> runs the jar in the background, waits until it is UP
start() {
  local name=$1 health=$2 jar=$3; shift 3
  java -jar "$jar" --spring.profiles.active=local "$@" >"$DIR/$name.log" 2>&1 &
  PIDS+=($!)
  wait_until 90 "curl -sf '$health' 2>/dev/null | grep -q '\"UP\"'"
}
# sim_calls REQUEST_ID -> how many times the bank received that request
sim_calls() { num calls "$(curl -s -H "X-Api-Key: $SIM_KEY" "$SIM/_sim/calls/$1")"; }
# pay TOKEN [CAPTURE_METHOD] -> creates and confirms in one call; PAY_ID, STATUS
pay() {
  call POST /v1/payments "$KEY" \
    "{\"amount\":125000,\"currency\":\"INR\",\"capture_method\":\"${2:-AUTOMATIC}\",\"confirm\":true,\"payment_method\":{\"type\":\"card\",\"token\":\"$1\"}}" \
    "pay-$RUN-$RANDOM"
  PAY_ID=$(json id "$BODY")
}
# settle ID SECONDS -> waits until the payment leaves the in-flight states; sets STATE and BODY
# (wait_until evals its condition in its own scope, where $1 is the timeout: hence SETTLING)
settle() {
  SETTLING=$1
  wait_until "${2:-20}" 'call GET "/v1/payments/$SETTLING" "$KEY"; STATE=$(json status "$BODY");
    [[ $STATUS == 200 && ! $STATE =~ ^(CREATED|AUTHORIZATION_PENDING|OUTCOME_UNKNOWN|CAPTURE_PENDING|CAPTURE_UNKNOWN)$ ]]'
  call GET "/v1/payments/$1" "$KEY"; STATE=$(json status "$BODY")
}
# The tables hold the UUID behind pay_...; the outbox row's partition_key is the public id.
uuid_of() { echo "(SELECT aggregate_id FROM outbox_events WHERE partition_key = '$1' LIMIT 1)"; }
history() {
  sql payment_db "SELECT GROUP_CONCAT(to_status ORDER BY id SEPARATOR ' ')
    FROM payment_status_history WHERE payment_id = $(uuid_of "$1")"
}
saga() { sql payment_db "SELECT CONCAT(status, ' ', current_step) FROM saga_instances WHERE id = $(uuid_of "$1")"; }
attempt() { sql authorization_db "SELECT CONCAT(status, ' ', resolved_via) FROM authorization_attempts WHERE acquirer_request_id = '$1'"; }

echo "Phase 7 E2E against $GW"
for jar in "$PAYMENT_JAR" "$AUTH_JAR" "$SIM_JAR"; do
  [[ -f $jar ]] || { fail "not built: $jar (./mvnw -B -DskipTests install)"; exit 1; }
done
for url in "$PAYMENT_URL/actuator/health" "$AUTH_HEALTH" "$SIM/actuator/health"; do
  if curl -sf "$url" >/dev/null 2>&1; then fail "already running: $url (stop it, this script runs its own)"; exit 1; fi
done

ACQUIRER_LATENCY_MIN=10ms ACQUIRER_LATENCY_MAX=50ms ACQUIRER_SLOW_DELAY=3s \
  start simulator "$SIM/actuator/health" "$SIM_JAR"
check '[[ $? == 0 ]]' "acquirer-simulator started (slow tokens: 3 s)"
start_authorization() {
  start authorization "$AUTH_HEALTH" "$AUTH_JAR" --paystream.acquirer.not-found-after=3s
  local r=$?; AUTH_PID=${PIDS[-1]}; return $r
}
start_authorization
check '[[ $? == 0 ]]' "authorization-service started (not-found-after 3 s)"
start payment "$PAYMENT_URL/actuator/health" "$PAYMENT_JAR" --paystream.saga.inquiry-backoff=1s,2s,4s,8s \
  --paystream.saga.void-backoff=1s,2s --paystream.saga.overdue-after=5s --paystream.payments.sweeper.interval=1s
check '[[ $? == 0 ]]' "payment-service started (short inquiry/void backoff, overdue 5 s, sweeper 1 s)"

echo "-- setup"
EMAIL="e2e-saga-$RUN@example.com"
call POST /v1/merchants "" "{\"display_name\":\"E2E Saga\",\"country\":\"IN\",\"default_currency\":\"INR\",\"owner\":{\"email\":\"$EMAIL\",\"password\":\"$PASSWORD\"}}"
check '[[ $STATUS == 201 ]]' "register merchant" "status $STATUS"
call POST /v1/auth/login "" "{\"email\":\"$EMAIL\",\"password\":\"$PASSWORD\"}"
ACCESS=$(json access_token "$BODY")
call POST /v1/api-keys "$ACCESS" '{"name":"e2e","mode":"test"}'
check '[[ $STATUS == 201 ]]' "create a test API key"
KEY=$(json secret "$BODY")

echo "-- approved, automatic capture"
pay tok_visa; AUTO_ID=$PAY_ID
check '[[ $STATUS == 202 && $(json status "$BODY") == AUTHORIZATION_PENDING ]]' \
  "create with confirm=true: 202, AUTHORIZATION_PENDING" "status $STATUS, $(json status "$BODY")"
START=$(date +%s%3N); settle "$PAY_ID"; MS=$(( $(date +%s%3N) - START ))
check '[[ $STATE == CAPTURED && $(num amount_captured "$BODY") == 125000 ]]' \
  "$PAY_ID: CAPTURED, 125000 captured (${MS} ms incl. polling; one laptop run, not a benchmark)" "$STATE"
check '[[ -n $(json authorized_at "$BODY") && -n $(json captured_at "$BODY") ]]' "  authorized_at and captured_at set"
check '[[ $(history "$PAY_ID") == "CREATED AUTHORIZATION_PENDING AUTHORIZED CAPTURE_PENDING CAPTURED" ]]' \
  "  history: CREATED AUTHORIZATION_PENDING AUTHORIZED CAPTURE_PENDING CAPTURED" "$(history "$PAY_ID")"
check '[[ $(sim_calls "$PAY_ID:authorize:1") == 1 && $(sim_calls "$PAY_ID:capture:1") == 1 ]]' \
  "  the bank saw authorize:1 once and capture:1 once"
check '[[ $(saga "$PAY_ID") == "COMPLETED DONE" ]]' "  saga COMPLETED" "$(saga "$PAY_ID")"

echo "-- declined"
pay tok_decline_insufficient_funds; settle "$PAY_ID"
check '[[ $STATE == DECLINED && $(json failure_code "$BODY") == insufficient_funds ]]' \
  "$PAY_ID: DECLINED, failure_code insufficient_funds" "$STATE $(json failure_code "$BODY")"

echo "-- the bank answers too late (UNKNOWN), then inquiries"
pay tok_timeout_then_success; ID1=$PAY_ID
pay tok_timeout_not_processed; ID2=$PAY_ID
settle "$ID1" 30
check '[[ $STATE == CAPTURED ]]' "$ID1 (processed, answer lost): CAPTURED" "$STATE"
check '[[ $(history "$ID1") == "CREATED AUTHORIZATION_PENDING OUTCOME_UNKNOWN AUTHORIZED CAPTURE_PENDING CAPTURED" ]]' \
  "  went through OUTCOME_UNKNOWN" "$(history "$ID1")"
check '[[ $(sim_calls "$ID1:authorize:1") == 1 ]]' "  authorize was never sent twice (inquired, not retried)"
settle "$ID2" 30
check '[[ $STATE == DECLINED && $(json failure_code "$BODY") == acquirer_not_processed ]]' \
  "$ID2 (never processed): DECLINED, acquirer_not_processed" "$STATE $(json failure_code "$BODY")"

echo "-- confirm as its own call; manual capture"
call POST /v1/payments "$KEY" '{"amount":5000,"currency":"INR","capture_method":"MANUAL","payment_method":{"type":"card","token":"tok_mastercard"}}' "pay-$RUN-m"
check '[[ $STATUS == 201 && $(json status "$BODY") == CREATED ]]' "create without confirm: 201, CREATED"
PAY_ID=$(json id "$BODY")
call POST "/v1/payments/$PAY_ID/confirm" "$KEY" "" "confirm-$RUN-m"
check '[[ $STATUS == 202 ]]' "POST /confirm: 202" "status $STATUS"
settle "$PAY_ID"
check '[[ $STATE == AUTHORIZED && $(num amount_capturable "$BODY") == 5000 && $(json brand "$BODY") == mastercard ]]' \
  "$PAY_ID: MANUAL stops at AUTHORIZED, 5000 capturable, brand mastercard" "$STATE"
check '[[ $(sim_calls "$PAY_ID:capture:1") == 0 ]]' "  no capture sent to the bank"
call POST "/v1/payments/$PAY_ID/confirm" "$KEY" "" "confirm-$RUN-m2"
check '[[ $STATUS == 409 ]]' "confirm again with a new key: 409" "status $STATUS"

echo "-- confirm after expires_at"
call POST /v1/payments "$KEY" '{"amount":5000,"currency":"INR","payment_method":{"type":"card","token":"tok_visa"}}' "pay-$RUN-x"
PAY_ID=$(json id "$BODY")
sql payment_db "UPDATE payments SET expires_at = NOW(6) - INTERVAL 1 MINUTE WHERE id = $(uuid_of "$PAY_ID")"
call POST "/v1/payments/$PAY_ID/confirm" "$KEY" "" "confirm-$RUN-x"
check '[[ $STATUS == 422 && $(json code "$BODY") == PAYMENT_EXPIRED ]]' "$PAY_ID: 422 PAYMENT_EXPIRED" "status $STATUS"

echo "-- capture declined on an automatic payment: cancelled and voided (P7-7)"
pay tok_capture_declined; settle "$PAY_ID"
check '[[ $STATE == CANCELLED && $(json cancellation_reason "$BODY") == capture_failed ]]' \
  "$PAY_ID: CANCELLED, cancellation_reason capture_failed" "$STATE $(json cancellation_reason "$BODY")"
wait_until 15 '[[ $(sim_calls "$PAY_ID:void:1") == 1 ]]'
check '[[ $(sim_calls "$PAY_ID:void:1") == 1 ]]' "  the authorization was voided at the bank (void:1 once)"
wait_until 15 '[[ $(saga "$PAY_ID") == "COMPLETED DONE" ]]'
check '[[ $(saga "$PAY_ID") == "COMPLETED DONE" ]]' "  saga COMPLETED after the void" "$(saga "$PAY_ID")"

# authorized_manual TOKEN -> PAY_ID: a MANUAL payment the bank approved (AUTHORIZED)
authorized_manual() { pay "$1" MANUAL; settle "$PAY_ID"; }
cancel() { call POST "/v1/payments/$1/cancel" "$KEY" "" "cancel-$RUN-$RANDOM"; }
# until_saga ID STATE SECONDS -> waits for the saga's "status step"
until_saga() { wait_until "${3:-20}" '[[ $(saga "'"$1"'") == "'"$2"'" ]]'; }

echo "-- 7d: the merchant captures a MANUAL payment"
authorized_manual tok_visa
call POST "/v1/payments/$PAY_ID/capture" "$KEY" '{"amount":100000}' "capture-$RUN-1"
check '[[ $STATUS == 202 && $(json status "$BODY") == CAPTURE_PENDING ]]' \
  "capture 100000 of the authorized 125000: 202 CAPTURE_PENDING" "status $STATUS"
settle "$PAY_ID"
check '[[ $STATE == CAPTURED && $(num amount_captured "$BODY") == 100000 ]]' \
  "$PAY_ID: CAPTURED, 100000 captured (the rest of the hold is released by the bank)" "$STATE"
check '[[ $(sim_calls "$PAY_ID:capture:1") == 1 ]]' "  the bank saw capture:1 once"
call POST "/v1/payments/$AUTO_ID/capture" "$KEY" "" "capture-$RUN-2"
check '[[ $STATUS == 409 && $(json code "$BODY") == CAPTURE_NOT_ALLOWED ]]' \
  "capture of an AUTOMATIC payment: 409 CAPTURE_NOT_ALLOWED" "status $STATUS $(json code "$BODY")"

echo "-- 7d: cancel an AUTHORIZED payment -> CANCELLED now, the hold voided after (P7-6)"
authorized_manual tok_visa
cancel "$PAY_ID"
check '[[ $STATUS == 200 && $(json status "$BODY") == CANCELLED ]]' "$PAY_ID: cancel 200, CANCELLED at once" "status $STATUS"
until_saga "$PAY_ID" "COMPLETED DONE"
check '[[ $(saga "$PAY_ID") == "COMPLETED DONE" && $(sim_calls "$PAY_ID:void:1") == 1 ]]' \
  "  the bank voided it (void:1 once), saga COMPLETED" "$(saga "$PAY_ID")"

echo "-- 7d: the bank is down for the first void -> a new void request id (§15.2)"
authorized_manual tok_void_unavailable_once
cancel "$PAY_ID"
check '[[ $STATUS == 200 ]]' "$PAY_ID: cancel 200 (the bank will answer the void with 503)"
until_saga "$PAY_ID" "COMPLETED DONE" 30
check '[[ $(saga "$PAY_ID") == "COMPLETED DONE" ]]' "  the void eventually landed: saga COMPLETED" "$(saga "$PAY_ID")"
check '[[ $(sim_calls "$PAY_ID:void:1") == 1 && $(sim_calls "$PAY_ID:void:2") == 1 ]]' \
  "  void:1 POSTed once (503, then inquired until 'not processed'), void:2 POSTed once (VOIDED)" \
  "void:1 $(sim_calls "$PAY_ID:void:1"), void:2 $(sim_calls "$PAY_ID:void:2")"

echo "-- 7d: an authorization never captured expires -> EXPIRED + void (P7-11)"
authorized_manual tok_visa
sql payment_db "UPDATE payments SET expires_at = NOW(6) - INTERVAL 1 SECOND WHERE id = $(uuid_of "$PAY_ID")"
wait_until 15 'call GET "/v1/payments/$PAY_ID" "$KEY"; [[ $(json status "$BODY") == EXPIRED ]]'
check '[[ $(json status "$BODY") == EXPIRED ]]' "$PAY_ID: the sweeper expired it" "$(json status "$BODY")"
until_saga "$PAY_ID" "COMPLETED DONE"
check '[[ $(sim_calls "$PAY_ID:void:1") == 1 ]]' "  and the hold was voided (void:1 once)"

echo "-- 7d chaos: authorization-service killed during a POST to the bank, then down (F7-d, F7-e)"
pay tok_timeout_then_success; INFLIGHT=$PAY_ID   # the bank approves, then answers after 3 s
wait_until 10 '[[ $(sim_calls "$INFLIGHT:authorize:1") == 1 ]]'
kill -9 "$AUTH_PID"; wait "$AUTH_PID" 2>/dev/null
check '[[ $(sim_calls "$INFLIGHT:authorize:1") == 1 ]]' \
  "kill -9 authorization-service while the bank holds $INFLIGHT's POST (TX1 done, TX2 never)"
DOWN=()
for i in 1 2 3; do pay tok_visa; DOWN+=("$PAY_ID"); done
check '[[ ${#DOWN[@]} == 3 && $STATUS == 202 ]]' "3 more payments confirmed while it is down: 202"
sleep 7
OVERDUE=$(curl -s "$PAYMENT_URL/actuator/prometheus" | grep '^paystream_saga_overdue' | awk '{print $2}')
check '[[ ${OVERDUE%.0} -ge 4 ]]' "after 7 s: paystream_saga_overdue = $OVERDUE (>= 4), and nothing was re-sent" "got $OVERDUE"
check '[[ $(sql payment_db "SELECT COUNT(*) FROM outbox_events WHERE partition_key = '"'$INFLIGHT'"' AND event_type = '"'authorization.authorize_payment'"'") == 1 ]]' \
  "  $INFLIGHT still has exactly one authorize command (P7-3)"
START=$(date +%s)
start_authorization
check '[[ $? == 0 ]]' "authorization-service started again"
ALL_OK=1
for id in "$INFLIGHT" "${DOWN[@]}"; do
  settle "$id" 120
  [[ $STATE == CAPTURED && $(sim_calls "$id:authorize:1") == 1 && $(sim_calls "$id:capture:1") == 1 ]] || { ALL_OK=0; echo "    $id: $STATE, authorize:1 x$(sim_calls "$id:authorize:1")"; }
done
check '[[ $ALL_OK == 1 ]]' \
  "all 4 CAPTURED $(( $(date +%s) - START )) s after the restart; the bank saw each authorize and capture once"
check '[[ $(attempt "$INFLIGHT:authorize:1") == "SUCCEEDED INQUIRY" ]]' \
  "  $INFLIGHT: the crashed POST was resolved by inquiry (SUCCEEDED via INQUIRY), not POSTed again"

echo "-- nothing stuck, nothing dead-lettered"
# This run's payments only: data left by an earlier run (make down keeps volumes) can legitimately
# end STUCK, e.g. replies consumed after the in-memory simulator forgot its authorizations.
STUCK=$(sql payment_db "SELECT COUNT(*) FROM saga_instances s JOIN payments p ON p.id = s.id
  WHERE s.status = 'STUCK' AND p.merchant_id = (SELECT merchant_id FROM payments WHERE id = $(uuid_of "$AUTO_ID"))")
check '[[ $STUCK == 0 ]]' "no saga of this run is STUCK" "got $STUCK"
DLT=$(curl -s "$PAYMENT_URL/actuator/prometheus" | grep '^paystream_consumer_dlt_total' | awk '{s += $2} END {print s + 0}')
check '[[ $DLT == 0 ]]' "no reply dead-lettered (paystream_consumer_dlt_total = $DLT)"
check '[[ $(sql payment_db "SELECT COUNT(*) FROM outbox_events WHERE published_at IS NULL") == 0 ]]' \
  "payment outbox drained"

echo
if [[ $FAILED == 0 ]]; then echo "Phase 7 E2E: all checks passed"; else echo "Phase 7 E2E: FAILURES above"; fi
exit $FAILED
