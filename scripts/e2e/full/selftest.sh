#!/usr/bin/env bash
# Phase 14, test T14-b: every global invariant must be SEEN FAILING, or its PASS means nothing (the
# same lesson as the OSV self-check in Phase 13).
#
# Builds throwaway schemas e2e_selftest_* holding only the columns the invariants read (no product
# constraints, so a violation can be planted), fills them with a clean, consistent dataset (all nine
# invariants must pass), then plants one violation at a time and expects that invariant to FAIL and
# name the offender. The product databases are never written. Needs only the MySQL container.
#   bash scripts/e2e/full/selftest.sh
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
export RUN="selftest-$(date -u +%Y%m%dT%H%M%SZ)"
source "$HERE/lib.sh"
source "$HERE/stack.sh"
source "$HERE/invariants.sh"
SCENARIO=selftest
ST="e2e_selftest"
PDB=${ST}_payment; LDB=${ST}_ledger; NDB=${ST}_notification; RDB=${ST}_reporting; OUTBOX_DBS=${ST}_payment
trap 'sql "DROP DATABASE IF EXISTS ${ST}_payment; DROP DATABASE IF EXISTS ${ST}_ledger; DROP DATABASE IF EXISTS ${ST}_notification; DROP DATABASE IF EXISTS ${ST}_reporting"' EXIT

container_running "$MYSQL" || { echo "MySQL container $MYSQL is not running (make up-lite)"; exit 1; }

# -- synthetic ids (valid Crockford base32) and a merchant
MER_HEX=$(hexid mer_0000000000000000000000000M)
P1=pay_00000000000000000000000001; P2=pay_00000000000000000000000002; P3=pay_00000000000000000000000003
H1=$(hexid $P1); H2=$(hexid $P2)
echo "selftest mer_0000000000000000000000000M $MER_HEX selftest@example.com" >"$STATE/merchants"
echo "selftest $MER_HEX whe_selftest" >"$STATE/endpoints"

# -- the sources the invariants read, faked here
ACTIVITY="$STATE/activity.csv"; METRICS="$STATE/metrics"; VERIFY="$STATE/verify"; DOWN="$STATE/down"; DLT="$STATE/dlt"
activity_lines() { cat "$ACTIVITY"; }
ledger_metrics() { cat "$METRICS"; }
reporting_verify() { cat "$VERIFY"; }
unhealthy() { cat "$DOWN"; }
dlt_counts() { cat "$DLT"; }

