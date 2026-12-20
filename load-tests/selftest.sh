#!/usr/bin/env bash
# Phase 15 harness self-test (design T15-c): the harness must be able to say NO.
# A load harness that only ever reports green proves nothing (the Phase 14 pipefail lesson).
#
#   bash load-tests/selftest.sh            # offline checks + two runs on the real stack (~8 min)
#   bash load-tests/selftest.sh --offline  # only the offline checks (seconds, no stack)
#
# Offline: percentile arithmetic (nearest rank, histogram bucket deltas), and every verdict branch
# of report.sh on synthetic inputs with the data sources stubbed: PASS, MISSED, FAIL (errors),
# FAIL (invariant), INVALID (dropped iterations), INVALID (saturated k6).
# On the stack: a starved VU pool must make the run INVALID; an acknowledgement for a payment that
# does not exist must make I3 fail and the run FAIL.
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"; ROOT="$(cd "$HERE/.." && pwd)"
RUN="selftest-$(date -u +%Y%m%dT%H%M%SZ)"; OUT="$ROOT/var/load-report/$RUN"
source "$ROOT/scripts/e2e/full/lib.sh"
source "$HERE/lib.sh"
source "$HERE/report.sh"
SCENARIO=selftest; CHECKS=0; FAILS=0; touch "$OUT/results.txt"
echo "Phase 15 harness self-test $RUN"

echo "-- percentile arithmetic"
check '[[ $(printf "%s\n" 5 1 3 2 4 | pcts) == "5 3 5 5 5" ]]' "nearest-rank percentiles of 1..5" "$(printf '%s\n' 5 1 3 2 4 | pcts)"
check '[[ $(printf "" | pcts) == "0 - - - -" ]]' "no samples is \"no data\", not 0 ms"
H="$STATE/h"; mkdir -p "$H"
printf '%s\n' 'x_seconds_bucket{uri="/a",status="201",le="0.1"} 10' 'x_seconds_bucket{uri="/a",status="201",le="0.2"} 10' \
  'x_seconds_bucket{uri="/a",status="201",le="0.5"} 10' 'x_seconds_bucket{uri="/a",status="201",le="+Inf"} 10' >"$H/start"
printf '%s\n' 'x_seconds_bucket{uri="/a",status="201",le="0.1"} 40' 'x_seconds_bucket{uri="/a",status="201",le="0.2"} 70' \
  'x_seconds_bucket{uri="/a",status="201",le="0.5"} 75' 'x_seconds_bucket{uri="/a",status="201",le="+Inf"} 75' \
  'x_seconds_bucket{uri="/a",status="409",le="0.1"} 20' 'x_seconds_bucket{uri="/a",status="409",le="0.2"} 30' \
  'x_seconds_bucket{uri="/a",status="409",le="0.5"} 35' 'x_seconds_bucket{uri="/a",status="409",le="+Inf"} 35' \
  'x_seconds_bucket{uri="/b",status="201",le="0.1"} 999' 'x_seconds_bucket{uri="/b",status="201",le="+Inf"} 999' \
  'x_seconds_count{uri="/a",status="201"} 75' 'x_seconds_count{uri="/a",status="409"} 35' >"$H/end"
# window deltas for uri /a, both statuses: 50 in (0, 0.1], 40 in (0.1, 0.2], 10 in (0.2, 0.5]
got="$(for q in 0.5 0.9 0.95 0.99; do hist_pct "$H/start" "$H/end" x_seconds "$q" 'uri="/a"'; done | paste -sd' ')"
check '[[ $got == "100.0 200.0 350.0 470.0" ]]' "histogram percentiles from bucket deltas, summed over series, interpolated" "$got"
check '[[ $(hist_pct "$H/start" "$H/start" x_seconds 0.5 uri=\"/a\") == - ]]' "no requests in the window is \"-\", not 0 ms"

