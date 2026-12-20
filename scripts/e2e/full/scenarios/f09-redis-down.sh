#!/usr/bin/env bash
# F9 (blueprint §2.4): Redis is down. Expected: idempotency falls back to MySQL, so identical
# concurrent requests still make exactly one payment; payments still complete; the login rate limit
# still holds (each gateway instance limits on its own, P11-10); API keys seen before keep working
# (the gateway's in-process cache). Redis back: everything as before.
TITLE="Redis down"

f9_codes() { local f; for f in "$STATE"/f9-*.code; do cat "$f"; echo; done; }   # one per line

scenario_f9() {
  new_merchant f9 || return; webhook_endpoint || return
  call GET /v1/payments?limit=1 "$KEY"     # the gateway now holds the key in its in-process cache
  check '[[ $STATUS == 200 ]]' "the merchant's API key works (and is cached in the gateway)"

  docker_stop "$REDIS_CONTAINER"
  check '! container_running "$REDIS_CONTAINER"' "Redis stopped"

  echo "-- 10 identical create + confirm requests at one instant, Redis down"
  local gate i body key="f9-create-$RUN" pids=()
  body=$(PAYMENT_BODY 125000 AUTOMATIC true tok_visa)
  gate=$(( $(now_ms) + 1000 )); rm -f "$STATE"/f9-*
  for i in $(seq 1 10); do
    ( while (( $(now_ms) < gate )); do :; done
      curl -s -m 30 -o "$STATE/f9-$i.body" -w '%{http_code}' -X POST "$GW/v1/payments" -H "Authorization: Bearer $KEY" \
        -H "Idempotency-Key: $key" -H 'Content-Type: application/json' -d "$body" >"$STATE/f9-$i.code" ) &
    pids+=($!)
  done
  wait "${pids[@]}"
  local codes ids
  codes=$(f9_codes | sort | uniq -c | sed 's/^ *//' | tr '\n' ';')
  ids=$(cat "$STATE"/f9-*.body | grep -o '"id":"pay_[^"]*"' | sort -u)
  note "answers: $codes"
  check '[[ $(grep -c . <<<"$ids") == 1 ]]' "every successful answer names the same payment" "$ids"
  check '[[ $(sql "SELECT COUNT(*) FROM payment_db.payments WHERE merchant_id = UNHEX('"'"'$MER_HEX'"'"')") == 1 ]]' \
    "exactly one payment (MySQL's unique idempotency key, no Redis)"
  check '! grep -vqE "^(201|202|409)$" <<<"$(f9_codes)"' "every answer is 201/202 or 409 REQUEST_IN_PROGRESS" "$codes"
  local pay; pay=$(cut -d'"' -f4 <<<"$ids" | head -1); ack "$pay" CAPTURED
  wait_until 30 '[[ $(db_status "$pay") == CAPTURED ]]'
  check '[[ $(db_status "$pay") == CAPTURED ]]' "the payment is CAPTURED with Redis down"

  echo "-- the login rate limit still holds"
  local n429=0 first429="" ra=""
  for i in $(seq 1 15); do
    call POST /v1/auth/login "" "{\"email\":\"nobody-$RUN@example.com\",\"password\":\"wrong-$i\"}"
    if [[ $STATUS == 429 ]]; then n429=$((n429 + 1)); [[ -z $first429 ]] && { first429=$i; ra=$(grep -m1 '^retry-after:' <<<"$HEADERS"); }; fi
  done
  check '[[ $n429 -ge 1 ]]' "15 wrong logins: limited from attempt ${first429:-?} on (429, $ra), per-instance bucket" "no 429"

  docker_start "$REDIS_CONTAINER"
  check 'container_running "$REDIS_CONTAINER"' "Redis started again"
  pay; local after=$PAY_ID
  wait_until 30 '[[ $(db_status "$after") == CAPTURED ]]'
  check '[[ $(db_status "$after") == CAPTURED ]]' "a payment after Redis is back: CAPTURED"
}
