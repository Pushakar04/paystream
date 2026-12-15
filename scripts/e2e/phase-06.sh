#!/usr/bin/env bash
# Phase 6 end-to-end check: events leave through the transactional outbox, including the two exit
# criteria (docs/phases/phase-06-outbox.md §6.2, §6.3):
#   1. the service is killed right after a commit, before its relay sent the event -> after a
#      restart, the event is still delivered;
#   2. all Kafka brokers are down -> the payment API keeps working, events wait in the outbox and
#      drain in order once Kafka is back.
# and the first consumer (6c, §6.4): a revoked API key is rejected by the gateway via
# api_key.revoked on Kafka, with no Redis pub/sub, even while Redis is down.
#
# Prerequisites:
#   make up                                   # 3-broker Kafka (make up-lite works too)
#   merchant-service and api-gateway running with profile "local", built from this branch
#   payment-service BUILT but NOT running:     ./mvnw -pl services/payment-service -am -DskipTests install
#     (this script starts it, kills it with SIGKILL and starts it again)
# Then:  bash scripts/e2e/phase-06.sh      (Linux/macOS, or Git Bash on Windows)
#
# The Kafka part STOPS every paystream-kafka-N container and starts them again on exit, even if a
# check fails. Skip it with SKIP_KAFKA_OUTAGE=1. The revocation part stops Redis for a few seconds
# in the same way; skip that with SKIP_REDIS_OUTAGE=1.
#
# Uses bash, curl, sed, grep, java and docker.
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
GW="${GATEWAY_URL:-http://localhost:8080}"
PAYMENT_URL="${PAYMENT_URL:-http://localhost:8082}"
PAYMENT_JAR="${PAYMENT_JAR:-$ROOT/services/payment-service/target/payment-service-0.1.0-SNAPSHOT.jar}"
K1="${KAFKA_CONTAINER:-paystream-kafka-1}"
MYSQL="${MYSQL_CONTAINER:-paystream-mysql}"
REDIS_CONTAINER="${REDIS_CONTAINER:-paystream-redis}"
BOOT="localhost:19092"
PASSWORD="correct horse battery staple"
DIR="$(mktemp -d)"
PAYMENT_PID=""
STOPPED_BROKERS=""
REDIS_STOPPED=0
cleanup() {
  if [[ $REDIS_STOPPED == 1 ]]; then docker start "$REDIS_CONTAINER" >/dev/null && echo "  (Redis started again)"; fi
  if [[ -n $STOPPED_BROKERS ]]; then docker start $STOPPED_BROKERS >/dev/null && echo "  (Kafka brokers started again)"; fi
  if [[ -n $PAYMENT_PID ]]; then kill "$PAYMENT_PID" 2>/dev/null; wait "$PAYMENT_PID" 2>/dev/null; echo "  (payment-service stopped; logs in $DIR)"; fi
}
trap cleanup EXIT
FAILED=0
RUN="$(date +%s)-$RANDOM"

