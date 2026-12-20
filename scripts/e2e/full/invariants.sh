#!/usr/bin/env bash
# The global invariants I1..I9 (Phase 14 design §2.3), run after every scenario once the system is
# quiet. They ask the business question: after this went wrong, is the money still right?
#
# Scope: the scenario's own merchants (each scenario makes fresh ones), so one scenario's numbers
# can be read on their own. I2, I6 and I9 are global.
#
# Every source is a variable or a function, so selftest.sh can point each invariant at planted bad
# data and see it FAIL (design T14-b: a checker never seen failing proves nothing).
# Sourced after lib.sh and stack.sh.

PDB="${PDB:-payment_db}"; LDB="${LDB:-ledger_db}"; NDB="${NDB:-notification_db}"; RDB="${RDB:-reporting_db}"
OUTBOX_DBS="${OUTBOX_DBS:-payment_db merchant_db authorization_db ledger_db recon_db}"
TRANSITIONAL="'AUTHORIZATION_PENDING','OUTCOME_UNKNOWN','CAPTURE_PENDING','CAPTURE_UNKNOWN'"
TERMINAL_RE='^(AUTHORIZED|DECLINED|FAILED|CAPTURED|PARTIALLY_REFUNDED|REFUNDED|CANCELLED|EXPIRED)$'
CONSUMER_GROUPS="${CONSUMER_GROUPS:-authorization-service ledger-service notification-service payment-service-resolutions payment-service-saga reconciliation-service reporting-service}"

# Sources (overridden by selftest.sh)
activity_lines() { cat "$FILES_DIR"/activity-*.csv* 2>/dev/null | grep -v '^request_id,\|^TRAILER,'; }
ledger_metrics() { curl -s -m 5 "$LEDGER_MGMT/actuator/prometheus"; }
reporting_verify() {
  curl -s -m 120 -X POST "$REPORTING_MGMT/actuator/projections" -H "Authorization: Bearer $OPS_TOKEN" \
    -H 'Content-Type: application/json' -d '{"action":"verify"}'
}
unhealthy() { health_report; }

# scope SCENARIO -> MERS: SQL list of the scenario's merchant UUIDs ("" if none)
scope() {
  MERS=$(awk -v s="$1" '$1 == s { printf "%sUNHEX(\x27%s\x27)", (n++ ? "," : ""), $3 }' "$STATE/merchants" 2>/dev/null)
}
inv() { # NAME pass|fail DETAIL
  echo "INV|$SCENARIO|$1|$2|$3" >>"$OUT/results.txt"
  if [[ $2 == pass ]]; then printf '  \033[32mOK  \033[0m %s %s\n' "$1" "$3"
  else printf '  \033[31mBAD \033[0m %s %s\n' "$1" "$3"; FAILS=$((FAILS + 1)); fi
}
# payments of the scope: hex id, status, authorized, captured, refunded
scope_payments() {
  sql "SELECT HEX(id), status, amount_authorized, amount_captured, amount_refunded
       FROM $PDB.payments WHERE merchant_id IN ($MERS) ORDER BY id"
}

