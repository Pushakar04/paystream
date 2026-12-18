#!/usr/bin/env bash
# Phase 11 end-to-end check: reliability on the real stack (docs/phases/phase-11-reliability.md §8).
#   1. THE BANK IS DOWN FOR 40 s: captures asked for during the outage are retried, not cancelled
#      (P11-4); the acquirer-operations breaker opens and closes again (P11-3);
#   2. KAFKA IS DOWN past the shedding threshold (10 s here, 5 min by default): creates still
#      work, confirms are refused 503 with Retry-After: 30; after Kafka is back the outbox drains
#      and the same confirm is accepted (P11-8, F11-g);
#   3. A DEPLOY: SIGTERM to payment-service A while B runs and requests flow. A's readiness goes
#      DOWN at once, every request during the drain is served, B takes the outbox lease within
#      2 s (not the 10 s TTL), and the events of payments made during the drain are published
#      (P11-11, F11-l, F11-m).
#
# Prerequisites:
#   make up-lite                              # or make up
#   merchant-service and api-gateway running with profile "local", built from this branch
#   BUILT but NOT running (this script starts them):
#     acquirer-simulator, authorization-service, payment-service (twice: A on 8082, B on 8092)
#     ./mvnw -B -DskipTests install
# Then:  bash scripts/e2e/phase-11.sh      (Linux/macOS, or Git Bash on Windows)
#
# On Windows (Git Bash) `kill -TERM` cannot signal a native java.exe: MSYS terminates it outright,
# like kill -9, and no shutdown hook runs. There the script asks for the same graceful close through
# the actuator's shutdown endpoint, opened only on the instances this script starts. Linux and macOS
# get a real SIGTERM, as ECS sends.
#
# Locally the gateway has ONE payment-service URL (A), so part 3 checks the window a load balancer
# needs (requests during the drain are served) rather than a full switch-over to B; in AWS the
# load balancer moves traffic to B during that window (Phase 13).
#
# Part 2 STOPS every paystream-kafka-N container and starts them again on exit, even if a check
# fails. Skip it with SKIP_KAFKA_OUTAGE=1. The run takes about 3-4 minutes.
#
# Uses bash, curl, sed, grep, awk, java and docker.
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
GW="${GATEWAY_URL:-http://localhost:8080}"
A_URL="${PAYMENT_URL:-http://localhost:8082}"
B_PORT="${PAYMENT_B_PORT:-8092}"
B_URL="http://localhost:$B_PORT"
AUTH_MGMT="${AUTHORIZATION_MANAGEMENT_URL:-http://localhost:8183}"
SIM="${ACQUIRER_URL:-http://localhost:8090}"
FILES="${ACQUIRER_FILES_DIR:-$ROOT/var/acquirer-files}"
JAR_VERSION="0.1.0-SNAPSHOT"
SIM_JAR="$ROOT/simulators/acquirer-simulator/target/acquirer-simulator-$JAR_VERSION.jar"
AUTH_JAR="$ROOT/services/authorization-service/target/authorization-service-$JAR_VERSION.jar"
PAYMENT_JAR="$ROOT/services/payment-service/target/payment-service-$JAR_VERSION.jar"
MYSQL="${MYSQL_CONTAINER:-paystream-mysql}"
PASSWORD="correct horse battery staple"
DRAIN_S=5            # paystream.shutdown.drain-delay (the local default)
DIR="$(mktemp -d)"
PIDS=()
SIM_PID=""
A_PID=""
STOPPED_BROKERS=""
cleanup() {
  if [[ -n $STOPPED_BROKERS ]]; then docker start $STOPPED_BROKERS >/dev/null && echo "  (Kafka brokers started again)"; fi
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
now_ms() { date +%s%3N; }
# call METHOD PATH TOKEN [JSON] [IDEMPOTENCY_KEY] -> STATUS, BODY, HEADERS
call() {
  local args=(-s -D "$DIR/headers" -o "$DIR/body" -w '%{http_code}' -X "$1" "$GW$2")
  [[ -n "${3:-}" ]] && args+=(-H "Authorization: Bearer $3")
  [[ -n "${4:-}" ]] && args+=(-H 'Content-Type: application/json' -d "$4")
  [[ -n "${5:-}" ]] && args+=(-H "Idempotency-Key: $5")
  STATUS=$(curl "${args[@]}"); BODY=$(cat "$DIR/body"); HEADERS=$(cat "$DIR/headers")
}
sql() { docker exec "$MYSQL" sh -c "mysql -uroot -p\"\$MYSQL_ROOT_PASSWORD\" -N -B -e \"$1\"" 2>/dev/null; }
wait_until() { for _ in $(seq 1 "$1"); do eval "$2" && return 0; sleep 1; done; return 1; }
# launch NAME HEALTH_URL JAR ARGS... -> runs the jar in the background (LAST_PID), waits until UP
launch() {
  local name=$1 health=$2 jar=$3; shift 3
  java -jar "$jar" --spring.profiles.active=local "$@" >>"$DIR/$name.log" 2>&1 &
  LAST_PID=$!; PIDS+=($LAST_PID)
  wait_until 90 "curl -sf '$health' 2>/dev/null | grep -q '\"UP\"'"
}
# the same settings on both payment-service instances: shedding after 10 s, checked every second
PAYMENT_ARGS=(--paystream.shedding.outbox-age=10s --paystream.shedding.check-interval=1s)
case "$(uname -s)" in MINGW*|MSYS*|CYGWIN*) WINDOWS=1 ;; *) WINDOWS=0 ;; esac
if [[ $WINDOWS == 1 ]]; then
  PAYMENT_ARGS+=(--management.endpoints.web.exposure.include=health,info,prometheus,shutdown
                 --management.endpoint.shutdown.access=unrestricted)
