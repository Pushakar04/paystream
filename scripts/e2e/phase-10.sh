#!/usr/bin/env bash
# Phase 10 end-to-end check: signed webhooks (docs/phases/phase-10-webhooks.md).
# Exit criteria (blueprint §19.2) and more:
#   - A FAILING ENDPOINT FOLLOWS THE RETRY SCHEDULE: the receiver fails 2 deliveries on purpose, the
#     3rd attempt succeeds, the gaps follow the (compressed) schedule; a receiver that keeps failing
#     is DEAD after the last attempt, and a manual redelivery then delivers it (F10-a);
#   - THE README'S VERIFICATION SAMPLE WORKS: every delivery here is checked by
#     samples/webhook-receiver/WebhookReceiver.java (signature over the raw body, 5-minute window),
#     and the body it verified is the one GET /v1/events/{id} returns;
#   - secret rotation: during the overlap the receiver's old secret still verifies, then its new one;
#     a rotation with no overlap (a leaked secret) makes the old one fail at once (F10-k);
#   - an SSRF URL is refused at registration (F10-e); a forged signature is refused by the receiver.
#
# Prerequisites:
#   make up-lite                              # or make up
#   merchant-service and api-gateway running with profile "local", built from this branch
#   BUILT but NOT running (this script starts them):
#     acquirer-simulator, authorization-service, payment-service, notification-service
#     ./mvnw -B -DskipTests install
#   On a MySQL volume created before Phase 10: make db-grants (once)
#   Port 4242 free (the sample receiver)
# Then:  bash scripts/e2e/phase-10.sh      (Linux/macOS, or Git Bash on Windows)
#
# Timings used here: retry schedule 1s,2s,2s (4 attempts) instead of ~3 days, scheduler pass every
# 200 ms, no jitter. The run takes about 1-2 minutes.
#
# Uses bash, curl, sed, grep, awk and java.
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
GW="${GATEWAY_URL:-http://localhost:8080}"
PAYMENT_URL="${PAYMENT_URL:-http://localhost:8082}"
AUTH_HEALTH="${AUTHORIZATION_HEALTH_URL:-http://localhost:8183/actuator/health}"
NOTIF_MGMT="${NOTIFICATION_MANAGEMENT_URL:-http://localhost:8185}"
SIM="${ACQUIRER_URL:-http://localhost:8090}"
RECEIVER_PORT="${RECEIVER_PORT:-4242}"
RECEIVER="http://127.0.0.1:$RECEIVER_PORT"
JAR_VERSION="0.1.0-SNAPSHOT"
SIM_JAR="$ROOT/simulators/acquirer-simulator/target/acquirer-simulator-$JAR_VERSION.jar"
AUTH_JAR="$ROOT/services/authorization-service/target/authorization-service-$JAR_VERSION.jar"
PAYMENT_JAR="$ROOT/services/payment-service/target/payment-service-$JAR_VERSION.jar"
NOTIF_JAR="$ROOT/services/notification-service/target/notification-service-$JAR_VERSION.jar"
SAMPLE="$ROOT/samples/webhook-receiver/WebhookReceiver.java"
PASSWORD="correct horse battery staple"
DIR="$(mktemp -d)"
PIDS=()
RECEIVER_PID=""
cleanup() {
  [[ -n $RECEIVER_PID ]] && kill "$RECEIVER_PID" 2>/dev/null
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
wait_until() { for _ in $(seq 1 "$1"); do eval "$2" && return 0; sleep 1; done; return 1; }
start() {
  local name=$1 health=$2 jar=$3; shift 3
  java -jar "$jar" --spring.profiles.active=local "$@" >>"$DIR/$name.log" 2>&1 &
  PIDS+=($!)
  wait_until 90 "curl -sf '$health' 2>/dev/null | grep -q '\"UP\"'"
}
# receiver SECRETS -> (re)starts the README's sample receiver with these secrets (comma-separated)
receiver() {
  [[ -n $RECEIVER_PID ]] && { kill "$RECEIVER_PID" 2>/dev/null; wait "$RECEIVER_PID" 2>/dev/null; }
  WEBHOOK_SECRETS="$1" PORT="$RECEIVER_PORT" java "$SAMPLE" >>"$DIR/receiver.log" 2>&1 &
  RECEIVER_PID=$!
  wait_until 30 "curl -s -o /dev/null '$RECEIVER/_control/received'"
}
received() { curl -s "$RECEIVER/_control/received"; }
fail_next() { curl -s -X POST "$RECEIVER/_control/fail?count=$1" >/dev/null; }
# pay -> creates and confirms an AUTOMATIC payment of 125000; PAY_ID
pay() {
  call POST /v1/payments "$KEY" \
    '{"amount":125000,"currency":"INR","confirm":true,"payment_method":{"type":"card","token":"tok_visa"}}' \
    "pay-$RUN-$RANDOM"
  PAY_ID=$(json id "$BODY")
}
# newest -> the endpoint's newest delivery: DELIVERY (whd_), EVENT (evt_), DSTATUS, ATTEMPTS
newest() {
  call GET "/v1/webhook-endpoints/$ENDPOINT/deliveries?limit=1" "$KEY"
  DELIVERY=$(json id "$BODY"); EVENT=$(json event_id "$BODY")
  DSTATUS=$(json status "$BODY"); ATTEMPTS=$(num attempt_count "$BODY")
}
# the "attempts" array of a GET /v1/webhook-deliveries/{id} BODY (not last_attempt, which repeats one)
attempt_list() { sed 's/.*"attempts":\[//' <<<"$BODY"; }
attempt_codes() {
  call GET "/v1/webhook-deliveries/$1" "$KEY"
  attempt_list | grep -o '"status_code":[0-9]*' | cut -d: -f2 | paste -sd, -
}

echo "Phase 10 E2E against $GW (sample receiver on $RECEIVER)"
for jar in "$SIM_JAR" "$AUTH_JAR" "$PAYMENT_JAR" "$NOTIF_JAR"; do
  [[ -f $jar ]] || { fail "not built: $jar (./mvnw -B -DskipTests install)"; exit 1; }
done
for url in "$SIM/actuator/health" "$AUTH_HEALTH" "$PAYMENT_URL/actuator/health" "$NOTIF_MGMT/actuator/health" "$RECEIVER/_control/received"; do
  if curl -s -o /dev/null "$url" 2>/dev/null; then fail "already running: $url (stop it, this script runs its own)"; exit 1; fi
done

ACQUIRER_LATENCY_MIN=10ms ACQUIRER_LATENCY_MAX=50ms start simulator "$SIM/actuator/health" "$SIM_JAR"
check '[[ $? == 0 ]]' "acquirer-simulator started"
start authorization "$AUTH_HEALTH" "$AUTH_JAR"
check '[[ $? == 0 ]]' "authorization-service started"
start payment "$PAYMENT_URL/actuator/health" "$PAYMENT_JAR"
check '[[ $? == 0 ]]' "payment-service started"
start notification "$NOTIF_MGMT/actuator/health" "$NOTIF_JAR" \
  --paystream.webhooks.retry-schedule=1s,2s,2s --paystream.webhooks.jitter=0 \
  --paystream.webhooks.scheduler.interval=200ms
check '[[ $? == 0 ]]' "notification-service started (schedule 1s,2s,2s: 4 attempts; no jitter)"

echo "-- setup"
EMAIL="e2e-webhooks-$RUN@example.com"
call POST /v1/merchants "" "{\"display_name\":\"E2E Webhooks\",\"country\":\"IN\",\"default_currency\":\"INR\",\"owner\":{\"email\":\"$EMAIL\",\"password\":\"$PASSWORD\"}}"
check '[[ $STATUS == 201 ]]' "register merchant" "status $STATUS"
call POST /v1/auth/login "" "{\"email\":\"$EMAIL\",\"password\":\"$PASSWORD\"}"
ACCESS=$(json access_token "$BODY")
call POST /v1/api-keys "$ACCESS" '{"name":"e2e","mode":"test"}'
check '[[ $STATUS == 201 ]]' "create a test API key"
KEY=$(json secret "$BODY")

echo "-- registration refuses URLs into our own network (F10-e)"
for url in "https://169.254.169.254/latest/meta-data" "https://10.0.0.7/hooks" "http://example.com/hooks"; do
  call POST /v1/webhook-endpoints "$KEY" "{\"url\":\"$url\",\"enabled_events\":[\"*\"]}"
  check '[[ $STATUS == 422 && $(json code "$BODY") == URL_NOT_ALLOWED ]]' "$url: 422 URL_NOT_ALLOWED" "status $STATUS"
done

echo "-- a payment reaches the README's sample receiver, signed"
call POST /v1/webhook-endpoints "$KEY" "{\"url\":\"http://localhost:$RECEIVER_PORT/webhooks\",\"enabled_events\":[\"payment.captured\"]}"
check '[[ $STATUS == 201 ]]' "test-mode endpoint http://localhost:$RECEIVER_PORT/webhooks for payment.captured" "status $STATUS: $BODY"
ENDPOINT=$(json id "$BODY"); SECRET1=$(json secret "$BODY")
receiver "$SECRET1"
check '[[ $? == 0 ]]' "sample receiver started with the endpoint's secret"
START=$(date +%s%N)
pay; FIRST_PAY=$PAY_ID
wait_until 30 '[[ $(received) == *"payment.captured verified"* ]]'
ELAPSED_MS=$(( ($(date +%s%N) - START) / 1000000 ))
check '[[ $(received) == *"payment.captured verified"* ]]' \
  "$FIRST_PAY: payment.captured verified by the receiver ${ELAPSED_MS} ms after the payment request (one sample, not a p95)" "$(received)"
newest
check '[[ $DSTATUS == succeeded && $ATTEMPTS == 1 ]]' "  delivery $DELIVERY: succeeded, 1 attempt" "$DSTATUS $ATTEMPTS"
call GET "/v1/events/$EVENT" "$KEY"
API_BODY="$BODY"
VERIFIED_BODY=$(grep "VERIFIED $EVENT " "$DIR/receiver.log" | head -1 | sed "s/^VERIFIED $EVENT payment.captured //")
check '[[ -n $API_BODY && $API_BODY == "$VERIFIED_BODY" ]]' "  GET /v1/events/$EVENT returns exactly the bytes the receiver verified"
check '[[ $(json id "$(grep -o "\"data\":{\"object\":{[^}]*" <<<"$API_BODY")") == "$FIRST_PAY" ]]' \
  "  the body is the public event: data.object.id = $FIRST_PAY"
check '[[ $API_BODY != *producer* && $API_BODY != *correlation_id* ]]' "  no internal fields (producer, correlation_id)"

echo "-- a failing endpoint follows the retry schedule (exit criterion)"
fail_next 2
pay
wait_until 30 '[[ $(received | grep -c "payment.captured verified") -ge 2 ]]'
newest
CODES=$(attempt_codes "$DELIVERY")
check '[[ $DSTATUS == succeeded && $CODES == "503,503,200" ]]' \
  "$PAY_ID: 503, 503, then 200 on the 3rd attempt" "$DSTATUS $CODES"
call GET "/v1/webhook-deliveries/$DELIVERY" "$KEY"
STARTS=($(attempt_list | grep -o '"started_at":"[^"]*"' | cut -d'"' -f4))
gap() { echo $(( $(date -d "$2" +%s%3N) - $(date -d "$1" +%s%3N) )); }
if [[ ${#STARTS[@]} == 3 ]]; then
  G1=$(gap "${STARTS[0]}" "${STARTS[1]}"); G2=$(gap "${STARTS[1]}" "${STARTS[2]}")
  check '[[ $G1 -ge 1000 && $G1 -lt 1800 && $G2 -ge 2000 && $G2 -lt 2800 ]]' \
    "  gaps ${G1} ms and ${G2} ms: the schedule's 1 s and 2 s, never early (+ up to a 200 ms pass)"
else
  fail "  expected 3 attempts, got ${#STARTS[@]}"
fi

echo "-- a receiver that stays down: DEAD after the last attempt, then a manual redelivery"
fail_next 99
pay
wait_until 30 'newest; [[ $DSTATUS == dead ]]'
check '[[ $DSTATUS == dead && $ATTEMPTS == 4 && $(json dead_reason "$BODY") == schedule_exhausted ]]' \
  "$PAY_ID: DEAD schedule_exhausted after 4 attempts (1 + the 3 waits)" "$DSTATUS $ATTEMPTS"
DEAD_DELIVERY=$DELIVERY
fail_next 0
call POST "/v1/webhook-deliveries/$DEAD_DELIVERY/redeliver" "$KEY"
check '[[ $STATUS == 202 && $(json status "$BODY") == pending ]]' "redeliver: 202, pending" "status $STATUS"
call POST "/v1/webhook-deliveries/$DEAD_DELIVERY/redeliver" "$KEY"
check '[[ $STATUS == 409 && $(json code "$BODY") == DELIVERY_IN_PROGRESS ]] || [[ $STATUS == 202 ]]' \
  "  a second redelivery while it is in progress: 409 DELIVERY_IN_PROGRESS (or 202 if the first already finished)" "status $STATUS"
wait_until 15 'call GET "/v1/webhook-deliveries/$DEAD_DELIVERY" "$KEY"; [[ $(json status "$BODY") == succeeded ]]'
check '[[ $(json status "$BODY") == succeeded && $BODY == *'"'"'"redelivery":true'"'"'* ]]' \
  "  delivered by the redelivery, logged as one (attempt $(num attempt_count "$BODY"))"

echo "-- secret rotation"
call POST "/v1/webhook-endpoints/$ENDPOINT/rotate-secret" "$KEY" '{"expire_previous_in":"PT1H"}'
SECRET2=$(json secret "$BODY")
check '[[ $STATUS == 200 && -n $SECRET2 && $SECRET2 != "$SECRET1" ]]' "rotate (1 h overlap): new secret" "status $STATUS"
BEFORE=$(received | grep -c "payment.captured verified")
pay
wait_until 30 '[[ $(received | grep -c "payment.captured verified") -gt $BEFORE ]]'
check '[[ $(received | grep -c "payment.captured verified") -gt $BEFORE ]]' "  the receiver, still on the OLD secret, verifies (both signatures sent)"
receiver "$SECRET2"
pay
wait_until 30 '[[ $(received | grep -c "payment.captured verified") -ge 1 ]]'
check '[[ $(received | grep -c "payment.captured verified") -ge 1 ]]' "  the receiver redeployed with only the NEW secret verifies"
call POST "/v1/webhook-endpoints/$ENDPOINT/rotate-secret" "$KEY" '{"expire_previous_in":"PT0S"}'
check '[[ $STATUS == 200 ]]' "rotate with no overlap (the secret leaked, F10-k)"
pay
wait_until 30 '[[ $(received) == *"payment.captured rejected"* ]]'
check '[[ $(received) == *"payment.captured rejected"* ]]' "  the receiver's now-old secret no longer verifies: rejected (400), retried by Paystream"

echo "-- the receiver refuses forged requests"
FORGED=$(curl -s -o /dev/null -w '%{http_code}' -X POST "$RECEIVER/webhooks" -H 'Content-Type: application/json' \
  -H "Paystream-Event-Id: evt_forged" -H "Paystream-Signature: t=$(date +%s),v1=$(printf '0%.0s' $(seq 1 64))" -d '{"type":"payment.captured"}')
check '[[ $FORGED == 400 ]]' "a request signed with a made-up signature: 400" "status $FORGED"
OLD_T=$(( $(date +%s) - 600 ))
REPLAY=$(curl -s -o /dev/null -w '%{http_code}' -X POST "$RECEIVER/webhooks" -H 'Content-Type: application/json' \
  -H "Paystream-Event-Id: evt_replay" -H "Paystream-Signature: t=$OLD_T,v1=$(printf '0%.0s' $(seq 1 64))" -d '{}')
check '[[ $REPLAY == 400 ]]' "a 10-minute-old timestamp: 400" "status $REPLAY"

echo "-- nothing dead-lettered"
check '[[ $(curl -s "$NOTIF_MGMT/actuator/prometheus" | grep "^paystream_consumer_dlt_total" | awk "{s += \$2} END {print s + 0}") == 0 ]]' \
  "notification-service dead-lettered no payment event"

echo
if [[ $FAILED == 0 ]]; then echo "Phase 10 E2E: all checks passed"; else echo "Phase 10 E2E: FAILED (logs in $DIR)"; exit 1; fi