# quiesce [SECONDS] -> waits until nothing is in flight: no payment between states, no pending
# refund, every outbox drained, every consumer group caught up, no webhook delivery pending.
quiescent() {
  local n db
  n=$(sql "SELECT COUNT(*) FROM $PDB.payments WHERE merchant_id IN ($MERS) AND status IN ($TRANSITIONAL)")
  [[ $n == 0 ]] || { QUIET_WHY="$n payment(s) between states"; return 1; }
  n=$(sql "SELECT COUNT(*) FROM $PDB.refunds WHERE merchant_id IN ($MERS) AND status = 'PENDING'")
  [[ $n == 0 ]] || { QUIET_WHY="$n refund(s) pending"; return 1; }
  for db in $OUTBOX_DBS; do
    n=$(sql "SELECT COUNT(*) FROM $db.outbox_events WHERE published_at IS NULL")
    [[ $n == 0 ]] || { QUIET_WHY="$db outbox: $n unpublished"; return 1; }
  done
  n=$(all_lags | awk -v gs=" $CONSUMER_GROUPS " 'index(gs, " " $1 " ") && $2 > 0 { printf "%s lag %d; ", $1, $2 }')
  [[ -z $n ]] || { QUIET_WHY="consumer groups: $n"; return 1; }
  n=$(sql "SELECT COUNT(*) FROM $NDB.webhook_deliveries d JOIN $NDB.webhook_events e ON e.id = d.event_id
           WHERE e.merchant_id IN ($MERS) AND d.status IN ('PENDING','IN_FLIGHT')")
  [[ $n == 0 ]] || { QUIET_WHY="$n webhook deliveries pending"; return 1; }
  return 0
}
quiesce() {
  local start; start=$(date +%s)
  if wait_until "${1:-180}" quiescent; then
    note "quiet after $(( $(date +%s) - start )) s"; sleep 6   # one ledger invariant run (every 5 s)
    return 0
  fi
  inv quiesce fail "still busy after ${1:-180} s: $QUIET_WHY"; return 1
}

# I1 no duplicate capture; the bank and payment_db agree (the bank's own activity file)
inv_I1() {
  local bank bad
  # per payment (request ids start with pay_...): approved authorizations, successful captures, captured sum
  bank=$(activity_lines | awk -F, '{ split($1, r, ":"); p = r[1] }
    $2 == "authorize" && $3 == "APPROVED" { a[p]++; seen[p] = 1 }
    $2 == "capture" && $3 == "SUCCEEDED" { c[p]++; s[p] += $4; seen[p] = 1 }
    END { for (p in seen) print p, a[p] + 0, c[p] + 0, s[p] + 0 }' \
    | while read -r p a c s; do [[ -n $p ]] && echo "$(hexid "$p") $a $c $s"; done)
  bad=$(scope_payments | awk -F'\t' -v bank="$bank" '
    BEGIN { n = split(bank, l, "\n"); for (i = 1; i <= n; i++) { split(l[i], f, " "); A[f[1]] = f[2]; C[f[1]] = f[3]; S[f[1]] = f[4] } }
    NF { if (C[$1] + 0 > 1) printf " %s:%d-captures-at-bank", $1, C[$1]
         if (A[$1] + 0 > 1) printf " %s:%d-authorizations-at-bank", $1, A[$1]
         if (S[$1] + 0 != $4) printf " %s:bank-captured-%d-vs-payment-%d", $1, S[$1] + 0, $4
         if ($4 > $3) printf " %s:captured-%d>authorized-%d", $1, $4, $3 }')
  if [[ -z $bad ]]; then inv I1 pass "(bank file and payment_db agree; at most one capture per payment)"
  else inv I1 fail "$bad"; fi
}

# I2 every journal entry balances, balances match their lines (ledger-service's own checker)
inv_I2() {
  local m g v bad="" ; m=$(ledger_metrics)
  for g in paystream_ledger_unbalanced_entries paystream_ledger_trial_balance_mismatches paystream_ledger_balance_drift_accounts; do
    v=$(grep "^$g" <<<"$m" | awk '{print $2}' | head -1)
    if [[ -z $v ]]; then bad+=" $g:missing"      # a missing gauge must not read as 0
    elif [[ ! $v =~ ^0(\.0)?$ ]]; then bad+=" $g:$v"; fi
  done
  if [[ -z $bad ]]; then inv I2 pass "(unbalanced 0, trial balance mismatches 0, drifted balances 0)"
  else inv I2 fail "$bad"; fi
}

# I3 no acknowledged payment lost: each one exists and ended where it must
inv_I3() {
  local bad="" n=0 p want sc got
  while read -r p want sc; do
    [[ $sc == "$SCENARIO" && -n $p ]] || continue; n=$((n + 1))
    got=$(sql "SELECT status FROM $PDB.payments WHERE id = $(uuid "$p")")
    if [[ -z $got ]]; then bad+=" $p:missing"
    elif [[ $want == TERMINAL ]]; then [[ $got =~ $TERMINAL_RE ]] || bad+=" $p:$got"
    elif [[ $got != "$want" ]]; then bad+=" $p:$got(want-$want)"; fi
  done <"$STATE/acked"
  if [[ -z $bad ]]; then inv I3 pass "($n acknowledged, all present and where they must be)"
  else inv I3 fail "$bad"; fi
}

# I4 the ledger agrees with payments: one capture entry per captured payment, same amounts
inv_I4() {
  local rows bad
  rows=$(sql "SELECT HEX(p.id), p.amount_captured, p.amount_refunded,
      (SELECT COUNT(*) FROM $LDB.journal_entries e WHERE e.reference_id = p.id AND e.entry_type = 'PAYMENT_CAPTURE'),
      (SELECT COALESCE(SUM(l.amount), 0) FROM $LDB.journal_entries e
         JOIN $LDB.ledger_lines l ON l.journal_entry_id = e.id JOIN $LDB.accounts a ON a.id = l.account_id
         WHERE e.reference_id = p.id AND e.entry_type = 'PAYMENT_CAPTURE'
           AND a.account_type = 'ACQUIRER_RECEIVABLE' AND l.direction = 'DEBIT'),
      (SELECT COALESCE(SUM(l.amount), 0) FROM $LDB.journal_entries e
         JOIN $LDB.ledger_lines l ON l.journal_entry_id = e.id JOIN $LDB.accounts a ON a.id = l.account_id
         WHERE e.reference_id = p.id AND e.entry_type = 'PAYMENT_REFUND'
           AND a.account_type = 'ACQUIRER_RECEIVABLE' AND l.direction = 'CREDIT')
      FROM $PDB.payments p WHERE p.merchant_id IN ($MERS)")
  bad=$(awk -F'\t' 'NF { want = ($2 > 0) ? 1 : 0
      if ($4 != want) printf " %s:%d-capture-entries", $1, $4
      if ($5 != $2) printf " %s:booked-%d-vs-captured-%d", $1, $5, $2
      if ($6 != $3) printf " %s:refund-booked-%d-vs-refunded-%d", $1, $6, $3 }' <<<"$rows")
  if [[ -z $bad ]]; then inv I4 pass "($(grep -c . <<<"$rows") payments: each capture booked once, amounts equal)"
  else inv I4 fail "$bad"; fi
}

# I5 refunded <= captured; refunds agree with the payment and with the bank
inv_I5() {
  local rows bad bankref
  rows=$(sql "SELECT HEX(p.id), p.amount_captured, p.amount_refunded,
      (SELECT COALESCE(SUM(r.amount), 0) FROM $PDB.refunds r WHERE r.payment_id = p.id AND r.status = 'SUCCEEDED')
      FROM $PDB.payments p WHERE p.merchant_id IN ($MERS)")
  bankref=$(activity_lines | awk -F, '$2 == "refund" && $3 == "SUCCEEDED" { split($1, r, ":"); s[r[1]] += $4 } END { for (p in s) print p, s[p] }' \
    | while read -r p s; do echo "$(hexid "$p") $s"; done)
  bad=$(awk -F'\t' -v bank="$bankref" 'BEGIN { n = split(bank, l, "\n"); for (i = 1; i <= n; i++) { split(l[i], f, " "); b[f[1]] = f[2] } }
      NF { if ($3 > $2) printf " %s:refunded-%d>captured-%d", $1, $3, $2
        if ($4 != $3) printf " %s:refunds-%d-vs-payment-%d", $1, $4, $3
        if ((b[$1] + 0) != $3) printf " %s:bank-refunded-%d-vs-%d", $1, b[$1] + 0, $3 }' <<<"$rows")
  if [[ -z $bad ]]; then inv I5 pass "(refunds <= captures, agreeing with refunds table and bank)"
  else inv I5 fail "$bad"; fi
}

# I6 nothing stuck in transit: outboxes drained; dead-letter topics grew only by what was planted
dlt_baseline() { dlt_counts >"$STATE/dlt-before"; }
inv_I6() {
  local bad="" db n t c before planted
  for db in $OUTBOX_DBS; do
    n=$(sql "SELECT COUNT(*) FROM $db.outbox_events WHERE published_at IS NULL")
    [[ $n == 0 ]] || bad+=" $db:$n-unpublished"
  done
  while read -r t c; do
    [[ -z $t ]] && continue
    before=$(awk -v t="$t" '$1 == t {print $2}' "$STATE/dlt-before" 2>/dev/null)
    planted=$(awk -v t="$t" '$1 == t {print $2}' <<<"${PLANTED_DLT:-}")
    (( c - ${before:-0} == ${planted:-0} )) || bad+=" $t:+$(( c - ${before:-0} ))(planted-${planted:-0})"
  done < <(dlt_counts)
  if [[ -z $bad ]]; then inv I6 pass "(every outbox drained; no unplanned dead letters)"
  else inv I6 fail "$bad"; fi
}

# I7 reporting agrees with payments, and its own rebuild check finds no difference
inv_I7() {
  local rows bad v
  rows=$(sql "SELECT HEX(p.id), p.status, IFNULL(r.status, 'MISSING'), p.amount_captured, IFNULL(r.amount_captured, -1),
                     p.amount_refunded, IFNULL(r.amount_refunded, -1)
              FROM $PDB.payments p LEFT JOIN $RDB.payment_read_model r ON r.payment_id = p.id
              WHERE p.merchant_id IN ($MERS)")
  bad=$(awk -F'\t' 'NF && ($2 != $3 || $4 != $5 || $6 != $7) { printf " %s:%s/%s,%s/%s,%s/%s", $1, $2, $3, $4, $5, $6, $7 }' <<<"$rows")
  v=$(reporting_verify)
  [[ $v == *'"status":"ok"'* && $v == *'"differences":[]'* ]] || bad+=" verify:$(head -c 300 <<<"$v")"
  if [[ -z $bad ]]; then inv I7 pass "(read model = payments for $(grep -c . <<<"$rows") payments; rebuild verify: 0 differences)"
  else inv I7 fail "$bad"; fi
}

# I8 merchants were told: every captured payment of a merchant with an endpoint has a SUCCEEDED
# payment.captured delivery to it. Counted from payment_db, not from what the client saw: a payment
# whose answer was lost (F10) must still be notified. Acknowledged payments are also named one by one.
inv_I8() {
  local hexes bad="" n=0 h p captured told
  hexes=$(awk -v s="$SCENARIO" '$1 == s { print $2 }' "$STATE/endpoints" 2>/dev/null)
  if [[ -z $hexes ]]; then inv I8 pass "(n/a: no webhook endpoint in this scenario)"; return; fi
  for h in $hexes; do
    captured=$(sql "SELECT COUNT(*) FROM $PDB.payments WHERE merchant_id = UNHEX('$h') AND amount_captured > 0")
    told=$(sql "SELECT COUNT(DISTINCT e.object_id) FROM $NDB.webhook_events e JOIN $NDB.webhook_deliveries d ON d.event_id = e.id
                WHERE e.merchant_id = UNHEX('$h') AND e.type = 'payment.captured' AND d.status = 'SUCCEEDED'")
    n=$((n + captured))
    [[ $told == "$captured" ]] || bad+=" merchant $h: $told of $captured told;"
    while IFS=$'\t' read -r p; do
      [[ -z $p ]] && continue
      [[ $(sql "SELECT COUNT(*) FROM $NDB.webhook_events e JOIN $NDB.webhook_deliveries d ON d.event_id = e.id
                WHERE e.object_id = '$p' AND e.type = 'payment.captured' AND d.status = 'SUCCEEDED'") == 1 ]] \
        || bad+=" $p"
    done < <(awk -v s="$SCENARIO" '$3 == s { print $1 }' "$STATE/acked" | while read -r p; do
               [[ $(sql "SELECT COUNT(*) FROM $PDB.payments WHERE id = $(uuid "$p") AND merchant_id = UNHEX('$h') AND amount_captured > 0") == 1 ]] && echo "$p"
             done)
  done
  if [[ -z $bad ]]; then inv I8 pass "($n captured payments, each with one SUCCEEDED payment.captured delivery)"
  else inv I8 fail "no SUCCEEDED delivery:$bad"; fi
}

# I9 everything healthy again, without a manual restart
inv_I9() {
  local down; down=$(unhealthy)
  if [[ -z ${down// /} ]]; then inv I9 pass "(every service UP)"; else inv I9 fail "not UP: $down"; fi
}

# invariants -> quiesce, then I1..I9 for the current SCENARIO
invariants() {
  echo "-- invariants after $SCENARIO"
  scope "$SCENARIO"
  [[ -n $MERS ]] || { inv scope fail "no merchant recorded for $SCENARIO"; return 1; }
  local acked found errors_before errors_after
  acked=$(awk -v s="$SCENARIO" '$3 == s' "$STATE/acked" 2>/dev/null | grep -c .)
  found=$(sql "SELECT COUNT(*) FROM $PDB.payments WHERE merchant_id IN ($MERS)")
  # the scope must hold the scenario's payments, or every per-payment check would pass on nothing
  if [[ $acked -gt 0 && ${found:-0} -lt 1 ]]; then inv scope fail "$acked acknowledged payments, none in scope"; return 1; fi
  quiesce "${QUIESCE_S:-180}"
  errors_before=$(grep -c . "$OUT/sql-errors" 2>/dev/null); errors_before=${errors_before:-0}
  inv_I1; inv_I2; inv_I3; inv_I4; inv_I5; inv_I6; inv_I7; inv_I8; inv_I9
  errors_after=$(grep -c . "$OUT/sql-errors" 2>/dev/null); errors_after=${errors_after:-0}
  (( errors_after == errors_before )) || inv sql fail "queries failed while checking (see $OUT/sql-errors)"
}