pass() { printf '  \033[32mPASS\033[0m %s\n' "$1"; }
fail() { printf '  \033[31mFAIL\033[0m %s\n' "$1"; FAILED=1; }
check() { if eval "$1"; then pass "$2"; else fail "$2${3:+ ($3)}"; fi; }
json() { grep -o "\"$1\":\"[^\"]*\"" <<<"$2" | head -1 | sed "s/^\"$1\":\"//; s/\"$//"; }
# call METHOD PATH TOKEN [JSON] [IDEMPOTENCY_KEY] -> STATUS, BODY
call() {
  local args=(-s -o "$DIR/body" -w '%{http_code}' -X "$1" "$GW$2")
  [[ -n "${3:-}" ]] && args+=(-H "Authorization: Bearer $3")
  [[ -n "${4:-}" ]] && args+=(-H 'Content-Type: application/json' -d "$4")
  [[ -n "${5:-}" ]] && args+=(-H "Idempotency-Key: $5")
  STATUS=$(curl "${args[@]}"); BODY=$(cat "$DIR/body")
}
# sql DB QUERY -> rows, tab separated (root password read inside the container)
sql() { docker exec "$MYSQL" sh -c "mysql -uroot -p\"\$MYSQL_ROOT_PASSWORD\" -N -B $1 -e \"$2\"" 2>/dev/null; }
# events TOPIC -> "key|event_type" lines, from the beginning, in partition order
events() {
  docker exec "$K1" /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server "$BOOT" --topic "$1" \
    --from-beginning --timeout-ms "${2:-10000}" --property print.key=true --property 'key.separator=|' 2>/dev/null \
    | sed -E 's/^([^|]*)\|.*"event_type": ?"([^"]*)".*$/\1|\2/'
}
# start_payment RELAY_ENABLED -> starts payment-service in the background and waits until it is UP
start_payment() {
  OUTBOX_RELAY_ENABLED="$1" java -jar "$PAYMENT_JAR" --spring.profiles.active=local >"$DIR/payment-$1-$RANDOM.log" 2>&1 &
  PAYMENT_PID=$!
  for _ in $(seq 1 90); do
    curl -sf "$PAYMENT_URL/actuator/health" 2>/dev/null | grep -q '"UP"' && return 0
    sleep 1
  done
  return 1
}
# wait_until SECONDS CONDITION
wait_until() { for _ in $(seq 1 "$1"); do eval "$2" && return 0; sleep 1; done; return 1; }
REDIS_CLI=(docker exec "$REDIS_CONTAINER" sh -c 'redis-cli -a "$REDIS_PASSWORD" --no-auth-warning "$@"' redis-cli)
# group_lag GROUP -> total lag of a consumer group on merchant.events
group_lag() {
  docker exec "$K1" /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server "$BOOT" --describe --group "$1" 2>/dev/null \
    | awk '$2 == "paystream.merchant.events.v1" && $6 ~ /^[0-9]+$/ { lag += $6 } END { print lag + 0 }'
}
# new_key NAME -> KEY (plaintext), KEY_ID, PREFIX (12 chars, as in the Redis key apikey:<prefix>)
new_key() {
  call POST /v1/api-keys "$ACCESS" "{\"name\":\"$1\",\"mode\":\"test\"}"
  KEY_SECRET=$(json secret "$BODY"); KEY_ID=$(json id "$BODY"); PREFIX=$(json prefix "$BODY"); PREFIX=${PREFIX#ps_test_}
}
# until_401 KEY -> polls the gateway with KEY until 401 (max 15 s); sets STATUS and ELAPSED (ms)
until_401() {
  local start; start=$(date +%s%3N)
  for _ in $(seq 1 300); do
    call GET /v1/merchants/me "$1"; [[ $STATUS == 401 ]] && break; sleep 0.05
  done
  ELAPSED=$(( $(date +%s%3N) - start ))
}
pending() { sql payment_db "SELECT COUNT(*) FROM outbox_events WHERE published_at IS NULL"; }

echo "Phase 6 E2E against $GW"
if [[ ! -f $PAYMENT_JAR ]]; then fail "payment-service jar not found: $PAYMENT_JAR (build it first)"; exit 1; fi
if curl -sf "$PAYMENT_URL/actuator/health" >/dev/null 2>&1; then fail "payment-service is already running on $PAYMENT_URL: stop it, this script runs its own"; exit 1; fi
start_payment true; R=$?
check '[[ $R == 0 ]]' "payment-service started (relay on)"

echo "-- setup"
EMAIL="e2e-outbox-$RUN@example.com"
call POST /v1/merchants "" "{\"display_name\":\"E2E Outbox\",\"country\":\"IN\",\"default_currency\":\"INR\",\"owner\":{\"email\":\"$EMAIL\",\"password\":\"$PASSWORD\"}}"
check '[[ $STATUS == 201 ]]' "register merchant" "status $STATUS"
MER=$(grep -o '"merchant":{"id":"[^"]*"' <<<"$BODY" | cut -d'"' -f6)
call POST /v1/auth/login "" "{\"email\":\"$EMAIL\",\"password\":\"$PASSWORD\"}"
ACCESS=$(json access_token "$BODY")
call POST /v1/api-keys "$ACCESS" '{"name":"e2e","mode":"test"}'
check '[[ $STATUS == 201 ]]' "create a test API key"
KEY=$(json secret "$BODY")
call POST /v1/api-keys "$ACCESS" '{"name":"to-revoke","mode":"test"}'
DOOMED=$(json id "$BODY")
call DELETE "/v1/api-keys/$DOOMED" "$ACCESS"
check '[[ $STATUS == 204 ]]' "revoke a second key ($DOOMED)"

PAYMENT='{"amount":125000,"currency":"INR","payment_method":{"type":"card","token":"tok_visa"}}'
# create_payment -> PAY_ID
create_payment() { call POST /v1/payments "$KEY" "$PAYMENT" "pay-$RUN-$RANDOM"; PAY_ID=$(json id "$BODY"); }

echo "-- merchant-service publishes through its outbox"
wait_until 20 '[[ $(events paystream.merchant.events.v1 3000 | grep -c "^$MER|") -ge 4 ]]'
MERCHANT_EVENTS=$(events paystream.merchant.events.v1 | grep "^$MER|" | cut -d'|' -f2 | tr '\n' ' ')
check '[[ $MERCHANT_EVENTS == "merchant.registered api_key.created api_key.created api_key.revoked " ]]' \
  "merchant topic, key $MER: registered, 2 x key created, key revoked, in that order" "got: $MERCHANT_EVENTS"

echo "-- revocation reaches the gateway over Kafka (6c)"
check '[[ $("${REDIS_CLI[@]}" PUBSUB NUMSUB apikey-revocations | tail -1) == 0 ]]' \
  "nobody subscribes to the old Redis pub/sub channel any more"
new_key "leaked"
call GET /v1/merchants/me "$KEY_SECRET"
check '[[ $STATUS == 200 ]]' "a new key works through the gateway"
check '[[ $("${REDIS_CLI[@]}" EXISTS "apikey:$PREFIX") == 1 ]]' "  and is cached in Redis (apikey:$PREFIX)"
call DELETE "/v1/api-keys/$KEY_ID" "$ACCESS"
check '[[ $STATUS == 204 ]]' "revoke it"
until_401 "$KEY_SECRET"
check '[[ $STATUS == 401 && $ELAPSED -lt 10000 ]]' \
  "revoked key rejected after ${ELAPSED} ms (measured; < 10 s, the L1 TTL, so it came from the event)" "status $STATUS"
check '[[ $("${REDIS_CLI[@]}" EXISTS "apikey:$PREFIX") == 0 ]]' "  its Redis entry is gone"
wait_until 10 '[[ $(group_lag api-gateway) == 0 ]]'
check '[[ $(group_lag api-gateway) == 0 ]]' "  consumer group api-gateway has no lag (committed after the delete)"
check '[[ $(docker exec "$K1" /opt/kafka/bin/kafka-topics.sh --bootstrap-server "$BOOT" --describe --topic paystream.merchant.events.v1.api-gateway.dlt 2>/dev/null | grep -c "Partition: ") == 3 ]]' \
  "the gateway's dead-letter topic exists (3 partitions)"
if [[ ${SKIP_REDIS_OUTAGE:-0} == 1 ]]; then
  echo "  (revoke while Redis is down: skipped, SKIP_REDIS_OUTAGE=1)"
else
  new_key "revoked-without-redis"
  call GET /v1/merchants/me "$KEY_SECRET"
  check '[[ $STATUS == 200 ]]' "another key works (cached in the gateway)"
  docker stop "$REDIS_CONTAINER" >/dev/null; REDIS_STOPPED=1
  call DELETE "/v1/api-keys/$KEY_ID" "$ACCESS"
  check '[[ $STATUS == 204 ]]' "Redis stopped: revoke still 204 (before 6c: 503)" "status $STATUS"
  until_401 "$KEY_SECRET"
  check '[[ $STATUS == 401 ]]' "  the key is rejected after ${ELAPSED} ms, Redis still down" "status $STATUS"
  sleep 2
  check '[[ $(group_lag api-gateway) -ge 1 ]]' "  the L2 cleaner has not committed it (it waits for Redis)"
  docker start "$REDIS_CONTAINER" >/dev/null; REDIS_STOPPED=0
  wait_until 30 '[[ $(group_lag api-gateway) == 0 ]]'
  check '[[ $(group_lag api-gateway) == 0 ]]' "Redis started: the L2 cleaner caught up"
fi

echo "-- payment-service publishes through its outbox"
create_payment; FIRST=$PAY_ID
call POST "/v1/payments/$FIRST/cancel" "$KEY" "" "cancel-$RUN-1"
check '[[ $STATUS == 200 ]]' "create and cancel $FIRST"
wait_until 20 '[[ $(events paystream.payment.events.v1 3000 | grep -c "^$FIRST|") -ge 2 ]]'
check '[[ $(events paystream.payment.events.v1 | grep "^$FIRST|" | cut -d"|" -f2 | tr "\n" " ") == "payment.created payment.cancelled " ]]' \
  "payment topic: payment.created, then payment.cancelled"
check '[[ $(sql payment_db "SELECT COUNT(*) FROM outbox_events WHERE partition_key = '"'$FIRST'"' AND published_at IS NOT NULL") == 2 ]]' \
  "both outbox rows are marked published"
LEADER=$(curl -s "$PAYMENT_URL/actuator/prometheus" | grep '^paystream_outbox_relay_leader' | awk '{print $2}')
check '[[ $LEADER == 1.0 || $LEADER == 1 ]]' "this instance holds the relay lease (paystream_outbox_relay_leader 1)" "got $LEADER"

echo "-- exit criterion 1: killed right after commit, before publishing"
kill "$PAYMENT_PID"; wait "$PAYMENT_PID" 2>/dev/null; PAYMENT_PID=""
start_payment false; R=$?
check '[[ $R == 0 ]]' "payment-service restarted with its relay OFF"
create_payment; ORPHAN=$PAY_ID
check '[[ $STATUS == 201 ]]' "create $ORPHAN: 201 (committed)"
check '[[ $(sql payment_db "SELECT COUNT(*) FROM outbox_events WHERE partition_key = '"'$ORPHAN'"' AND published_at IS NULL") == 1 ]]' \
  "  its event is in the outbox, not yet published"
kill -9 "$PAYMENT_PID"; wait "$PAYMENT_PID" 2>/dev/null; PAYMENT_PID=""
check '[[ $(events paystream.payment.events.v1 3000 | grep -c "^$ORPHAN|") == 0 ]]' "kill -9: the event is not on Kafka"
START=$(date +%s)
start_payment true; R=$?
check '[[ $R == 0 ]]' "payment-service started again (relay on)"
wait_until 30 '[[ $(events paystream.payment.events.v1 3000 | grep -c "^$ORPHAN|") -ge 1 ]]'
check '[[ $(events paystream.payment.events.v1 | grep -c "^$ORPHAN|payment.created") -ge 1 ]]' \
  "after the restart payment.created for $ORPHAN is delivered ($(( $(date +%s) - START )) s incl. startup)"

if [[ ${SKIP_KAFKA_OUTAGE:-0} == 1 ]]; then
  echo "-- exit criterion 2: skipped (SKIP_KAFKA_OUTAGE=1)"
else
  echo "-- exit criterion 2: every Kafka broker down"
  STOPPED_BROKERS=$(docker ps --format '{{.Names}}' | grep '^paystream-kafka-[0-9]$' | sort | tr '\n' ' ')
  docker stop $STOPPED_BROKERS >/dev/null
  check '[[ $(docker ps --format "{{.Names}}" | grep -c "^paystream-kafka-[0-9]$") == 0 ]]' "stopped: $STOPPED_BROKERS"
  OK=0; OUTAGE_IDS=()
  for i in $(seq 1 10); do
    create_payment; [[ $STATUS == 201 ]] && OK=$((OK + 1)); OUTAGE_IDS+=("$PAY_ID")
  done
  for i in 0 2 4 6 8; do
    call POST "/v1/payments/${OUTAGE_IDS[$i]}/cancel" "$KEY" "" "cancel-$RUN-o$i"; [[ $STATUS == 200 ]] && OK=$((OK + 1))
  done
  check '[[ $OK == 15 ]]' "10 creates + 5 cancels while Kafka is down: all succeeded" "$OK of 15"
  sleep 3
  check '[[ $(pending) -ge 15 ]]' "  15 events wait in the outbox (pending: $(pending))"
  AGE=$(curl -s "$PAYMENT_URL/actuator/prometheus" | grep '^paystream_outbox_oldest_pending_age_seconds' | awk '{print $2}')
  echo "  (paystream_outbox_oldest_pending_age_seconds = $AGE)"
  docker start $STOPPED_BROKERS >/dev/null; STOPPED_BROKERS=""
  START=$(date +%s)
  wait_until 120 '[[ $(pending) == 0 ]]'
  check '[[ $(pending) == 0 ]]' "brokers started: the outbox drained ($(( $(date +%s) - START )) s after docker start)"
  ALL=$(events paystream.payment.events.v1 15000)
  ORDERED=0
  for i in "${!OUTAGE_IDS[@]}"; do
    SEQ=$(grep "^${OUTAGE_IDS[$i]}|" <<<"$ALL" | cut -d'|' -f2 | awk '!seen[$0]++' | tr '\n' ' ')
    if (( i % 2 == 0 )); then [[ $SEQ == "payment.created payment.cancelled " ]] && ORDERED=$((ORDERED + 1))
    else [[ $SEQ == "payment.created " ]] && ORDERED=$((ORDERED + 1)); fi
  done
  check '[[ $ORDERED == 10 ]]' "all 15 events delivered; each payment's events in order" "$ORDERED of 10 payments as expected"
fi

echo
if [[ $FAILED == 0 ]]; then echo "Phase 6 E2E: all checks passed"; else echo "Phase 6 E2E: FAILURES above"; fi
exit $FAILED