clean() {
  sql "DROP DATABASE IF EXISTS ${ST}_payment; DROP DATABASE IF EXISTS ${ST}_ledger;
       DROP DATABASE IF EXISTS ${ST}_notification; DROP DATABASE IF EXISTS ${ST}_reporting;
       CREATE DATABASE ${ST}_payment; CREATE DATABASE ${ST}_ledger; CREATE DATABASE ${ST}_notification; CREATE DATABASE ${ST}_reporting;
       CREATE TABLE ${ST}_payment.payments (id BINARY(16), merchant_id BINARY(16), status VARCHAR(32),
         amount_authorized BIGINT, amount_captured BIGINT, amount_refunded BIGINT);
       CREATE TABLE ${ST}_payment.refunds (payment_id BINARY(16), merchant_id BINARY(16), amount BIGINT, status VARCHAR(16));
       CREATE TABLE ${ST}_payment.outbox_events (id INT, published_at DATETIME(6));
       CREATE TABLE ${ST}_ledger.accounts (id INT, account_type VARCHAR(32));
       CREATE TABLE ${ST}_ledger.journal_entries (id INT, entry_type VARCHAR(32), reference_id BINARY(16));
       CREATE TABLE ${ST}_ledger.ledger_lines (journal_entry_id INT, account_id INT, direction VARCHAR(6), amount BIGINT);
       CREATE TABLE ${ST}_notification.webhook_events (id INT, merchant_id BINARY(16), type VARCHAR(64), object_id VARCHAR(40));
       CREATE TABLE ${ST}_notification.webhook_deliveries (event_id INT, status VARCHAR(16));
       CREATE TABLE ${ST}_reporting.payment_read_model (payment_id BINARY(16), status VARCHAR(32), amount_captured BIGINT, amount_refunded BIGINT);
       INSERT INTO ${ST}_payment.payments VALUES
         (UNHEX('$H1'), UNHEX('$MER_HEX'), 'CAPTURED', 1000, 1000, 0),
         (UNHEX('$H2'), UNHEX('$MER_HEX'), 'PARTIALLY_REFUNDED', 1000, 1000, 300);
       INSERT INTO ${ST}_payment.refunds VALUES (UNHEX('$H2'), UNHEX('$MER_HEX'), 300, 'SUCCEEDED');
       INSERT INTO ${ST}_payment.outbox_events VALUES (1, NOW(6));
       INSERT INTO ${ST}_ledger.accounts VALUES (1, 'ACQUIRER_RECEIVABLE'), (2, 'MERCHANT_PAYABLE'), (3, 'FEE_REVENUE');
       INSERT INTO ${ST}_ledger.journal_entries VALUES (1, 'PAYMENT_CAPTURE', UNHEX('$H1')), (2, 'PAYMENT_CAPTURE', UNHEX('$H2')), (3, 'PAYMENT_REFUND', UNHEX('$H2'));
       INSERT INTO ${ST}_ledger.ledger_lines VALUES (1, 1, 'DEBIT', 1000), (1, 2, 'CREDIT', 980), (1, 3, 'CREDIT', 20),
         (2, 1, 'DEBIT', 1000), (2, 2, 'CREDIT', 980), (2, 3, 'CREDIT', 20), (3, 2, 'DEBIT', 300), (3, 1, 'CREDIT', 300);
       INSERT INTO ${ST}_notification.webhook_events VALUES (1, UNHEX('$MER_HEX'), 'payment.captured', '$P1'), (2, UNHEX('$MER_HEX'), 'payment.captured', '$P2');
       INSERT INTO ${ST}_notification.webhook_deliveries VALUES (1, 'SUCCEEDED'), (2, 'SUCCEEDED');
       INSERT INTO ${ST}_reporting.payment_read_model VALUES (UNHEX('$H1'), 'CAPTURED', 1000, 0), (UNHEX('$H2'), 'PARTIALLY_REFUNDED', 1000, 300)"
  cat >"$ACTIVITY" <<EOF
$P1:authorize:1,authorize,APPROVED,1000,INR,acq_1,2026-12-20T00:00:00Z,A1,visa,4242,,,h1
$P1:capture:1,capture,SUCCEEDED,1000,INR,acq_2,2026-12-20T00:00:01Z,,,,,$P1:authorize:1,h2
$P2:authorize:1,authorize,APPROVED,1000,INR,acq_3,2026-12-20T00:00:00Z,A2,visa,4242,,,h3
$P2:capture:1,capture,SUCCEEDED,1000,INR,acq_4,2026-12-20T00:00:01Z,,,,,$P2:authorize:1,h4
$P2:refund:1,refund,SUCCEEDED,300,INR,acq_5,2026-12-20T00:00:02Z,,,,,$P2:capture:1,h5
EOF
  printf '%s\n' 'paystream_ledger_unbalanced_entries{application="ledger-service"} 0.0' \
    'paystream_ledger_trial_balance_mismatches{application="ledger-service"} 0.0' \
    'paystream_ledger_balance_drift_accounts{application="ledger-service"} 0.0' >"$METRICS"
  echo '{"action":"verify","status":"ok","differences":[]}' >"$VERIFY"
  : >"$DOWN"
  echo "paystream.payment.events.v1.ledger-service.dlt 4" >"$DLT"; cp "$DLT" "$STATE/dlt-before"
  printf '%s\n' "$P1 CAPTURED selftest" "$P2 TERMINAL selftest" >"$STATE/acked"
  PLANTED_DLT=""
}
scope selftest

