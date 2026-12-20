#!/usr/bin/env bash
# Phase 15: one load profile end to end (docs/phases/phase-15-performance.md §2.8, §5).
#
#   bash load-tests/run.sh smoke | t1 | t2 | step | spike | noisy | soak     [--reuse]
#
# Starts the full stack in LOAD MODE (Phase 14's stack.sh: the jars, profile "local", Compose; the
# configured timers, production-style JVM flags), registers merchants, runs k6 (open model, capped
# at K6_CPUS CPU), samples resources, waits until the system is quiet, runs the Phase 14 invariants
# I1-I9 over everything the load created, and writes var/load-report/<run>/report.md.
#
# --reuse: the stack is already running (a previous run with KEEP_STACK=1); it is left running.
#
# Prerequisites: as scripts/e2e/full/run.sh (Compose up, jars built), plus docker for k6.
# Exit: 0 every NFR met and correct; 2 correct but an NFR missed (a finding, recorded);
#       1 FAIL (an invariant, errors >= 1 %) or INVALID (the load was not offered: dropped
#       iterations, or k6 itself saturated). Thresholds are never relaxed to turn a run green.
set -uo pipefail
PROFILE="${1:-}"; REUSE=0; [[ ${2:-} == --reuse ]] && REUSE=1
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
RUN="${RUN:-$(date -u +%Y%m%dT%H%M%SZ)-$PROFILE}"
OUT="${OUT:-$ROOT/var/load-report/$RUN}"
export STACK_MODE=load
export VERIFY_TIMEOUT_S="${VERIFY_TIMEOUT_S:-1800}"   # I7's rebuild check replays every event so far
# P15-5: full tiered JIT (C2), G1, fixed heaps. Not the E2E suite's -XX:TieredStopAtLevel=1, which
# switches the optimizing compiler off and would benchmark a different program.
export E2E_JVM_OPTS="${LOAD_JVM_OPTS:--Xms512m -Xmx512m -XX:+UseG1GC}"
source "$ROOT/scripts/e2e/full/lib.sh"
source "$ROOT/scripts/e2e/full/stack.sh"
source "$ROOT/scripts/e2e/full/invariants.sh"
source "$HERE/lib.sh"

# -- profiles (§2.8): shape and k6 environment
case $PROFILE in
  smoke) K6_ENV=(SHAPE=constant RATE=1 WARMUP=30s DURATION=1m) ;;
  t1)    K6_ENV=(SHAPE=constant RATE=7 WARMUP=2m DURATION=10m) ;;
  t2)    K6_ENV=(SHAPE=constant RATE=67 WARMUP=2m DURATION=10m) ;;
  step)  K6_ENV=(SHAPE=step STEP_START="${STEP_START:-10}" STEP_ADD="${STEP_ADD:-10}" STEP_EVERY="${STEP_EVERY:-2m}" STEP_MAX="${STEP_MAX:-200}") ;;
  spike) K6_ENV=(SHAPE=spike RATE=7 SPIKE_FACTOR=10 SPIKE_FOR=60s) ;;
  noisy) K6_ENV=(SHAPE=noisy RATE=7 HOT_RATE=250 WARMUP=2m DURATION=5m) ;;
  soak)  [[ -n ${SOAK_RATE:-} ]] || { echo "soak needs SOAK_RATE (70 % of the knee from a step run)"; exit 1; }
         K6_ENV=(SHAPE=constant RATE="$SOAK_RATE" WARMUP=2m DURATION="${SOAK_FOR:-60m}") ;;
  *) echo "usage: $0 smoke|t1|t2|step|spike|noisy|soak [--reuse]"; exit 1 ;;
esac
# k6set KEY=VALUE: sets a k6 variable, replacing the profile's value (selftest and ad-hoc runs)
k6set() { local k=${1%%=*} e out=(); for e in "${K6_ENV[@]}"; do [[ ${e%%=*} == "$k" ]] || out+=("$e"); done; K6_ENV=("${out[@]}" "$1"); }
[[ -n ${LOAD_RATE:-} ]] && k6set RATE="$LOAD_RATE"
[[ -n ${LOAD_DURATION:-} ]] && k6set DURATION="$LOAD_DURATION"
[[ -n ${LOAD_WARMUP:-} ]] && k6set WARMUP="$LOAD_WARMUP"
[[ -n ${MAX_VUS:-} ]] && k6set MAX_VUS="$MAX_VUS"                 # selftest only: a starved VU pool
SCENARIO="LOAD-$PROFILE"
touch "$OUT/results.txt"

finish() {
  local rc=$?
  trap '' INT TERM
  rm -f "$STATE/sampling"
  docker rm -f "paystream-k6-$RUN" >/dev/null 2>&1
  if [[ $REUSE == 0 && ${KEEP_STACK:-0} != 1 ]]; then stack_down; fi
  [[ -s $OUT/report.md ]] && { echo; echo "report: $OUT/report.md"; }
  exit "${EXIT_CODE:-$(( rc == 0 ? 1 : rc ))}"
}
trap finish EXIT
trap 'echo; echo "interrupted"; exit 130' INT TERM

