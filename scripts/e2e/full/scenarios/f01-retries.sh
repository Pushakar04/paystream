#!/usr/bin/env bash
# F1 (blueprint §2.4): the merchant retries the same request. Expected: the same payment, the same
# status code, one charge at the bank; the same key with another body is refused.
TITLE="merchant retries the same request"

scenario_f1() {
  new_merchant f1 || return; webhook_endpoint || return
  local key="f1-create-$RUN" body id first_status
  body=$(PAYMENT_BODY 125000 AUTOMATIC true tok_visa)

  echo "-- create + confirm, sent three times with one key"
  call POST /v1/payments "$KEY" "$body" "$key"; id=$(json id "$BODY"); first_status=$STATUS
  check '[[ $first_status =~ ^20[12]$ && -n $id ]]' "first attempt: $first_status, $id"
  ack "$id" CAPTURED
  call POST /v1/payments "$KEY" "$body" "$key"
  check '[[ $STATUS == "$first_status" && $(json id "$BODY") == "$id" ]]' \
    "retry while the saga runs: the same $first_status, the same payment" "$STATUS $(json id "$BODY")"
  wait_until 30 '[[ $(db_status "$id") == CAPTURED ]]'
  check '[[ $(db_status "$id") == CAPTURED ]]' "the payment is CAPTURED"
  call POST /v1/payments "$KEY" "$body" "$key"
  check '[[ $STATUS == "$first_status" && $(json id "$BODY") == "$id" ]]' \
    "retry after it finished: the same $first_status (the stored answer), the same payment" "$STATUS"
  call POST /v1/payments "$KEY" "$(PAYMENT_BODY 999 AUTOMATIC true tok_visa)" "$key"
  check '[[ $STATUS == 422 && $(json code "$BODY") == IDEMPOTENCY_KEY_REUSED ]]' \
    "the same key with another amount: 422 IDEMPOTENCY_KEY_REUSED" "$STATUS $(json code "$BODY")"

  echo "-- confirm sent three times with one key"
  call POST /v1/payments "$KEY" "$(PAYMENT_BODY 50000 AUTOMATIC false tok_visa)" "f1-create2-$RUN"
  local id2; id2=$(json id "$BODY"); ack "$id2" CAPTURED
  local codes=""
  for i in 1 2 3; do call POST "/v1/payments/$id2/confirm" "$KEY" "" "f1-confirm-$RUN"; codes+="$STATUS "; done
  check '[[ $codes == "202 202 202 " ]]' "confirm x3 with one key: 202 202 202" "$codes"
  wait_until 30 '[[ $(db_status "$id2") == CAPTURED ]]'
  check '[[ $(sql "SELECT COUNT(*) FROM payment_db.payments WHERE merchant_id = UNHEX('"'"'$MER_HEX'"'"')") == 2 ]]' \
    "two payments for this merchant, not six"
  check '[[ $(sim_calls "$id2:authorize:1") == 1 && $(sim_calls "$id2:authorize:2") == 0 ]]' \
    "the bank received one authorization request for $id2 (request id :authorize:1, no :authorize:2)" \
    "$(sim_calls "$id2:authorize:1")/$(sim_calls "$id2:authorize:2")"
}
