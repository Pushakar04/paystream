#!/usr/bin/env bash
# Phase 4 end-to-end check: idempotency through the real gateway, with and without Redis.
#
# Prerequisites (see docs/phases/phase-04-idempotency.md):
#   make up                                          # Docker Compose infrastructure
#   merchant-service, payment-service, api-gateway running with profile "local"
# Then:  bash scripts/e2e/phase-04.sh      (Linux/macOS, or Git Bash on Windows)
#
# The last part STOPS the Redis container (paystream-redis) to prove MySQL alone keeps payments
# exactly-once, and starts it again on exit, even if a check fails. Skip it with SKIP_REDIS_OUTAGE=1.
#
# Uses only bash, curl, sed, grep and docker.
set -uo pipefail

GW="${GATEWAY_URL:-http://localhost:8080}"
REDIS_CONTAINER="${REDIS_CONTAINER:-paystream-redis}"
PASSWORD="correct horse battery staple"
DIR="$(mktemp -d)"; REDIS_STOPPED=0
cleanup() {
  if [[ $REDIS_STOPPED == 1 ]]; then docker start "$REDIS_CONTAINER" >/dev/null && echo "  (Redis started again)"; fi
  rm -rf "$DIR"
}
trap cleanup EXIT
FAILED=0
RUN="$(date +%s)-$RANDOM"   # makes every Idempotency-Key in this run new

pass() { printf '  \033[32mPASS\033[0m %s\n' "$1"; }
fail() { printf '  \033[31mFAIL\033[0m %s\n' "$1"; FAILED=1; }
json() { grep -o "\"$1\":\"[^\"]*\"" <<<"$2" | head -1 | sed "s/^\"$1\":\"//; s/\"$//"; }
check() { if eval "$1"; then pass "$2"; else fail "$2 (status $STATUS: $BODY)"; fi; }
# call METHOD PATH TOKEN [JSON] [IDEMPOTENCY_KEY] [OUT]  -> STATUS, BODY, REPLAYED, RETRY_AFTER
call() {
  local out="${6:-$DIR/last}"
  local args=(-s -o "$out.body" -D "$out.head" -w '%{http_code}' -X "$1" "$GW$2")
  [[ -n "${3:-}" ]] && args+=(-H "Authorization: Bearer $3")
  [[ -n "${4:-}" ]] && args+=(-H 'Content-Type: application/json' -d "$4")
  [[ -n "${5:-}" ]] && args+=(-H "Idempotency-Key: $5")
  STATUS=$(curl "${args[@]}"); BODY=$(cat "$out.body")
  REPLAYED=$(grep -i '^idempotency-replayed:' "$out.head" | tr -d '\r' | awk '{print $2}')
  RETRY_AFTER=$(grep -i '^retry-after:' "$out.head" | tr -d '\r' | awk '{print $2}')
}
# burst N KEY JSON -> fires N identical creates at once; sets STATUSES (sorted counts) and IDS
burst() {
  for i in $(seq 1 "$1"); do
    ( call POST /v1/payments "$KEY" "$3" "$2" "$DIR/b$i"; echo "$STATUS" > "$DIR/b$i.status" ) &
  done
  wait
  STATUSES=$(cat "$DIR"/b*.status | sort | uniq -c | tr -s ' ' | tr '\n' ',' | sed 's/,$//')
  IDS=$(for f in "$DIR"/b*.body; do json id "$(cat "$f")"; done | sort -u | grep -c .)
  BAD=$(cat "$DIR"/b*.status | grep -cvE '^(201|409)$')
  rm -f "$DIR"/b*
}

echo "Phase 4 E2E against $GW"

EMAIL="e2e-$RUN@example.com"
call POST /v1/merchants "" "{\"display_name\":\"E2E Idempotency\",\"country\":\"IN\",\"default_currency\":\"INR\",\"owner\":{\"email\":\"$EMAIL\",\"password\":\"$PASSWORD\"}}"
check '[[ $STATUS == 201 ]]' "register merchant"
call POST /v1/auth/login "" "{\"email\":\"$EMAIL\",\"password\":\"$PASSWORD\"}"
ACCESS=$(json access_token "$BODY")
call POST /v1/api-keys "$ACCESS" '{"name":"e2e","mode":"test"}'
check '[[ $STATUS == 201 ]]' "create a test API key"
KEY=$(json secret "$BODY")

PAYMENT='{"amount":125000,"currency":"INR","payment_method":{"type":"card","token":"tok_visa"},"merchant_reference":"order-1001"}'

echo "-- retries"
call POST /v1/payments "$KEY" "$PAYMENT" "order-1001-$RUN" "$DIR/first"
check '[[ $STATUS == 201 && $REPLAYED == false ]]' "first create: 201, Idempotency-Replayed: false"
PAY_ID=$(json id "$BODY")
call POST /v1/payments "$KEY" "$PAYMENT" "order-1001-$RUN" "$DIR/retry"
check '[[ $STATUS == 201 && $REPLAYED == true ]]' "retry: 201, Idempotency-Replayed: true"
check 'cmp -s "$DIR/first.body" "$DIR/retry.body"' "  replayed body is byte-identical ($PAY_ID)"
call POST /v1/payments "$KEY" "${PAYMENT/125000/999}" "order-1001-$RUN"
check '[[ $STATUS == 422 && $(json code "$BODY") == IDEMPOTENCY_KEY_REUSED ]]' "same key, different amount: 422 IDEMPOTENCY_KEY_REUSED"