fi
# graceful_stop PID URL -> what a deploy does: SIGTERM, or on Windows the same close via actuator
graceful_stop() {
  if [[ $WINDOWS == 1 ]]; then curl -s -m 5 -o /dev/null -X POST "$2/actuator/shutdown"; else kill -TERM "$1"; fi
}
shedding_active() { curl -s -m 2 "$1/actuator/prometheus" | grep '^paystream_shedding_active' | awk '{print $2}' | grep -qE '^1(\.0)?$'; }
start_simulator() {
  ACQUIRER_FILES_DIR="$FILES" ACQUIRER_LATENCY_MIN=10ms ACQUIRER_LATENCY_MAX=50ms \
    launch simulator "$SIM/actuator/health" "$SIM_JAR"; local r=$?; SIM_PID=$LAST_PID; return $r
}
state() { call GET "/v1/payments/$1" "$KEY"; json status "$BODY"; }
# count_in STATUS IDS... -> how many of the payments are in STATUS
count_in() { local want=$1 n=0; shift; for p in "$@"; do [[ $(state "$p") == "$want" ]] && n=$((n + 1)); done; echo $n; }
# pay CAPTURE_METHOD [CONFIRM] -> PAY_ID, STATUS
pay() {
  call POST /v1/payments "$KEY" \
    "{\"amount\":125000,\"currency\":\"INR\",\"capture_method\":\"$1\",\"confirm\":${2:-true},\"payment_method\":{\"type\":\"card\",\"token\":\"tok_visa\"}}" \
    "pay-$RUN-$RANDOM"
  PAY_ID=$(json id "$BODY")
}
breaker() { # NAME -> the breaker's state as authorization-service reports it
  curl -s "$AUTH_MGMT/actuator/prometheus" | grep "^resilience4j_circuitbreaker_state{" | grep "name=\"$1\"" \
    | awk '$2 == 1 || $2 == 1.0 { if (match($0, /state="[a-z_]*"/)) print substr($0, RSTART + 7, RLENGTH - 8) }'
}
pending() { sql "SELECT COUNT(*) FROM payment_db.outbox_events WHERE published_at IS NULL"; }
lease_owner() { sql "SELECT IFNULL(owner, '-') FROM payment_db.outbox_relay_lease WHERE expires_at > NOW(6)"; }

echo "Phase 11 E2E against $GW"
for jar in "$SIM_JAR" "$AUTH_JAR" "$PAYMENT_JAR"; do
  [[ -f $jar ]] || { fail "not built: $jar (./mvnw -B -DskipTests install)"; exit 1; }
done
for url in "$SIM/actuator/health" "$AUTH_MGMT/actuator/health" "$A_URL/actuator/health" "$B_URL/actuator/health"; do
  if curl -sf "$url" >/dev/null 2>&1; then fail "already running: $url (stop it, this script runs its own)"; exit 1; fi
done
mkdir -p "$FILES"

start_simulator
check '[[ $? == 0 ]]' "acquirer-simulator started"
launch authorization "$AUTH_MGMT/actuator/health" "$AUTH_JAR"
check '[[ $? == 0 ]]' "authorization-service started"
launch payment-a "$A_URL/actuator/health" "$PAYMENT_JAR" "${PAYMENT_ARGS[@]}" --paystream.outbox.instance-id="e2e-a-$RUN"
check '[[ $? == 0 ]]' "payment-service A started on $A_URL (shedding threshold 10 s for this run)"
A_PID=$LAST_PID

