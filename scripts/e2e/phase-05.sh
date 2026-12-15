#!/usr/bin/env bash
# Phase 5 end-to-end check: the topics the services provision, and a message round trip through
# the real Compose Kafka with Kafka's own command-line tools (no Paystream code on the read side).
#
# Prerequisites (see docs/phases/phase-05-kafka-contracts.md):
#   make up            # 3-broker Kafka (also works with `make up-lite`: expectations follow the broker count)
#   merchant-service and payment-service started once with profile "local" (they create their topics)
# Then:  bash scripts/e2e/phase-05.sh      (Linux/macOS, or Git Bash on Windows)
#
# With 3 brokers, the last part STOPS paystream-kafka-3 to show acks=all still succeeds with
# min.insync.replicas=2, and starts it again on exit, even if a check fails. Skip it with
# SKIP_BROKER_OUTAGE=1.
#
# Uses only bash, sed, grep, tr and docker.
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
SAMPLES="$ROOT/libs/paystream-event-contracts/src/main/resources/paystream-events/samples"
K1="${KAFKA_CONTAINER:-paystream-kafka-1}"
BOOT="localhost:19092"
STOPPED=""
cleanup() {
  if [[ -n $STOPPED ]]; then docker start "$STOPPED" >/dev/null && echo "  ($STOPPED started again)"; fi
}
trap cleanup EXIT
FAILED=0
RUN="e2e-$(date +%s)-$RANDOM"   # marks this run's messages (in correlation_id)

pass() { printf '  \033[32mPASS\033[0m %s\n' "$1"; }
fail() { printf '  \033[31mFAIL\033[0m %s\n' "$1"; FAILED=1; }
check() { if eval "$1"; then pass "$2"; else fail "$2${3:+ ($3)}"; fi; }
kt() { docker exec "$K1" "/opt/kafka/bin/$1" --bootstrap-server "$BOOT" "${@:2}" 2>/dev/null; }
# describe TOPIC -> PARTITIONS, RF, MIN_ISR, CLEANUP, RETENTION
describe() {
  local d; d=$(kt kafka-topics.sh --describe --topic "$1")
  PARTITIONS=$(grep -o 'PartitionCount: *[0-9]*' <<<"$d" | grep -o '[0-9]*$')
  RF=$(grep -o 'ReplicationFactor: *[0-9]*' <<<"$d" | head -1 | grep -o '[0-9]*$')
  local c; c=$(kt kafka-configs.sh --describe --all --entity-type topics --entity-name "$1")
  MIN_ISR=$(grep -o 'min.insync.replicas=[0-9]*' <<<"$c" | head -1 | cut -d= -f2)
  CLEANUP=$(grep -o 'cleanup.policy=[a-z,]*' <<<"$c" | head -1 | cut -d= -f2)
  RETENTION=$(grep -oE '(^|[[:space:]])retention.ms=[0-9]+' <<<"$c" | head -1 | cut -d= -f2)
}
# one_line SAMPLE_FILE -> the sample as one line, with this run's marker as correlation_id
one_line() { tr -d '\n' <"$1" | sed 's/  */ /g; s/"correlation_id": *[^,]*,/"correlation_id": "'"$RUN"'",/'; }
# produce TOPIC KEY VALUE [acks]
produce() {
  printf '%s|%s\n' "$2" "$3" | docker exec -i "$K1" /opt/kafka/bin/kafka-console-producer.sh \
    --bootstrap-server "$BOOT" --topic "$1" --property parse.key=true --property 'key.separator=|' \
    --producer-property "acks=${4:-all}" --producer-property enable.idempotence=true \
    --producer-property delivery.timeout.ms=20000 --producer-property request.timeout.ms=10000 >/dev/null 2>&1
}
# consumed TOPIC -> this run's records as "partition|key|value" lines
consumed() {
  kt kafka-console-consumer.sh --topic "$1" --from-beginning --timeout-ms 15000 \
    --property print.key=true --property print.partition=true --property 'key.separator=|' \
    | grep -F "$RUN" | sed 's/^Partition:\([0-9]*\)|/\1|/'
}

echo "Phase 5 E2E against $K1"
if ! docker exec "$K1" true 2>/dev/null; then fail "$K1 is not running (make up)"; exit 1; fi
BROKERS=$(docker ps --format '{{.Names}}' | grep -c '^paystream-kafka-[0-9]$')
if [[ $BROKERS -ge 3 ]]; then EXP_RF=3; EXP_ISR=2; else EXP_RF=1; EXP_ISR=1; fi
echo "  ($BROKERS broker(s) running: expecting replication factor $EXP_RF, min.insync.replicas $EXP_ISR)"