echo "Phase 15 load run $RUN: profile $PROFILE (${K6_ENV[*]})"
echo "-- stack (load mode)"
if [[ $REUSE == 1 ]]; then
  down=$(health_report); [[ -z ${down// /} ]] || { echo "--reuse, but not UP: $down"; exit 1; }
  cp "$ROOT"/var/load-report/stack-pids/* "$STATE/pids/" 2>/dev/null
  FILES_DIR=$(cat "$ROOT/var/load-report/stack-files-dir")      # the bank's files are where it was started
else
  stack_preflight || exit 1
  stack_up || exit 1
  [[ ${KEEP_STACK:-0} == 1 ]] && echo "$FILES_DIR" >"$ROOT/var/load-report/stack-files-dir"
fi
echo "-- merchants"
load_merchants || exit 1
# a kept or reused stack: remember every pid, the receiver's included (it was just restarted with
# this run's endpoint secrets), so the next --reuse run can restart it and stop it
save_pids() { rm -rf "$ROOT/var/load-report/stack-pids"; cp -r "$STATE/pids" "$ROOT/var/load-report/stack-pids"; }
[[ ${KEEP_STACK:-0} == 1 || $REUSE == 1 ]] && save_pids
dlt_baseline

echo "-- load"
touch "$STATE/sampling"; sampler & SAMPLER_PIDS=($!); docker_sampler & SAMPLER_PIDS+=($!); lag_sampler & SAMPLER_PIDS+=($!)
WARM=$(printf '%s\n' "${K6_ENV[@]}" | awk -F= '$1 == "WARMUP" { w = $2 } END { print w }')
K6_ARGS=(run --quiet --no-usage-report --tag "testid=$RUN")
# the Grafana load dashboard (P15-8): k6 remote-writes to the Compose Prometheus when it accepts it
if [[ ${LOAD_PROM:-1} == 1 && $(curl -s -o /dev/null -m 2 -X POST -w '%{http_code}' "${PROM_URL:-http://localhost:9090}/api/v1/write") =~ ^(204|400)$ ]]; then
  K6_ARGS+=(-o experimental-prometheus-rw)
  K6_ENV+=("K6_PROMETHEUS_RW_SERVER_URL=${PROM_URL:-http://localhost:9090}/api/v1/write" "K6_PROMETHEUS_RW_TREND_STATS=p(50),p(95),p(99),max")
fi
k6_env=(); for e in "${K6_ENV[@]}" "BASE_URL=$GW" "MERCHANTS_FILE=/state/keys" "RUN=$RUN"; do k6_env+=(-e "$e"); done
# k6 runs as this user so it can write its summary into the report directory
docker run --rm --name "paystream-k6-$RUN" --network host --cpus "$K6_CPUS" --user "$(id -u):$(id -g)" \
  -v "$HERE/k6:/scripts:ro" -v "$STATE:/state:ro" -v "$OUT:/out" "${k6_env[@]}" \
  "$K6_IMAGE" "${K6_ARGS[@]}" /scripts/paystream.js >"$OUT/k6.log" 2>&1 &
K6_PID=$!
# the measured window starts when warm-up ends (constant shapes) or with the run (step, spike)
case $WARM in *s) sleep "${WARM%s}" ;; *m) sleep $(( ${WARM%m} * 60 )) ;; esac
DATA_AT_START=$(sql "SET SESSION information_schema_stats_expiry = 0; SELECT CONCAT(COUNT(*), ' payments, ', (SELECT ROUND(SUM(data_length + index_length) / 1048576) FROM information_schema.tables WHERE table_schema LIKE '%\\_db'), ' MB in all service schemas') FROM payment_db.payments")
fault_snapshot "$OUT/faults-start.txt"; T0=$(db_now); scrape "$GATEWAY_MGMT" >"$OUT/gw-start.prom"; scrape "$PAYMENT_URL" >"$OUT/pay-start.prom"
note "measured window from $T0 (UTC, database clock)"
wait "$K6_PID"; K6_RC=$?
T1=$(db_now); fault_snapshot "$OUT/faults-end.txt"; scrape "$GATEWAY_MGMT" >"$OUT/gw-end.prom"; scrape "$PAYMENT_URL" >"$OUT/pay-end.prom"
rm -f "$STATE/sampling"; wait "${SAMPLER_PIDS[@]}" 2>/dev/null   # not a bare wait: it would wait for the service JVMs too
note "measured window to $T1; k6 exit $K6_RC"
grep -o 'ACK pay_[0-9A-Za-z]*' "$OUT/k6.log" | awk -v s="$SCENARIO" '{ print $2, "TERMINAL", s }' >>"$STATE/acked"
# self-test hook (load-tests/selftest.sh, T15-c): an acknowledgement for a payment that does not
# exist, so I3 must report it lost. Never set in a real run.
[[ ${PLANT_LOST_ACK:-0} == 1 ]] && echo "pay_00000000000000000000000000 TERMINAL $SCENARIO" >>"$STATE/acked"
note "$(grep -c . "$STATE/acked") payments acknowledged"

echo "-- correctness (Phase 14 invariants over everything the load created)"
QUIESCE_S="${QUIESCE_S:-900}" invariants

echo "-- results"
source "$HERE/report.sh"
write_load_report
EXIT_CODE=$VERDICT_RC
