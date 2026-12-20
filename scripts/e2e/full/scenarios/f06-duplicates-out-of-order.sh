#!/usr/bin/env bash
# F6 (blueprint §2.4): Kafka delivers duplicates, and out of order. Every event of a captured payment
# is read back from paystream.payment.events.v1 and published again, newest first, so each consumer
# gets a second copy of everything, with older revisions after the newest. Expected: the ledger books
# the capture once, the merchant is notified once per event, the reporting row is unchanged; every
# consumer group has read the copies (lag 0), so "unchanged" is not "never received".
TITLE="duplicate and out-of-order events"

TOPIC_PAYMENTS=paystream.payment.events.v1
f6_snapshot() { # PAYMENT_HEX -> one line describing everything the consumers built from it
  local h=$1
  echo "journal=$(sql "SELECT COUNT(*) FROM ledger_db.journal_entries WHERE reference_id = UNHEX('$h')")" \
       "events=$(sql "SELECT COUNT(*) FROM notification_db.webhook_events WHERE object_id = '$(pubid pay "$h")'")" \
       "deliveries=$(sql "SELECT COUNT(*) FROM notification_db.webhook_events e JOIN notification_db.webhook_deliveries d ON d.event_id = e.id WHERE e.object_id = '$(pubid pay "$h")'")" \
       "report=$(sql "SELECT status FROM reporting_db.payment_read_model WHERE payment_id = UNHEX('$h')")" \
       "row-cksum=$(sql "SELECT * FROM reporting_db.payment_read_model WHERE payment_id = UNHEX('$h')" | cksum | cut -d' ' -f1)"
}
f6_lag0() { # every consumer of payment events has read to the end
  local g l; for g in ledger-service notification-service reconciliation-service reporting-service; do
    l=$(group_lag "$g"); [[ $l == 0 ]] || return 1
  done
}

scenario_f6() {
  new_merchant f6 || return; webhook_endpoint || return
  pay; local p=$PAY_ID h; h=$(hexid "$PAY_ID")
  wait_until 30 '[[ $(db_status "$p") == CAPTURED ]]'
  check '[[ $(db_status "$p") == CAPTURED ]]' "a payment, CAPTURED: $p"
  quiesce >/dev/null
  local before; before=$(f6_snapshot "$h")
  note "before: $before"

  local key; key=$(sql "SELECT partition_key FROM payment_db.outbox_events WHERE aggregate_id = UNHEX('$h') LIMIT 1")
  local records; records=$(kafka_read "$TOPIC_PAYMENTS" | awk -F'\t' -v k="$key" '$2 == k')
  local n; n=$(grep -c . <<<"$records")
  check '[[ $n -ge 3 ]]' "its $n events read back from $TOPIC_PAYMENTS (key $key)" "$n"
  tac <<<"$records" | kafka_produce "$TOPIC_PAYMENTS"
  wait_until 30 '[[ $(kafka_read "$TOPIC_PAYMENTS" | awk -F"\t" -v k="$key" "\$2 == k" | grep -c .) == $((2 * n)) ]]'
  check '[[ $(kafka_read "$TOPIC_PAYMENTS" | awk -F"\t" -v k="$key" "\$2 == k" | grep -c .) == $((2 * n)) ]]' \
    "published again, newest first: the topic now holds $((2 * n)) records for this payment"
  wait_until 60 f6_lag0
  check f6_lag0 "ledger, notification, reconciliation and reporting have all read the copies (lag 0)"
  sleep 3
  local after; after=$(f6_snapshot "$h")
  check '[[ $after == "$before" ]]' "nothing changed: one booking, one webhook per event, the same reporting row" "after: $after"
  check '[[ $before == journal=1\ * ]]' "  (the capture is booked exactly once)" "$before"
}
