#!/usr/bin/env bash
# F3 (blueprint §2.4): the service crashes after committing, before publishing. payment-service is
# restarted with its outbox relay OFF, takes a payment (committed, its events only in the outbox),
# and is killed with SIGKILL. Started normally, it publishes them and the payment goes all the way:
# captured, booked by the ledger, reported, and the merchant notified (the invariants check those).
TITLE="crash after commit, before publish"

scenario_f3() {
  new_merchant f3 || return; webhook_endpoint || return

  echo "-- payment-service restarted with its relay OFF"
  stop_svc payment
  start_svc payment --paystream.outbox.enabled=false
  wait_up payment 180
  check 'is_up payment' "payment-service up, relay off"

  call POST /v1/payments "$KEY" "$(PAYMENT_BODY 125000 AUTOMATIC true tok_visa)" "f3-$RUN"
  local pay; pay=$(json id "$BODY")
  check '[[ $STATUS == 202 && -n $pay ]]' "create + confirm $pay: 202 (committed)" "status $STATUS"
  ack "$pay" CAPTURED
  sleep 3                                 # a working relay publishes within a second: prove it is off
  local rows unpublished
  rows=$(sql "SELECT COUNT(*) FROM payment_db.outbox_events WHERE aggregate_id = $(uuid "$pay")")
  unpublished=$(sql "SELECT COUNT(*) FROM payment_db.outbox_events WHERE aggregate_id = $(uuid "$pay") AND published_at IS NULL")
  check '[[ $rows -ge 2 && $rows == "$unpublished" ]]' "its $rows events are in the outbox, none published" "$unpublished of $rows unpublished"
  check '[[ $(db_status "$pay") == AUTHORIZATION_PENDING ]]' "the payment waits in AUTHORIZATION_PENDING" "$(db_status "$pay")"

  echo "-- kill -9"
  stop_svc payment KILL
  check '! is_up payment' "payment-service killed (SIGKILL: no shutdown hook, nothing flushed)"
  check '[[ $(sql "SELECT COUNT(*) FROM payment_db.outbox_events WHERE aggregate_id = $(uuid "$pay") AND published_at IS NULL") == "$rows" ]]' \
    "the events are still in the outbox, unpublished"

  echo "-- started again, relay on"
  local t0; t0=$(date +%s)
  start_svc payment; wait_up payment 180
  check 'is_up payment' "payment-service up again"
  # Up to ~45 s of this is Kafka, not Paystream: the killed instance never left its consumer groups,
  # so its partitions (the bank's answer included) stay assigned to it until its session times out
  # (session.timeout.ms, 45 s by default). The answer waits in Kafka; nothing is lost.
  wait_until 120 '[[ $(db_status "$pay") == CAPTURED ]]'
  check '[[ $(db_status "$pay") == CAPTURED ]]' "$pay reached CAPTURED $(( $(date +%s) - t0 )) s after the restart (incl. startup)" "$(db_status "$pay")"
}
