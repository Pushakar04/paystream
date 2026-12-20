#!/usr/bin/env bash
# Phase 14: the failure scenarios F1..F12 of blueprint §2.4 against the WHOLE stack, each followed
# by the global invariants I1..I9 (docs/phases/phase-14-failure-testing.md).
#
#   bash scripts/e2e/full/run.sh            # every scenario in scenarios/
#   bash scripts/e2e/full/run.sh F3 F10     # selected ones, in the order given
#
# Prerequisites:
#   make up-lite (or make up); on an older MySQL volume: make db-grants
#   ./mvnw -B -DskipTests package          (every service jar built from this branch)
#   nothing else running on the services' ports: the suite starts its own stack (stack.sh)
#   bash, curl, awk, sed, java 21, docker (Linux, macOS, or Git Bash on Windows)
#
# The suite STOPS containers on purpose (Kafka in F4, Redis in F9, MySQL in F10) and restarts
# services; whatever a scenario broke is restored when it ends, even after a failed check, and
# every container and process the suite touched is restored or stopped on exit.
#
# Output: var/e2e-report/<run>/report.md and report.json (environment, commit, each scenario's
# checks, invariants and duration), plus every service's log under logs/. Exit 0 only if every
# check and every invariant passed.
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
source "$HERE/lib.sh"
source "$HERE/stack.sh"
source "$HERE/invariants.sh"
source "$HERE/report.sh"

finish() {
  local rc=$?
  trap '' INT TERM                    # a second Ctrl-C must not leave half the stack running
  SCENARIO=teardown
  restore_containers
  stack_down
  write_report
  echo; echo "report: $OUT/report.md"
  exit $(( rc != 0 || TOTAL_FAILS > 0 ))
}
TOTAL_FAILS=0
: >"$OUT/scenarios.txt"; touch "$OUT/results.txt"
trap finish EXIT
trap 'echo; echo "interrupted"; exit 130' INT TERM

ALL=$(ls "$HERE"/scenarios/f[0-9][0-9]-*.sh | sed -E 's#.*/f0?([0-9]+)-.*#F\1#')
WANTED=${*:-$ALL}
echo "Phase 14 full-stack suite, run $RUN"
echo "scenarios: $(echo $WANTED)"
echo "-- stack"
stack_preflight || exit 1
echo "$(date -u +%FT%TZ)" >"$STATE/started"
stack_up || exit 1

for id in $WANTED; do
  n=${id#F}; file=$(ls "$HERE"/scenarios/f$(printf '%02d' "$n")-*.sh 2>/dev/null | head -1)
  [[ -n $file ]] || { SCENARIO=$id; fail "no such scenario: $id"; TOTAL_FAILS=$((TOTAL_FAILS + 1)); continue; }
  SCENARIO=$id; CHECKS=0; FAILS=0; PLANTED_DLT=""
  source "$file"
  echo; echo "== $id: $TITLE"
  start=$(date +%s)
  dlt_baseline
  "scenario_f$n"
  restore_containers                    # whatever the scenario broke, before judging the system
  invariants
  repair=$(health_report)               # I9 has judged; now make the next scenario start healthy
  for s in $repair; do [[ $s == receiver ]] && restart_receiver || restart_svc "$s"; note "(restarted $s for the next scenario)"; done
  echo "$id|$TITLE|$CHECKS|$FAILS|$(( $(date +%s) - start ))" >>"$OUT/scenarios.txt"
  TOTAL_FAILS=$((TOTAL_FAILS + FAILS))
  if [[ $FAILS == 0 ]]; then printf '  \033[32m%s passed\033[0m (%d s)\n' "$id" "$(( $(date +%s) - start ))"
  else printf '  \033[31m%s: %d failure(s)\033[0m\n' "$id" "$FAILS"; fi
done