call POST "/v1/payments/$PAY_ID/cancel" "$KEY" "" "cancel-$RUN"
check '[[ $STATUS == 200 ]]' "cancel"
call POST "/v1/payments/$PAY_ID/cancel" "$KEY" "" "cancel-$RUN"
check '[[ $STATUS == 200 && $REPLAYED == true ]]' "retried cancel: the original 200 is replayed (not 409)"

echo "-- 20 identical creates at the same instant (Redis up)"
burst 20 "burst-$RUN" "$PAYMENT"
check '[[ $BAD == 0 && $IDS == 1 ]]' "only 201/409, one payment id among the 201s [$STATUSES]"
call POST /v1/payments "$KEY" "$PAYMENT" "burst-$RUN"
check '[[ $STATUS == 201 && $REPLAYED == true ]]' "  a retry (as after a 409) gets that payment"

# Whether a burst produces any 409 depends on timing (the first request often finishes before the
# others arrive). Make "in progress" deterministic: plant a lease for a new key, using the real
# Redis key layout and the fingerprint Redis recorded for the same body under another key.
echo "-- a request in progress (lease planted in Redis)"
REDIS_CLI=(docker exec "$REDIS_CONTAINER" sh -c 'redis-cli -a "$REDIS_PASSWORD" --no-auth-warning "$@"' redis-cli)
DONE_KEY=$("${REDIS_CLI[@]}" --scan --pattern "idem:*:test:burst-$RUN" | head -1)
FINGERPRINT=$("${REDIS_CLI[@]}" GET "$DONE_KEY" | sed 's/^COMPLETED|//')
if [[ -n "$DONE_KEY" && ${#FINGERPRINT} == 64 ]]; then
  PLANTED="${DONE_KEY%:burst-$RUN}:planted-$RUN"
  "${REDIS_CLI[@]}" SET "$PLANTED" "IN_PROGRESS|$FINGERPRINT|e2e" PX 60000 >/dev/null
  call POST /v1/payments "$KEY" "$PAYMENT" "planted-$RUN"
  check '[[ $STATUS == 409 && $(json code "$BODY") == REQUEST_IN_PROGRESS && $RETRY_AFTER == 1 ]]' \
    "409 REQUEST_IN_PROGRESS with Retry-After: 1 through the gateway"
  call POST /v1/payments "$KEY" "${PAYMENT/125000/999}" "planted-$RUN"
  check '[[ $STATUS == 422 ]]' "  a different body under the same in-progress key: 422"
  "${REDIS_CLI[@]}" DEL "$PLANTED" >/dev/null   # the holder "finished without committing"
  call POST /v1/payments "$KEY" "$PAYMENT" "planted-$RUN"
  check '[[ $STATUS == 201 && $REPLAYED == false ]]' "  lease gone: the retry runs once"
else
  fail "could not read the completed key from Redis (container $REDIS_CONTAINER)"
fi

if [[ "${SKIP_REDIS_OUTAGE:-0}" == 1 ]]; then
  echo "-- Redis outage: skipped (SKIP_REDIS_OUTAGE=1)"
else
  echo "-- Redis outage: docker stop $REDIS_CONTAINER"
  if docker stop "$REDIS_CONTAINER" >/dev/null; then
    REDIS_STOPPED=1
    call POST /v1/payments "$KEY" "$PAYMENT" "order-1001-$RUN"
    check '[[ $STATUS == 201 && $REPLAYED == true ]]' "retry from before the outage still replays (from MySQL)"
    call POST /v1/payments "$KEY" "$PAYMENT" "outage-$RUN"
    check '[[ $STATUS == 201 && $REPLAYED == false ]]' "a new payment can still be created"
    call POST /v1/payments "$KEY" "$PAYMENT" "outage-$RUN"
    check '[[ $STATUS == 201 && $REPLAYED == true ]]' "  and its retry replays"
    burst 20 "outage-burst-$RUN" "$PAYMENT"
    check '[[ $BAD == 0 && $IDS == 1 ]]' "20 identical creates without Redis: one payment id [$STATUSES]"
    docker start "$REDIS_CONTAINER" >/dev/null && REDIS_STOPPED=0
    for _ in $(seq 1 30); do
      [[ "$(docker inspect -f '{{.State.Health.Status}}' "$REDIS_CONTAINER" 2>/dev/null)" == healthy ]] && break
      sleep 1
    done
    call POST /v1/payments "$KEY" "$PAYMENT" "after-$RUN"
    check '[[ $STATUS == 201 ]]' "Redis back: creates work as before"
  else
    fail "could not stop $REDIS_CONTAINER (set REDIS_CONTAINER or SKIP_REDIS_OUTAGE=1)"
  fi
fi

exit $FAILED
