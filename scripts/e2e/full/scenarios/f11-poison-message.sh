#!/usr/bin/env bash
# F11 (blueprint §2.4): a poison message. A record that can never be processed (valid headers, body
# not JSON) is published to paystream.payment.events.v1 on the same partition as a real payment,
# just before that payment's next events. Expected: each consumer of the topic dead-letters it
# (<topic>.<group>.dlt) instead of retrying forever, and the real payment behind it is still
# captured, booked, reported and notified (the invariants check that). I6 accepts exactly the
# dead letters planted here, and no others.
TITLE="poison message"

f11_delta() { # DLT -> how many records it gained during this scenario
  local now before
  now=$(dlt_counts | awk -v d="$1" '$1 == d {print $2}')
  before=$(awk -v d="$1" '$1 == d {print $2}' "$STATE/dlt-before")
  echo $(( ${now:-0} - ${before:-0} ))
}

scenario_f11() {
  new_merchant f11 || return; webhook_endpoint || return
  call POST /v1/payments "$KEY" "$(PAYMENT_BODY 125000 AUTOMATIC false tok_visa)" "f11-create-$RUN"
  local pay; pay=$(json id "$BODY")
  check '[[ $STATUS == 201 ]]' "a payment created (not confirmed yet): $pay" "status $STATUS"
  ack "$pay" CAPTURED
  wait_until 15 '[[ $(sql "SELECT COUNT(*) FROM payment_db.outbox_events WHERE aggregate_id = $(uuid "$pay") AND published_at IS NULL") == 0 ]]'
  local key; key=$(sql "SELECT partition_key FROM payment_db.outbox_events WHERE aggregate_id = $(uuid "$pay") LIMIT 1")

  local t=paystream.payment.events.v1
  printf 'event_type:payment.captured,event_version:1,content-type:application/json\t%s\t%s\n' "$key" \
    'this is not JSON {' | kafka_produce "$t"
  note "published a malformed payment.captured on $t, key $key (the payment's partition)"
  PLANTED_DLT=$(printf '%s 1\n' "$t.ledger-service.dlt" "$t.notification-service.dlt" "$t.reconciliation-service.dlt" "$t.reporting-service.dlt")

  call POST "/v1/payments/$pay/confirm" "$KEY" "" "f11-confirm-$RUN"
  check '[[ $STATUS == 202 ]]' "then confirmed: 202 (its events queue behind the poison message)" "status $STATUS"
  wait_until 60 '[[ $(db_status "$pay") == CAPTURED ]]'
  check '[[ $(db_status "$pay") == CAPTURED ]]' "the payment is CAPTURED"

  local g ok=0 seen="" d
  for g in ledger-service notification-service reconciliation-service reporting-service; do
    wait_until 60 "(( \$(f11_delta $t.$g.dlt) >= 1 ))"
    d=$(f11_delta "$t.$g.dlt"); seen+=" $g:+$d"
    [[ $d == 1 ]] && ok=$((ok + 1))
  done
  check '[[ $ok == 4 ]]' "each of the 4 consumers dead-lettered it exactly once" "$seen"
  wait_until 60 '[[ $(sql "SELECT COUNT(*) FROM ledger_db.journal_entries WHERE reference_id = $(uuid "$pay")") == 1 ]]'
  check '[[ $(sql "SELECT COUNT(*) FROM ledger_db.journal_entries WHERE reference_id = $(uuid "$pay")") == 1 ]]' \
    "the payment behind it is booked (the ledger's partition is not blocked)"
}
