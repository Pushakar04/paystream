#!/usr/bin/env bash
# F4 (blueprint §2.4): Kafka is down for minutes. Every broker is stopped for 60 s. Expected:
# creates keep answering 201 (they never shed); confirms are accepted (202) until the oldest
# unpublished outbox event is older than the shedding threshold (20 s in this suite, 5 min by
# default), then refused 503 + Retry-After; reads keep working. When Kafka returns: the outboxes
# drain, every consumer catches up, every accepted payment is captured, booked, reported and
# notified (the invariants check), and the refused confirm succeeds on retry with its key.
TITLE="Kafka down for 60 s"

shedding() { [[ $(curl -s -m 3 "$PAYMENT_URL/actuator/prometheus" | awk '/^paystream_shedding_active/ {v = $2} END {print v}') =~ ^1(\.0)?$ ]]; }

scenario_f4() {
  new_merchant f4 || return; webhook_endpoint || return
  pay; local before=$PAY_ID
  wait_until 30 '[[ $(db_status "$before") == CAPTURED ]]'
  check '[[ $(db_status "$before") == CAPTURED ]]' "a payment before the outage: CAPTURED"

  local brokers t0 b
  brokers=$(docker ps --format '{{.Names}}' | grep '^paystream-kafka-[0-9]$' | sort)
  t0=$(date +%s)
  for b in $brokers; do docker_stop "$b"; done
  check '[[ $(docker ps --format "{{.Names}}" | grep -c "^paystream-kafka-[0-9]$") == 0 ]]' "every broker stopped: $(echo $brokers)"

  echo "-- during the outage"
  local created=() i ok=0
  for i in 1 2 3 4 5; do
    call POST /v1/payments "$KEY" "$(PAYMENT_BODY 125000 AUTOMATIC false tok_visa)" "f4-create-$RUN-$i"
    [[ $STATUS == 201 ]] && { ok=$((ok + 1)); created+=("$(json id "$BODY")"); }
  done
  check '[[ $ok == 5 ]]' "5 creates (no confirm): 201" "$ok of 5"
  ok=0
  for i in 0 1 2; do
    call POST "/v1/payments/${created[$i]}/confirm" "$KEY" "" "f4-confirm-$RUN-$i"
    [[ $STATUS == 202 ]] && ok=$((ok + 1))
  done
  check '[[ $ok == 3 ]]' "3 confirms while the outbox is younger than 20 s: 202" "$ok of 3"
  for i in 0 1 2; do ack "${created[$i]}" CAPTURED; done
  wait_until 45 shedding
  check shedding "past 20 s of stuck outbox payment-service sheds (paystream_shedding_active 1, $(( $(date +%s) - t0 )) s in)"
  call POST "/v1/payments/${created[3]}/confirm" "$KEY" "" "f4-confirm-$RUN-3"
  check '[[ $STATUS == 503 ]]' "a confirm now: 503" "status $STATUS"
  check 'grep -q "^retry-after: [0-9]" <<<"$HEADERS"' "  with Retry-After ($(grep -m1 '^retry-after:' <<<"$HEADERS" | tr -d '\r'))"
  call POST /v1/payments "$KEY" "$(PAYMENT_BODY 125000 AUTOMATIC false tok_visa)" "f4-create-$RUN-late"
  check '[[ $STATUS == 201 ]]' "a create still answers 201 (creates never shed)" "status $STATUS"
  ack "$(json id "$BODY")" CREATED
  call GET "/v1/payments/${created[0]}" "$KEY"
  check '[[ $STATUS == 200 ]]' "reads still work: 200"
  local left=$(( 60 - ($(date +%s) - t0) )); (( left > 0 )) && sleep "$left"

  echo "-- Kafka back after $(( $(date +%s) - t0 )) s"
  for b in $brokers; do docker_start "$b"; done
  check '[[ $(docker ps --format "{{.Names}}" | grep -c "^paystream-kafka-[0-9]$") == $(grep -c . <<<"$brokers") ]]' "brokers started"
  # Not "the outbox is empty": the resumed sagas write new events at once. The claim is that every
  # event written while Kafka was away got published.
  local back; back=$(sql "SELECT NOW(6)")
  f4_stuck() { sql "SELECT COUNT(*) FROM payment_db.outbox_events WHERE created_at <= '$back' AND published_at IS NULL"; }
  wait_until 120 '[[ $(f4_stuck) == 0 ]]'
  check '[[ $(f4_stuck) == 0 ]]' "every event written during the outage published, $(( $(date +%s) - t0 )) s after it began" "$(f4_stuck) left"
  wait_until 30 '! shedding'
  check '! shedding' "shedding stopped"
  call POST "/v1/payments/${created[3]}/confirm" "$KEY" "" "f4-confirm-$RUN-3"
  check '[[ $STATUS == 202 ]]' "the refused confirm, retried with the same key: 202 (the refusal kept no idempotency record)" "status $STATUS"
  ack "${created[3]}" CAPTURED; ack "${created[4]}" CREATED
  for i in 0 1 2 3; do wait_until 60 '[[ $(db_status "${created[$i]}") == CAPTURED ]]'; done
  ok=0; for i in 0 1 2 3; do [[ $(db_status "${created[$i]}") == CAPTURED ]] && ok=$((ok + 1)); done
  check '[[ $ok == 4 ]]' "all 4 confirmed payments CAPTURED" "$ok of 4"
}