echo "-- topics provisioned by the services"
for spec in "paystream.payment.events.v1 12 payment-service" "paystream.merchant.events.v1 3 merchant-service"; do
  read -r TOPIC EXP_P OWNER <<<"$spec"
  describe "$TOPIC"
  check '[[ -n $PARTITIONS ]]' "$TOPIC exists" "start $OWNER once with profile local"
  check '[[ $PARTITIONS == "$EXP_P" && $RF == "$EXP_RF" ]]' "  $EXP_P partitions, replication factor $EXP_RF" "got $PARTITIONS / $RF"
  check '[[ $MIN_ISR == "$EXP_ISR" ]]' "  min.insync.replicas=$EXP_ISR" "got $MIN_ISR"
  check '[[ $CLEANUP == delete && $RETENTION == 604800000 ]]' "  cleanup.policy=delete (not compacted), retention 7 days" "got $CLEANUP / $RETENTION"
done

echo "-- round trip through the broker (Kafka's console tools, no Paystream code)"
CANCELLED=$(one_line "$SAMPLES/payment.cancelled/v1/r1/requested-by-customer.json")
CREATED=$(one_line "$SAMPLES/payment.created/v1/r1/automatic-capture-inr.json")
PAY=$(grep -o '"aggregate_id": "[^"]*"' <<<"$CANCELLED" | cut -d'"' -f4)
produce paystream.payment.events.v1 "$PAY" "$CREATED"
produce paystream.payment.events.v1 "$PAY" "$CANCELLED"
OUT=$(consumed paystream.payment.events.v1)
check '[[ $(grep -c . <<<"$OUT") == 2 ]]' "both events read back" "got $(grep -c . <<<"$OUT")"
check '[[ $(cut -d"|" -f3- <<<"$OUT" | sed -n 2p) == "$CANCELLED" ]]' "  value is byte-identical to what was sent"
check '[[ $(cut -d"|" -f2 <<<"$OUT" | sort -u) == "$PAY" ]]' "  key is the payment id ($PAY)"
check '[[ $(cut -d"|" -f1 <<<"$OUT" | sort -u | grep -c .) == 1 ]]' "  same key, same partition ($(cut -d'|' -f1 <<<"$OUT" | head -1))"
check '[[ $(cut -d"|" -f3- <<<"$OUT" | grep -o "\"event_type\": \"[a-z._]*\"" | tr "\n" " ") == "\"event_type\": \"payment.created\" \"event_type\": \"payment.cancelled\" " ]]' "  read in the order sent: created, then cancelled"

REVOKED=$(one_line "$SAMPLES/api_key.revoked/v1/r1/live-key-revoked.json")
MER=$(grep -o '"merchant_id": "[^"]*"' <<<"$REVOKED" | head -1 | cut -d'"' -f4)
produce paystream.merchant.events.v1 "$MER" "$REVOKED"
OUT=$(consumed paystream.merchant.events.v1)
check '[[ $(cut -d"|" -f2- <<<"$OUT") == "$MER|$REVOKED" ]]' "api_key.revoked keyed by merchant ($MER), byte-identical"

if [[ $BROKERS -ge 3 && ${SKIP_BROKER_OUTAGE:-0} != 1 ]]; then
  echo "-- one broker down: acks=all still works (RF 3, min.insync.replicas 2)"
  if docker stop paystream-kafka-3 >/dev/null; then
    STOPPED=paystream-kafka-3
    sleep 5
    OUTAGE=$(sed 's/"occurred_at"/"x_outage": true, "occurred_at"/' <<<"$CANCELLED")
    produce paystream.payment.events.v1 "$PAY" "$OUTAGE" all; RC=$?
    check '[[ $RC == 0 ]]' "produce with acks=all succeeds with 2 of 3 brokers"
    OUT=$(consumed paystream.payment.events.v1)
    check '[[ $(grep -c x_outage <<<"$OUT") == 1 ]]' "  and the event can be read back"
    ISR=$(kt kafka-topics.sh --describe --topic paystream.payment.events.v1 --under-replicated-partitions | grep -c Isr)
    check '[[ $ISR -ge 1 ]]' "  partitions report under-replicated while the broker is down ($ISR)"
    docker start paystream-kafka-3 >/dev/null && STOPPED=""
    for _ in $(seq 1 60); do
      [[ "$(docker inspect -f '{{.State.Health.Status}}' paystream-kafka-3 2>/dev/null)" == healthy ]] && break
      sleep 2
    done
    for _ in $(seq 1 30); do
      [[ $(kt kafka-topics.sh --describe --under-replicated-partitions | grep -c Isr) == 0 ]] && break
      sleep 2
    done
    check '[[ $(kt kafka-topics.sh --describe --under-replicated-partitions | grep -c Isr) == 0 ]]' "broker back: no under-replicated partitions"
  else
    fail "could not stop paystream-kafka-3 (or set SKIP_BROKER_OUTAGE=1)"
  fi
fi

exit $FAILED