last() { grep "^INV|selftest|$1|" "$OUT/results.txt" | tail -1 | cut -d'|' -f4-; }
# expect INV pass|fail [OFFENDER] DESCRIPTION
expect() {
  local name=$1 want=$2 who=$3 what=$4 got
  "inv_$name" >/dev/null
  got=$(last "$name")
  if [[ ${got%%|*} == "$want" && ( -z $who || $got == *"$who"* ) ]]; then
    pass "$name $want on: $what"
  else
    fail "$name should $want on: $what (got: $got)"
  fi
}

echo "-- a clean, consistent dataset: all nine invariants pass"
clean
for n in I1 I2 I3 I4 I5 I6 I7 I8 I9; do expect $n pass "" "clean data"; done

echo "-- each planted violation is caught and named"
clean; echo "$P1:capture:2,capture,SUCCEEDED,1000,INR,acq_9,2026-12-20T00:00:05Z,,,,,$P1:authorize:1,h9" >>"$ACTIVITY"
expect I1 fail "$H1:2-captures-at-bank" "a second successful capture at the bank"
clean; sql "UPDATE $PDB.payments SET amount_captured = 900 WHERE id = UNHEX('$H1')"
expect I1 fail "$H1:bank-captured-1000-vs-payment-900" "payment_db says 900, the bank captured 1000"
clean; sql "UPDATE $PDB.payments SET amount_captured = 1200 WHERE id = UNHEX('$H1')"; sed -i "s/^$P1:capture:1,capture,SUCCEEDED,1000/$P1:capture:1,capture,SUCCEEDED,1200/" "$ACTIVITY"
expect I1 fail "$H1:captured-1200>authorized-1000" "captured more than authorized"
clean; echo "$P1:authorize:2,authorize,APPROVED,1000,INR,acq_8,2026-12-20T00:00:05Z,A3,visa,4242,,,h8" >>"$ACTIVITY"
expect I1 fail "$H1:2-authorizations-at-bank" "a second authorization at the bank"

clean; sed -i 's/unbalanced_entries{application="ledger-service"} 0.0/unbalanced_entries{application="ledger-service"} 1.0/' "$METRICS"
expect I2 fail "paystream_ledger_unbalanced_entries:1.0" "one unbalanced journal entry"
clean; grep -v drift "$METRICS" >"$METRICS.tmp" && mv "$METRICS.tmp" "$METRICS"
expect I2 fail "balance_drift_accounts:missing" "a gauge missing (must not read as 0)"

clean; echo "$P3 CAPTURED selftest" >>"$STATE/acked"
expect I3 fail "$P3:missing" "an acknowledged payment that does not exist"
clean; sql "UPDATE $PDB.payments SET status = 'CAPTURE_PENDING' WHERE id = UNHEX('$H1')"
expect I3 fail "$P1:CAPTURE_PENDING" "an acknowledged payment stuck between states"

clean; sql "INSERT INTO $LDB.journal_entries VALUES (9, 'PAYMENT_CAPTURE', UNHEX('$H1')); INSERT INTO $LDB.ledger_lines VALUES (9, 1, 'DEBIT', 1000)"
expect I4 fail "$H1:2-capture-entries" "a capture booked twice"
clean; sql "DELETE FROM $LDB.journal_entries WHERE id = 2"
expect I4 fail "$H2:0-capture-entries" "a capture never booked"
clean; sql "DELETE FROM $LDB.journal_entries WHERE id = 3"
expect I4 fail "$H2:refund-booked-0-vs-refunded-300" "a refund never booked"

