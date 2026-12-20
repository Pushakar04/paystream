#!/usr/bin/env bash
# F12 (blueprint §2.4): the bank answers 503 to everything (/_sim/outage). Expected: the first calls
# fail and count against the acquirer circuit breaker, which opens; from then on authorizations are
# not sent at all, so the traffic reaching the bank falls (measured at the bank, /_sim/stats, not
# from the breaker's own metrics). A 503 is "maybe processed" (UNKNOWN): those payments go to
# inquiries, never to a second authorization. When the bank is back, every payment ends in a stated
# state, the breaker closes, and new payments are captured again.
TITLE="bank answers 503 (retry storm)"

f12_stat() { num "$1" "$(curl -s -m 5 -H "X-Api-Key: $SIM_KEY" "$SIM/_sim/stats")"; }
f12_breaker() { # -> the acquirer-operations breaker's state (closed, open, half_open, ...)
  curl -s -m 5 "$AUTH_MGMT/actuator/prometheus" | grep '^resilience4j_circuitbreaker_state{' \
    | grep 'name="acquirer-operations"' | awk '$2 ~ /^1/' | grep -o 'state="[a-z_]*"' | cut -d'"' -f2
}
f12_outage() { curl -s -m 5 -o /dev/null -w '%{http_code}' -X POST -H "X-Api-Key: $SIM_KEY" -H 'Content-Type: application/json' -d "{\"enabled\":$1}" "$SIM/_sim/outage"; }

f12_statuses() { local i; for i in "$@"; do db_status "$i"; done; }   # one status per payment, per line

f12_pay() { # a tok_visa payment that may be refused while the breaker recovers: acknowledged as TERMINAL
  call POST /v1/payments "$KEY" "$(PAYMENT_BODY 125000 AUTOMATIC true tok_visa)" "f12-$RUN-$RANDOM$RANDOM"
  PAY_ID=$(json id "$BODY"); ack "$PAY_ID" TERMINAL
}

scenario_f12() {
  new_merchant f12 || return; webhook_endpoint || return
  check '[[ $(f12_breaker) == closed ]]' "the acquirer breaker starts closed" "$(f12_breaker)"
  local auth0 rej0; auth0=$(f12_stat authorize); rej0=$(f12_stat rejected_503)

  check '[[ $(f12_outage true) == 200 ]]' "bank outage switched on: every call answers 503"
  local ids=() i
  for i in $(seq 1 20); do
    call POST /v1/payments "$KEY" "$(PAYMENT_BODY 125000 AUTOMATIC true tok_visa)" "f12-$RUN-$i"
    [[ $STATUS =~ ^20[12]$ ]] && { ids+=("$(json id "$BODY")"); ack "$(json id "$BODY")" TERMINAL; }
    sleep 0.3
  done
  check '[[ ${#ids[@]} == 20 ]]' "20 payments accepted (202): the outage is behind Kafka, not in front of the merchant" "${#ids[@]}"
  wait_until 30 '[[ $(f12_breaker) == open ]]'
  check '[[ $(f12_breaker) == open ]]' "the breaker opened"
  wait_until 60 '[[ $(group_lag authorization-service) == 0 ]]'
  local sent=$(( $(f12_stat authorize) - auth0 )) rejected=$(( $(f12_stat rejected_503) - rej0 ))
  note "the bank received $sent authorization calls for 20 payments; it refused $rejected calls in all (inquiries included)"
  check '[[ $sent -ge 10 && $sent -lt 20 ]]' "the breaker cut the traffic: $sent of 20 authorizations reached the bank (>= minimum-calls 10)" "$sent"
  local mid; mid=$(for i in "${ids[@]}"; do db_status "$i"; done | sort | uniq -c | sed 's/^ *//' | tr '\n' ';')
  note "during the outage: $mid"
  check '[[ $mid != *CAPTURED* && $mid != *AUTHORIZED* ]]' "nothing was authorized by a bank that is down" "$mid"

  sleep 10
  check '[[ $(f12_outage false) == 200 ]]' "bank outage switched off"
  wait_until 180 '! grep -qE "^(CREATED|AUTHORIZATION_PENDING|OUTCOME_UNKNOWN)$" <<<"$(f12_statuses "${ids[@]}")"'
  local end; end=$(for i in "${ids[@]}"; do db_status "$i"; done | sort | uniq -c | sed 's/^ *//' | tr '\n' ';')
  note "after the outage: $end"
  check '! grep -qvE "^(FAILED|DECLINED|CAPTURED)$" <<<"$(f12_statuses "${ids[@]}")"' \
    "every payment ended in a stated state (the inquiries resolved the UNKNOWN ones)" "$end"
  local resent=0; for i in "${ids[@]}"; do (( $(sim_calls "$i:authorize:1") + $(sim_calls "$i:authorize:2") > 0 )) && resent=$((resent + 1)); done
  check '[[ $resent == 0 ]]' "no authorization was sent again after the outage: nobody can be charged for a refused call" "$resent"

  local p="" t0; t0=$(date +%s)
  while (( $(date +%s) - t0 < 120 )); do
    f12_pay; p=$PAY_ID
    wait_until 20 '[[ $(db_status "$p") =~ ^(CAPTURED|FAILED)$ ]]'
    [[ $(db_status "$p") == CAPTURED ]] && break
    sleep 5
  done
  check '[[ $(db_status "$p") == CAPTURED ]]' "a new payment is CAPTURED $(( $(date +%s) - t0 )) s after the outage (breaker half-open, then closing)" "$(db_status "$p")"
  for i in 1 2 3 4 5; do f12_pay; sleep 0.5; done
  wait_until 30 '[[ $(f12_breaker) == closed ]]'
  check '[[ $(f12_breaker) == closed ]]' "the breaker closed after its probes succeeded" "$(f12_breaker)"
}