echo "-- setup"
EMAIL="e2e-reliability-$RUN@example.com"
call POST /v1/merchants "" "{\"display_name\":\"E2E Reliability\",\"country\":\"IN\",\"default_currency\":\"INR\",\"owner\":{\"email\":\"$EMAIL\",\"password\":\"$PASSWORD\"}}"
check '[[ $STATUS == 201 ]]' "register merchant" "status $STATUS"
call POST /v1/auth/login "" "{\"email\":\"$EMAIL\",\"password\":\"$PASSWORD\"}"
ACCESS=$(json access_token "$BODY")
call POST /v1/api-keys "$ACCESS" '{"name":"e2e","mode":"test"}'
check '[[ $STATUS == 201 ]]' "create a test API key"
KEY=$(json secret "$BODY")

echo "-- 1. the bank is down for 40 s: captures wait, nothing is cancelled (P11-3, P11-4)"
MANUAL=()
for i in 1 2 3 4 5; do pay MANUAL; MANUAL+=("$PAY_ID"); done
wait_until 30 '[[ $(count_in AUTHORIZED "${MANUAL[@]}") == 5 ]]'
AUTHORIZED=$(count_in AUTHORIZED "${MANUAL[@]}")
check '[[ $AUTHORIZED == 5 ]]' "5 MANUAL payments AUTHORIZED" "$AUTHORIZED of 5"
check '[[ $(breaker acquirer-operations) == closed ]]' "breaker acquirer-operations: closed"
kill "$SIM_PID" 2>/dev/null; wait "$SIM_PID" 2>/dev/null
OUTAGE_START=$(date +%s)
echo "  (simulator stopped at $(date +%T))"
ACCEPTED=0
for i in "${!MANUAL[@]}"; do
  call POST "/v1/payments/${MANUAL[$i]}/capture" "$KEY" "" "capture-$RUN-$i"; [[ $STATUS == 202 ]] && ACCEPTED=$((ACCEPTED + 1))
done
check '[[ $ACCEPTED == 5 ]]' "5 captures asked for during the outage: 202" "$ACCEPTED of 5"
# more calls toward the bank, so the breaker sees its minimum of 10 in the window
for i in $(seq 1 8); do pay AUTOMATIC; done
wait_until 20 '[[ $(breaker acquirer-operations) == open ]]'
check '[[ $(breaker acquirer-operations) == open ]]' "breaker acquirer-operations: open (failing fast)" "state $(breaker acquirer-operations)"
CANCELLED=0; for p in "${MANUAL[@]}"; do [[ $(state "$p") =~ CANCELLED|FAILED ]] && CANCELLED=$((CANCELLED + 1)); done
check '[[ $CANCELLED == 0 ]]' "  none of the 5 authorized payments was cancelled or failed" "$CANCELLED"
sleep $(( 40 - ($(date +%s) - OUTAGE_START) > 0 ? 40 - ($(date +%s) - OUTAGE_START) : 0 ))
start_simulator
check '[[ $? == 0 ]]' "simulator started again after $(( $(date +%s) - OUTAGE_START )) s"
START=$(date +%s)
wait_until 150 '[[ $(count_in CAPTURED "${MANUAL[@]}") == 5 ]]'
CAPTURED=$(count_in CAPTURED "${MANUAL[@]}")
check '[[ $CAPTURED == 5 ]]' "all 5 captures went through after the outage ($(( $(date +%s) - START )) s, retry schedule up to 60 s)" "$CAPTURED of 5"
wait_until 60 '[[ $(breaker acquirer-operations) == closed ]]'
check '[[ $(breaker acquirer-operations) == closed ]]' "breaker acquirer-operations: closed again (half-open probes passed)"

if [[ ${SKIP_KAFKA_OUTAGE:-0} == 1 ]]; then
  echo "-- 2. Kafka down: skipped (SKIP_KAFKA_OUTAGE=1)"
else
  echo "-- 2. Kafka down past the threshold: confirms shed, then accepted again (P11-8)"
  STOPPED_BROKERS=$(docker ps --format '{{.Names}}' | grep '^paystream-kafka-[0-9]$' | sort | tr '\n' ' ')
  docker stop $STOPPED_BROKERS >/dev/null
  echo "  (stopped: $STOPPED_BROKERS)"
  pay AUTOMATIC false; SHED_ID=$PAY_ID
  check '[[ $STATUS == 201 ]]' "create without confirm while Kafka is down: 201" "status $STATUS"
  # Wait for the shedder itself, then confirm once: an early confirm (outbox still young) would be
  # accepted, as it should be, and the payment would then be confirmed already.
  wait_until 30 'shedding_active "$A_URL"'
  check 'shedding_active "$A_URL"' "past 10 s payment-service is shedding (paystream_shedding_active 1)"
  call POST "/v1/payments/$SHED_ID/confirm" "$KEY" "" "confirm-$RUN-shed"
  check '[[ $STATUS == 503 ]]' "the confirm is refused: 503" "status $STATUS"
  check 'grep -qi "^retry-after: 30" <<<"$HEADERS"' "  with Retry-After: 30"
  call GET "/v1/payments/$SHED_ID" "$KEY"
  check '[[ $STATUS == 200 ]]' "  reads still work"
  docker start $STOPPED_BROKERS >/dev/null; STOPPED_BROKERS=""
  START=$(date +%s)
  wait_until 120 '[[ $(pending) == 0 ]]'
  check '[[ $(pending) == 0 ]]' "Kafka started: the outbox drained ($(( $(date +%s) - START )) s)"
  wait_until 15 '! shedding_active "$A_URL"'
  # the same key: the refusal left no idempotency record (P11-8), so this is a new attempt
  call POST "/v1/payments/$SHED_ID/confirm" "$KEY" "" "confirm-$RUN-shed"
  check '[[ $STATUS == 202 ]]' "the same confirm (same key) is accepted again: 202" "status $STATUS"
  wait_until 30 '[[ $(state "$SHED_ID") == CAPTURED ]]'
  check '[[ $(state "$SHED_ID") == CAPTURED ]]' "  and the payment is CAPTURED"