echo "-- verdicts (report.sh on synthetic inputs)"
# stubs for the data sources (the real ones read MySQL and the scrapes)
pipe_terminal() { echo "100 800 1500 2000 2500"; }
pipe_ledger() { echo "100 90 140 180 200"; }; pipe_readmodel() { echo "300 85 140 160 170"; }
pipe_webhook() { echo "120 100 150 170 190"; }; outcomes() { :; }; environment() { :; }; window_s() { echo 600; }
PROFILE=t1; K6_ENV=(SHAPE=constant); T0=t0; T1=t1; K6_CPUS=1
verdict_case() { # NAME EXPECTED CREATE_P99 FAILED_RATE DROPPED K6_CPU INVARIANT_FAIL [MYSQL_MEM_PCT MYSQL_FAULTS_IN_WINDOW]
  local base="$STATE/v-$1"; mkdir -p "$base"; local saved_out=$OUT; OUT=$base; SCENARIO="LOAD-t1"
  { printf 'http_req_duration{phase:measure,name:create}\tp(99)\t%s\n' "$3"
    printf 'http_req_duration{phase:measure,name:get}\tp(99)\t40\n'
    printf 'http_req_failed{phase:measure}\trate\t%s\n' "$4"
    [[ $5 != 0 ]] && printf 'dropped_iterations\tcount\t%s\n' "$5"; } >"$OUT/k6-metrics.tsv"
  echo "time,host_cpu" >"$OUT/samples.csv"; echo "10:00:00,50" >>"$OUT/samples.csv"
  { echo "time,container,cpu_pct,mem,mem_pct"; echo "10:00:00,paystream-k6-$RUN,$6,10MiB,1"
    echo "10:00:00,paystream-mysql,40,600MiB,${8:-60}"; } >"$OUT/docker-stats.csv"
  printf 'paystream-mysql 500\npaystream-kafka-1 9000\n' >"$OUT/faults-start.txt"
  printf 'paystream-mysql %s\npaystream-kafka-1 9010\n' $((500 + ${9:-0})) >"$OUT/faults-end.txt"
  touch "$OUT/gw-start.prom" "$OUT/gw-end.prom" "$OUT/pay-start.prom" "$OUT/pay-end.prom"
  : >"$OUT/results.txt"; [[ $7 == 1 ]] && echo "INV|LOAD-t1|I3|fail| pay_x:missing" >>"$OUT/results.txt"
  write_load_report >/dev/null
  local v=$VERDICT want=$2; OUT=$saved_out; SCENARIO=selftest
  check '[[ $v == "$want" ]]' "$1 -> $2" "got $v"
}
verdict_case "all targets met"                         PASS    120 0     0 20 0
verdict_case "create p99 450 ms (target 300)"          MISSED  450 0     0 20 0
verdict_case "2 % of requests failed"                  FAIL    120 0.02  0 20 0
verdict_case "an invariant failed"                     FAIL    120 0     0 20 1
verdict_case "k6 dropped 3 iterations"                 INVALID 120 0     3 20 0
verdict_case "k6 at 95 % of its CPU"                   INVALID 120 0     0 95 0
verdict_case "dropped iterations outrank a failure"    INVALID 450 0.5   3 20 1
verdict_case "MySQL thrashing (300 major faults/s)"    INVALID 120 0     0 20 0 99 180000
verdict_case "MySQL near its limit, not faulting"      PASS    120 0     0 20 0 99 600

if [[ ${1:-} != --offline ]]; then
  echo "-- on the stack: a starved VU pool must make the run INVALID"
  KEEP_STACK=1 LOAD_MERCHANTS=5 MAX_VUS=1 LOAD_RATE=5 LOAD_WARMUP=10s LOAD_DURATION=30s RUN="$RUN-starved" \
    bash "$HERE/run.sh" smoke >"$OUT/starved.log" 2>&1; rc=$?
  check '[[ $rc == 1 ]] && grep -q "^verdict: INVALID (k6 dropped" "$OUT/starved.log"' "1 VU for 5 payments/s: INVALID, exit 1" "exit $rc: $(grep '^verdict' "$OUT/starved.log")"
  echo "-- on the stack: an acknowledged payment that does not exist must fail I3"
  PLANT_LOST_ACK=1 LOAD_MERCHANTS=5 LOAD_WARMUP=10s LOAD_DURATION=30s RUN="$RUN-lost" \
    bash "$HERE/run.sh" smoke --reuse >"$OUT/lost.log" 2>&1; rc=$?
  check '[[ $rc == 1 ]] && grep -q "BAD .*I3.*pay_00000000000000000000000000:missing" "$OUT/lost.log" && grep -q "^verdict: FAIL" "$OUT/lost.log"' \
    "a lost acknowledgement: I3 names it, FAIL, exit 1" "exit $rc: $(grep '^verdict' "$OUT/lost.log")"
  # stop the stack the first run kept
  STATE_KEEP="$STATE"; mkdir -p "$STATE/pids"; cp "$ROOT"/var/load-report/stack-pids/* "$STATE/pids/" 2>/dev/null
  source "$ROOT/scripts/e2e/full/stack.sh"; stack_down; rm -rf "$ROOT/var/load-report/stack-pids" "$ROOT/var/load-report/stack-files-dir"
fi

echo
if [[ $FAILS == 0 ]]; then echo "Load harness self-test: $CHECKS/$CHECKS as expected"; exit 0
else echo "Load harness self-test: $FAILS of $CHECKS NOT as expected"; exit 1; fi
