#!/usr/bin/env bash
# F10 (blueprint §2.4): MySQL restarts while merchants are sending payments. Expected: during the
# restart requests fail cleanly (503 + Retry-After, never a 500 and never a half-made payment); a
# client that retries with the same idempotency key ends with exactly one payment per key; every
# service recovers by itself (connection pools re-connect, consumers resume: I9 without a restart).
TITLE="MySQL restarts mid-traffic"

# f10_client: 15 keys, one started per second; each retried with the same key until it gets a 2xx
# (honouring Retry-After, capped at 5 s) or 150 s pass. Logs "key status retry-after-present id".
f10_client() {
  local i key code ra hdr body t0 body_json pids=()
  body_json=$(PAYMENT_BODY 125000 AUTOMATIC true tok_visa)
  for i in $(seq -w 1 15); do
    key="f10-$RUN-$i"
    ( t0=$(date +%s)
      while :; do
        hdr="$STATE/f10-$i.h"; body="$STATE/f10-$i.b"
        code=$(curl -s -m 20 -o "$body" -D "$hdr" -w '%{http_code}' -X POST "$GW/v1/payments" \
          -H "Authorization: Bearer $KEY" -H "Idempotency-Key: $key" -H 'Content-Type: application/json' -d "$body_json")
        ra=$(tr -d '\r' <"$hdr" | grep -i -m1 '^retry-after:' | awk '{print $2}')
        echo "$key $code $([[ -n $ra ]] && echo ra || echo -) $(json id "$(cat "$body")")" >>"$STATE/f10-log"
        [[ $code == 2* ]] && break
        (( $(date +%s) - t0 > 150 )) && { echo "$key GAVE-UP" >>"$STATE/f10-log"; break; }
        ra=${ra:-1}; (( ra > 5 )) && ra=5; sleep "$ra"
      done ) &
    pids+=($!); sleep 1
  done
  wait "${pids[@]}"
}

scenario_f10() {
  new_merchant f10 || return; webhook_endpoint || return
  call GET /v1/payments?limit=1 "$KEY"    # warm the gateway's API-key cache
  rm -f "$STATE"/f10-*

  f10_client & local client=$!
  sleep 3
  local t0; t0=$(date +%s)
  docker_stop "$MYSQL"
  note "MySQL stopped after $(( $(date +%s) - t0 )) s (shutdown), down for 10 s"
  sleep 10
  docker_start "$MYSQL"
  check 'container_running "$MYSQL"' "MySQL back after $(( $(date +%s) - t0 )) s"
  wait "$client"

  local log=$STATE/f10-log
  note "statuses seen: $(awk '{print $2}' "$log" | sort | uniq -c | sed 's/^ *//' | tr '\n' ';')"
  check '! grep -q GAVE-UP "$log"' "every client key ended in a 2xx" "$(grep GAVE-UP "$log" | tr '\n' ' ')"
  check '[[ $(awk "\$2 ~ /^5/ && \$2 != 503" "$log" | grep -c .) == 0 ]]' "no 500/502/504: failures were 503s" \
    "$(awk '$2 ~ /^5/ && $2 != 503 {print $1, $2}' "$log" | sort -u | head -5 | tr '\n' ';')"
  local n503; n503=$(awk '$2 == 503' "$log" | grep -c .)
  check '[[ $(awk "\$2 == 503 && \$3 != \"ra\"" "$log" | grep -c .) == 0 ]]' "every 503 ($n503 of them) carried Retry-After"
  note "$n503 answers were 503 while MySQL was away (0 means the outage fell between requests)"

  local ids; ids=$(awk '$2 ~ /^2/ {print $4}' "$log" | sort -u)
  check '[[ $(grep -c "^pay_" <<<"$ids") == 15 ]]' "15 keys, 15 distinct payment ids" "$(grep -c "^pay_" <<<"$ids")"
  check '[[ $(sql "SELECT COUNT(*) FROM payment_db.payments WHERE merchant_id = UNHEX('"'"'$MER_HEX'"'"')") == 15 ]]' \
    "exactly 15 payments in the database: no duplicate from a retried key"
  local id; for id in $ids; do ack "$id" CAPTURED; done
  for id in $ids; do wait_until 60 '[[ $(db_status "$id") == CAPTURED ]]'; done
  local ok=0; for id in $ids; do [[ $(db_status "$id") == CAPTURED ]] && ok=$((ok + 1)); done
  check '[[ $ok == 15 ]]' "all 15 CAPTURED" "$ok of 15"
  local down; down=$(unhealthy)
  check '[[ -z $down ]]' "every service healthy again without a restart" "$down"
}