fi

echo "-- 3. a deploy: SIGTERM to A while B runs (P11-11, F11-l, F11-m)"
SERVER_PORT=$B_PORT launch payment-b "$B_URL/actuator/health" "$PAYMENT_JAR" "${PAYMENT_ARGS[@]}" --paystream.outbox.instance-id="e2e-b-$RUN"
check '[[ $? == 0 ]]' "payment-service B started on $B_URL"
wait_until 15 '[[ $(lease_owner) == e2e-a-$RUN ]]'
check '[[ $(lease_owner) == "e2e-a-$RUN" ]]' "A holds the outbox lease" "owner $(lease_owner)"
# requests through the gateway (to A) every 200 ms, for a bit less than the drain
(
  end=$(( $(now_ms) + 1000 + (DRAIN_S - 1) * 1000 ))
  i=0
  while (( $(now_ms) < end )); do
    curl -s -o /dev/null -w '%{http_code}\n' -X POST "$GW/v1/payments" -H "Authorization: Bearer $KEY" \
      -H 'Content-Type: application/json' -H "Idempotency-Key: drain-$RUN-$i" \
      -d '{"amount":5000,"currency":"INR","payment_method":{"type":"card","token":"tok_visa"}}' >>"$DIR/drain"
    i=$((i + 1)); sleep 0.2
  done
) &
LOAD=$!
sleep 1
T0=$(now_ms)
graceful_stop "$A_PID" "$A_URL"
if [[ $WINDOWS == 1 ]]; then echo "  (graceful stop of A via /actuator/shutdown at $(date +%T.%3N))"; else echo "  (SIGTERM to A at $(date +%T.%3N))"; fi
# -m 1: on Windows a refused connection to localhost takes ~2 s, which would hide the timing
for _ in $(seq 1 20); do
  R=$(curl -s -m 1 -o /dev/null -w '%{http_code}' "$A_URL/actuator/health/readiness"); [[ $R == 503 ]] && break; sleep 0.05
done
check '[[ $R == 503 ]]' "A's readiness is DOWN (still answering) after $(( $(now_ms) - T0 )) ms (503 on /actuator/health/readiness)" "got $R"
HANDOVER=""
for _ in $(seq 1 60); do
  [[ $(lease_owner) == "e2e-b-$RUN" ]] && { HANDOVER=$(( $(now_ms) - T0 )); break; }; sleep 0.1
done
check '[[ -n $HANDOVER && $HANDOVER -le 2000 ]]' "B holds the outbox lease ${HANDOVER:-?} ms after SIGTERM (≤ 2 s, not the 10 s TTL)" "owner $(lease_owner)"
wait "$LOAD"
TOTAL=$(wc -l <"$DIR/drain"); OK=$(grep -c '^201$' "$DIR/drain")
check '[[ $TOTAL -ge 10 && $OK == "$TOTAL" ]]' "$TOTAL requests through the gateway during the drain: all 201" "$(sort "$DIR/drain" | uniq -c | tr '\n' ' ')"
wait_until 30 '! kill -0 "$A_PID" 2>/dev/null'
check '! kill -0 "$A_PID" 2>/dev/null' "A exited $(( ($(now_ms) - T0) / 1000 )) s after SIGTERM (drain $DRAIN_S s + graceful stop)"
check 'grep -q "Readiness is DOWN; still serving for PT${DRAIN_S}S" "$DIR/payment-a.log"' "  A's log: the drain step ran"
check 'grep -q "Outbox relay stopped" "$DIR/payment-a.log"' "  A's log: the relay stopped (lease released)"
wait_until 20 '[[ $(pending) == 0 ]]'
check '[[ $(pending) == 0 ]]' "every event of the payments made during the drain is published (by B)"

echo
if [[ $FAILED == 0 ]]; then echo "Phase 11 E2E: all checks passed"; else echo "Phase 11 E2E: FAILURES above"; fi
exit $FAILED
