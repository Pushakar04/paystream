#!/usr/bin/env bash
# F8 (blueprint §2.4): the merchant's webhook receiver is down. Expected: each delivery follows the
# retry schedule (compressed here to 1s,2s,2s: 4 attempts) and ends DEAD, payments are unaffected;
# when the receiver is back, a manual redelivery delivers every one, and the receiver accepts the
# signature (it verifies each request with the endpoint's secret).
TITLE="merchant's receiver down"

f8_count() { # STATUS -> deliveries of this scenario's endpoint in that status
  sql "SELECT COUNT(*) FROM notification_db.webhook_deliveries WHERE endpoint_id = UNHEX('$(hexid "$ENDPOINT")') AND status = '$1'"
}

scenario_f8() {
  new_merchant f8 || return; webhook_endpoint || return
  stop_svc receiver
  check '! receiver_up' "the sample receiver stopped"

  local ids=() i
  for i in 1 2; do pay; ids+=("$PAY_ID"); done
  for i in "${ids[@]}"; do wait_until 30 '[[ $(db_status "$i") == CAPTURED ]]'; done
  local ok=0; for i in "${ids[@]}"; do [[ $(db_status "$i") == CAPTURED ]] && ok=$((ok + 1)); done
  check '[[ $ok == 2 ]]' "2 payments CAPTURED: a dead receiver doesn't hold payments back" "$ok of 2"

  wait_until 60 '[[ $(f8_count PENDING) == 0 && $(f8_count IN_FLIGHT) == 0 && $(f8_count DEAD) -ge 2 ]]'
  local dead; dead=$(f8_count DEAD)
  check '[[ $dead -ge 2 && $(f8_count SUCCEEDED) == 0 && $(f8_count PENDING) == 0 ]]' "every delivery ended DEAD ($dead of them)"
  local attempts
  attempts=$(sql "SELECT GROUP_CONCAT(DISTINCT CONCAT(attempts, ':', dead_reason)) FROM notification_db.webhook_deliveries WHERE endpoint_id = UNHEX('$(hexid "$ENDPOINT")')")
  check '[[ $attempts == "4:schedule_exhausted" ]]' "  each after 4 attempts (1 + the 3 waits of 1s,2s,2s): schedule_exhausted" "$attempts"

  restart_receiver
  check 'receiver_up' "the receiver is back"
  local d codes=""
  for d in $(sql "SELECT HEX(id) FROM notification_db.webhook_deliveries WHERE endpoint_id = UNHEX('$(hexid "$ENDPOINT")') AND status = 'DEAD'"); do
    call POST "/v1/webhook-deliveries/$(pubid whd "$d")/redeliver" "$KEY"; codes+="$STATUS "
  done
  check '[[ $(tr " " "\n" <<<"$codes" | grep -c .) == "$dead" && -z $(tr " " "\n" <<<"$codes" | grep -v "^202$" | grep .) ]]' \
    "a redelivery asked for each DEAD delivery: 202" "$codes"
  wait_until 30 '[[ $(f8_count SUCCEEDED) == "$dead" ]]'
  check '[[ $(f8_count SUCCEEDED) == "$dead" ]]' "every delivery SUCCEEDED" "$(f8_count SUCCEEDED) of $dead"
  local received; received=$(curl -s -m 3 "$RECEIVER/_control/received")
  check '[[ $(grep -c " verified$" <<<"$received") -ge $dead && $(grep -c " rejected$" <<<"$received") == 0 ]]' \
    "the receiver verified every signature and rejected none" "$(grep -c " verified$" <<<"$received") verified"
}
