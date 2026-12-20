#!/usr/bin/env bash
# F5 (blueprint §2.4): the bank times out. The simulator approves the authorization, then answers
# after the caller's 2 s read timeout (tok_timeout_then_success). Expected: the payment goes to
# OUTCOME_UNKNOWN, the inquiry (GET /status, which changes nothing at the bank) finds the approval,
# and the payment is captured. The authorization is never sent a second time: a second request id
# would be a second charge if the first one had gone through.
TITLE="bank times out after approving"

scenario_f5() {
  new_merchant f5 || return; webhook_endpoint || return
  call POST /v1/payments "$KEY" "$(PAYMENT_BODY 125000 AUTOMATIC true tok_timeout_then_success)" "f5-$RUN"
  local pay; pay=$(json id "$BODY")
  check '[[ $STATUS =~ ^20[12]$ && -n $pay ]]' "create + confirm with tok_timeout_then_success: $STATUS, $pay" "status $STATUS"
  ack "$pay" CAPTURED

  local seen="" s t0; t0=$(date +%s)
  while (( $(date +%s) - t0 < 60 )); do
    s=$(db_status "$pay")
    [[ $seen == *" $s"* ]] || seen+=" $s"
    [[ $s == CAPTURED ]] && break
    sleep 0.3
  done
  note "statuses seen:$seen"
  check '[[ $seen == *OUTCOME_UNKNOWN* ]]' "the payment went through OUTCOME_UNKNOWN (no answer within the read timeout)" "$seen"
  check '[[ $(db_status "$pay") == CAPTURED ]]' "the inquiry found the approval: CAPTURED $(( $(date +%s) - t0 )) s after confirm" "$(db_status "$pay")"
  check '[[ $(sim_calls "$pay:authorize:1") == 1 && $(sim_calls "$pay:authorize:2") == 0 ]]' \
    "the bank received the authorization once (:authorize:1), never a second id (:authorize:2)" \
    "$(sim_calls "$pay:authorize:1")/$(sim_calls "$pay:authorize:2")"
}
