#!/usr/bin/env bash
# The run's evidence (design P14-5): report.md for people, report.json for CI, both written from
# $OUT/results.txt and $OUT/scenarios.txt. Sourced by run.sh.

env_line() {
  local os cpus mem docker java commit dirty
  os="$(uname -s) $(uname -r)"
  cpus=$(nproc 2>/dev/null || getconf _NPROCESSORS_ONLN 2>/dev/null || echo "?")
  mem=$(awk '/MemTotal/ { printf "%.1f", $2 / 1048576 }' /proc/meminfo 2>/dev/null || echo "?")
  docker=$(docker version --format '{{.Server.Version}}' 2>/dev/null || echo "?")
  java=$(java -version 2>&1 | grep -v '^Picked up' | head -1 | sed 's/"//g')
  commit=$(git -C "$ROOT" rev-parse --short HEAD 2>/dev/null || echo "?")
  dirty=""; [[ -n $(git -C "$ROOT" status --porcelain 2>/dev/null | grep -v '^??') ]] && dirty=" (uncommitted changes)"
  ENV_OS=$os; ENV_CPUS=$cpus; ENV_MEM=$mem; ENV_DOCKER=$docker; ENV_JAVA=$java; ENV_COMMIT="$commit$dirty"
  ENV_BROKERS=$(docker ps --format '{{.Names}}' | grep -c '^paystream-kafka-[0-9]$')
}

write_report() {
  env_line
  local md="$OUT/report.md" js="$OUT/report.json" id title checks fails secs verdict first=1
  {
    echo "# Phase 14 full-stack failure suite: run $RUN"
    echo
    echo "| | |"; echo "|---|---|"
    echo "| Commit | \`$ENV_COMMIT\` |"
    echo "| Started | $(cat "$STATE/started" 2>/dev/null) |"
    echo "| Machine | $ENV_OS, $ENV_CPUS CPUs, $ENV_MEM GB RAM |"
    echo "| Docker | $ENV_DOCKER; Kafka brokers: $ENV_BROKERS |"
    echo "| Java | $ENV_JAVA |"
    echo "| Timers | compressed (design §2.5): webhook retries 1s,2s,2s; shedding after 20 s; ledger invariant check every 5 s |"
    echo
    echo "| Scenario | Checks | Invariants I1-I9 | Seconds | Result |"
    echo "|---|---|---|---|---|"
    while IFS='|' read -r id title checks fails secs; do
      local invs; invs=$(grep "^INV|$id|" "$OUT/results.txt" | cut -d'|' -f3,4 | awk -F'|' '{ printf "%s%s", (n++ ? " " : ""), ($2 == "pass" ? $1 : "**" $1 " FAIL**") }')
      verdict=$([[ $fails == 0 ]] && echo pass || echo "**FAIL ($fails)**")
      echo "| $id $title | $(( checks )) | $invs | $secs | $verdict |"
    done <"$OUT/scenarios.txt"
    echo
    echo "## Failures"
    echo
    if grep -q '^FAIL|\|^INV|[^|]*|[^|]*|fail|' "$OUT/results.txt"; then
      grep '^FAIL|\|^INV|[^|]*|[^|]*|fail|' "$OUT/results.txt" | sed 's/^/- /'
    else echo "None."; fi
    echo
    echo "## Limits (design §9)"
    echo
    echo "- F10 restarts the MySQL container; it is not a Multi-AZ failover (DNS move, replica lag): Phase 17."
    echo "- Timers are compressed; effects that need the real durations are not tested."
    echo "- Low traffic; faults under load are Phase 15's."
  } >"$md"
  {
    printf '{"run":"%s","commit":"%s","started_at":"%s","environment":{"os":"%s","cpus":"%s","memory_gb":"%s","docker":"%s","java":"%s","kafka_brokers":%s},"scenarios":[' \
      "$RUN" "$ENV_COMMIT" "$(cat "$STATE/started" 2>/dev/null)" "$ENV_OS" "$ENV_CPUS" "$ENV_MEM" "$ENV_DOCKER" "$ENV_JAVA" "${ENV_BROKERS:-0}"
    while IFS='|' read -r id title checks fails secs; do
      printf '%s{"id":"%s","result":"%s","checks":%d,"failures":%d,"seconds":%d,"invariants":{' \
        "$([[ $first == 1 ]] || echo ,)" "$id" "$([[ $fails == 0 ]] && echo pass || echo fail)" "$checks" "$fails" "$secs"
      grep "^INV|$id|" "$OUT/results.txt" | cut -d'|' -f3,4 | awk -F'|' '{ printf "%s\"%s\":\"%s\"", (n++ ? "," : ""), $1, $2 }'
      printf '}}'; first=0
    done <"$OUT/scenarios.txt"
    printf ']}\n'
  } >"$js"
}
