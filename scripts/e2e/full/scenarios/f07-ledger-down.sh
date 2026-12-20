#!/usr/bin/env bash
# F7 (blueprint §2.4): the ledger is down while payments are captured. Expected: payments are not
# held back or undone (no cancel, no refund to "compensate" for a booking that is merely late); when
# the ledger returns it books each capture exactly once, from the events waiting in Kafka.
TITLE="ledger down during captures"

scenario_f7() {
  new_merchant f7 || return; webhook_endpoint || return
  stop_svc ledger
  check '! is_up ledger' "ledger-service stopped"

  local ids=() i
  for i in 1 2 3 4 5; do pay; ids+=("$PAY_ID"); done
  for i in "${ids[@]}"; do wait_until 30 '[[ $(db_status "$i") == CAPTURED ]]'; done
  local ok=0; for i in "${ids[@]}"; do [[ $(db_status "$i") == CAPTURED ]] && ok=$((ok + 1)); done
  check '[[ $ok == 5 ]]' "5 payments CAPTURED with the ledger down (captures don't wait for the books)" "$ok of 5"
  local booked
  booked=$(sql "SELECT COUNT(*) FROM ledger_db.journal_entries j JOIN payment_db.payments p ON p.id = j.reference_id WHERE p.merchant_id = UNHEX('$MER_HEX')")
  check '[[ $booked == 0 ]]' "none booked yet" "$booked"
  sleep 5

  start_svc ledger; wait_up ledger 180
  check 'is_up ledger' "ledger-service started again"
  wait_until 60 '[[ $(group_lag ledger-service) == 0 ]]'
  booked=$(sql "SELECT COUNT(*) FROM ledger_db.journal_entries j JOIN payment_db.payments p ON p.id = j.reference_id WHERE p.merchant_id = UNHEX('$MER_HEX') AND j.entry_type = 'PAYMENT_CAPTURE'")
  check '[[ $booked == 5 ]]' "it caught up: 5 captures booked, one each" "$booked"
  check '[[ $(sql "SELECT COUNT(*) FROM payment_db.refunds WHERE merchant_id = UNHEX('"'"'$MER_HEX'"'"')") == 0 ]]' \
    "no refund was made to compensate"
  ok=0; for i in "${ids[@]}"; do [[ $(db_status "$i") == CAPTURED ]] && ok=$((ok + 1)); done
  check '[[ $ok == 5 ]]' "every payment still CAPTURED (none cancelled or reversed)" "$ok of 5"
}