clean; sql "UPDATE $PDB.payments SET amount_refunded = 1300 WHERE id = UNHEX('$H2'); UPDATE $PDB.refunds SET amount = 1300"; sed -i "s/^$P2:refund:1,refund,SUCCEEDED,300/$P2:refund:1,refund,SUCCEEDED,1300/" "$ACTIVITY"
expect I5 fail "$H2:refunded-1300>captured-1000" "refunded more than captured"
clean; sql "UPDATE $PDB.refunds SET amount = 200"
expect I5 fail "$H2:refunds-200-vs-payment-300" "refunds table and payment disagree"
clean; sed -i "/^$P2:refund:1/d" "$ACTIVITY"
expect I5 fail "$H2:bank-refunded-0-vs-300" "a refund the bank never made"

clean; sql "INSERT INTO $PDB.outbox_events VALUES (2, NULL)"
expect I6 fail "${ST}_payment:1-unpublished" "an event left in the outbox"
clean; echo "paystream.payment.events.v1.ledger-service.dlt 5" >"$DLT"
expect I6 fail "ledger-service.dlt:+1(planted-0)" "an unplanned dead letter"
clean; echo "paystream.payment.events.v1.ledger-service.dlt 5" >"$DLT"; PLANTED_DLT="paystream.payment.events.v1.ledger-service.dlt 1"
expect I6 pass "" "a dead letter the scenario planted on purpose"

clean; sql "UPDATE $RDB.payment_read_model SET status = 'CAPTURED' WHERE payment_id = UNHEX('$H2')"
expect I7 fail "$H2:PARTIALLY_REFUNDED/CAPTURED" "the read model shows another status"
clean; sql "DELETE FROM $RDB.payment_read_model WHERE payment_id = UNHEX('$H1')"
expect I7 fail "$H1:CAPTURED/MISSING" "a payment missing from the read model"
clean; echo '{"action":"verify","status":"ok","differences":[{"table":"payment_read_model"}]}' >"$VERIFY"
expect I7 fail "verify:" "the rebuild check finds a difference"

clean; sql "UPDATE $NDB.webhook_deliveries SET status = 'DEAD' WHERE event_id = 2"
expect I8 fail "$P2" "a captured payment whose webhook went DEAD"
clean; sql "INSERT INTO $PDB.payments VALUES (UNHEX('$(hexid $P3)'), UNHEX('$MER_HEX'), 'CAPTURED', 1000, 1000, 0)"
expect I8 fail "2 of 3 told" "a captured payment nobody acknowledged (answer lost) and nobody was told about"

clean; echo "ledger " >"$DOWN"
expect I9 fail "ledger" "a service still down"

# the id helpers the scenarios use to read rows back as public ids
RT=$(pubid pay "$(hexid pay_01MA8XA0WSEK9VWZ2CSDARD46M)")
check '[[ $RT == pay_01MA8XA0WSEK9VWZ2CSDARD46M && $(pubid whd 0123456789ABCDEF0123456789ABCDEF) == whd_* ]]' \
  "pubid is hexid's inverse (round trip of a real payment id)" "$RT"
RT=$(hexid "$(pubid whd 3FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF)")
check '[[ $RT == 3FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF ]]' "  and the reverse round trip, high bits included" "$RT"
RT=$(printf '%s x\n' pay_01MA8XA0WSEK9VWZ2CSDARD46M "$(pubid whd 3FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF)" | hexids | cut -d' ' -f1 | paste -sd' ')
check '[[ $RT == "$(hexid pay_01MA8XA0WSEK9VWZ2CSDARD46M) 3FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF" ]]' \
  "hexids (the invariants' awk decoder) agrees with hexid" "$RT"

check '[[ ! -s $OUT/sql-errors ]]' "no query failed during the self-test" "$(head -2 "$OUT/sql-errors" 2>/dev/null)"

echo
TOTAL=$(grep -c "^PASS|selftest\|^FAIL|selftest" "$OUT/results.txt"); BAD=$(grep -c "^FAIL|selftest" "$OUT/results.txt")
if [[ $BAD == 0 ]]; then echo "Invariant self-test: $TOTAL/$TOTAL as expected (each invariant passed on clean data and failed on its violations)"
else echo "Invariant self-test: $BAD of $TOTAL NOT as expected"; fi
exit $(( BAD > 0 ))
