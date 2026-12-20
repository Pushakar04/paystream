#!/usr/bin/env bash
# F2 (blueprint §2.4): two identical requests arrive at the same moment ON DIFFERENT INSTANCES.
# A second payment-service (8092) behind a second gateway (8070) shares MySQL and Redis with the
# first pair (design §2.7); 20 identical requests are released at one instant, 10 to each gateway.
# Expected: exactly one payment; every other answer is the replay of the winner or 409
# REQUEST_IN_PROGRESS; then the same race on confirm: one authorization at the bank.
TITLE="identical requests at once on two instances"

# race PATH BODY KEY -> fires 10 requests at each gateway at one instant; answers in $STATE/f2-race-*
race() {
  local path=$1 body=$2 key=$3 gate i gw pids=()
  gate=$(( $(now_ms) + 1500 ))
  rm -f "$STATE"/f2-race-*
  for i in $(seq 1 20); do
    gw=$([[ $((i % 2)) == 0 ]] && echo "$GW" || echo "$GW2")
    (
      while (( $(now_ms) < gate )); do :; done
      curl -s -m 30 -o "$STATE/f2-race-$i.body" -w '%{http_code}' -X POST "$gw$path" \
        -H "Authorization: Bearer $KEY" -H "Idempotency-Key: $key" \
        ${body:+-H 'Content-Type: application/json' -d "$body"} >"$STATE/f2-race-$i.code"
    ) &
    pids+=($!)
  done
  wait "${pids[@]}"   # only the requests: a bare wait would also wait for the services this shell started
}
# answers -> "code id-or-error" per request, sorted and counted
answers() {
  local i; for i in $(seq 1 20); do
    local b; b=$(cat "$STATE/f2-race-$i.body" 2>/dev/null)
    echo "$(cat "$STATE/f2-race-$i.code" 2>/dev/null) $(json id "$b")$(json code "$b")"
  done | sort | uniq -c | sed 's/^ *//'
}

scenario_f2() {
  echo "-- a second payment-service and gateway"
  start_svc payment-b; start_svc gateway-b
  wait_up payment-b 180 && wait_up gateway-b 180
  check 'is_up payment-b && is_up gateway-b' "payment-service B on $PAYMENT_B_URL, gateway B on $GW2 (same MySQL and Redis)"
  { new_merchant f2 && webhook_endpoint; } || { stop_svc gateway-b; stop_svc payment-b; return; }

  echo "-- 20 identical creates at one instant, 10 per gateway"
  race /v1/payments "$(PAYMENT_BODY 125000 AUTOMATIC false tok_visa)" "f2-create-$RUN"
  local summary ids
  summary=$(answers); note "answers: $(tr '\n' ';' <<<"$summary")"
  ids=$(cat "$STATE"/f2-race-*.body | grep -o '"id":"pay_[^"]*"' | sort -u)
  check '[[ $(grep -c . <<<"$ids") == 1 ]]' "every successful answer names the same payment" "$ids"
  check '[[ $(sql "SELECT COUNT(*) FROM payment_db.payments WHERE merchant_id = UNHEX('"'"'$MER_HEX'"'"')") == 1 ]]' \
    "exactly one payment in the database"
  check '! grep -vqE "^[0-9]+ (201 pay_|409 REQUEST_IN_PROGRESS)" <<<"$summary"' \
    "every answer is 201 (the winner or its replay) or 409 REQUEST_IN_PROGRESS" "$(tr '\n' ';' <<<"$summary")"
  local pay; pay=$(cut -d'"' -f4 <<<"$ids" | head -1); ack "$pay" CAPTURED
  note "(odd requests went to gateway B, even ones to gateway A)"

  echo "-- 20 identical confirms at one instant, 10 per gateway"
  race "/v1/payments/$pay/confirm" "" "f2-confirm-$RUN"
  summary=$(answers); note "answers: $(tr '\n' ';' <<<"$summary")"
  check '! grep -vqE "^[0-9]+ (202 pay_|409 REQUEST_IN_PROGRESS)" <<<"$summary"' \
    "every answer is 202 or 409 REQUEST_IN_PROGRESS" "$(tr '\n' ';' <<<"$summary")"
  wait_until 30 '[[ $(db_status "$pay") == CAPTURED ]]'
  check '[[ $(db_status "$pay") == CAPTURED ]]' "the payment is CAPTURED"
  check '[[ $(sim_calls "$pay:authorize:1") == 1 && $(sim_calls "$pay:authorize:2") == 0 ]]' \
    "the bank received one authorization request" "$(sim_calls "$pay:authorize:1")/$(sim_calls "$pay:authorize:2")"

  echo "-- the second pair is stopped"
  stop_svc gateway-b; stop_svc payment-b
  check '! is_up payment-b && ! is_up gateway-b' "payment-service B and gateway B stopped"
}
