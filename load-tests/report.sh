#!/usr/bin/env bash
# The load report (docs/phases/phase-15-performance.md §2.6-2.9, §5): var/load-report/<run>/report.md
# and report.json. Sourced by run.sh after the run; sets VERDICT and VERDICT_RC.
#
# Verdict, in this order:
#   INVALID (1)  the load was not offered: k6 dropped iterations, or k6 itself was saturated; or a
#                container was thrashing (>= THRASH_FAULTS_PER_S major page faults/s: it was memory-
#                starved, so the numbers describe the starvation)
#   FAIL    (1)  an invariant failed, or >= 1 % of requests failed (quiet merchants in "noisy")
#   MISSED  (2)  correct, but at least one blueprint NFR target was missed: a finding, recorded
#   PASS    (0)  correct and every NFR target met
# Nothing here is relaxed per run: the targets are blueprint §2.2's.

km() {   # METRIC STAT -> value from k6-metrics.tsv ("-" if absent)
  awk -F'\t' -v m="$1" -v s="$2" '$1 == m && $2 == s { v = $3; f = 1 } END { printf "%s", f ? v : "-" }' "$OUT/k6-metrics.tsv" 2>/dev/null
}
rowfmt() { awk '{ printf "%s", $1; for (i = 2; i <= NF; i++) printf " | %s", ($i == "-") ? "-" : sprintf("%.1f", $i) }' <<<"$1"; }
r1() { [[ $1 == - || -z $1 ]] && { printf -- '-'; return; }; awk -v v="$1" 'BEGIN { printf "%.1f", v }'; }
lt() { [[ $1 != - && $1 != \>* && -n $1 ]] && awk -v a="$1" -v b="$2" 'BEGIN { exit !(a + 0 < b + 0) }'; }   # A < B (numbers only)

# Server-side routes (§2.7). The gateway tags proxied requests uri="UNKNOWN" in http.server.requests,
# so its side is its own per-route timer (spring.cloud.gateway.requests: routeId + method; the
# "payments" route carries create, capture and refund POSTs alike). payment-service has the exact URI.
GW_METRIC=spring_cloud_gateway_requests_seconds; PAY_METRIC=http_server_requests_seconds
ROUTE_POST_GW=('routeId="payments"' 'httpMethod="POST"')
ROUTE_GET_GW=('routeId="payments"' 'httpMethod="GET"')
ROUTE_CREATE_PAY=('method="POST"' 'uri="/v1/payments"')
ROUTE_GET_PAY=('method="GET"' 'uri="/v1/payments/{paymentId}"')
srv() {   # gw|pay Q LABEL... -> ms
  local f=$1 q=$2 m; shift 2; [[ $f == gw ]] && m=$GW_METRIC || m=$PAY_METRIC
  hist_pct "$OUT/$f-start.prom" "$OUT/$f-end.prom" "$m" "$q" "$@"
}
srvn() {  # gw|pay LABEL... -> requests in the window
  local f=$1 m; shift; [[ $f == gw ]] && m=$GW_METRIC || m=$PAY_METRIC
  hist_count "$OUT/$f-start.prom" "$OUT/$f-end.prom" "$m" "$@"
}
srow() {  # SERVICE ROUTE_TEXT gw|pay LABEL...
  local svc=$1 txt=$2 f=$3; shift 3
  echo "| $svc | $txt | $(srvn "$f" "$@") | $(srv "$f" 0.5 "$@") | $(srv "$f" 0.95 "$@") | $(srv "$f" 0.99 "$@") |"
}

write_load_report() {
  local md="$OUT/report.md" n row t50 t95 t99 dropped k6avg k6max failed fails_inv nfr_missed=0 why=""
  local term_norm term_unk ledger readm hook starved
  dropped=$(km dropped_iterations count); [[ $dropped == - ]] && dropped=0
  failed=$(km 'http_req_failed{phase:measure}' rate)
  [[ $PROFILE == noisy ]] && failed=$(km 'http_req_failed{phase:measure,merchant:quiet}' rate)
  k6avg=$(container_stat "paystream-k6-$RUN" avg); k6max=$(container_stat "paystream-k6-$RUN" max)
  local win; win=$(window_s); win=${win:-0}
  starved=$(thrashing "$OUT/faults-start.txt" "$OUT/faults-end.txt" "$win")
  fails_inv=$(grep -c "^INV|$SCENARIO|[^|]*|fail|" "$OUT/results.txt" 2>/dev/null)

  term_norm=$(pipe_terminal "p.payment_method_token IN ('tok_visa','tok_decline_do_not_honor')")
  term_unk=$(pipe_terminal "p.payment_method_token = 'tok_timeout_then_success'")
  ledger=$(pipe_ledger); readm=$(pipe_readmodel); hook=$(pipe_webhook)

  # The two latency NFRs are judged on k6's number for the exact request. On one host there is no
  # network between k6 and the gateway, so client-side >= server-side: the stricter reading.
  local c_create c_get
  c_create=$(km 'http_req_duration{phase:measure,name:create}' 'p(99)'); c_get=$(km 'http_req_duration{phase:measure,name:get}' 'p(99)')

  # -- NFR rows: name | measured | target | met?
  NFR_ROWS=""
  nfr() { # NAME VALUE TARGET_MS SOURCE
    local ok="met"; lt "$2" "$3" || { ok="**missed**"; nfr_missed=$((nfr_missed + 1)); }
    [[ $2 == - ]] && ok="**no data**" && nfr_missed=$((nfr_missed + 1))
    NFR_ROWS+="| $1 | $(r1 "$2") ms | < $3 ms | $ok | $4 |"$'\n'
  }
  nfr "POST /v1/payments (create + confirm) p99" "$c_create" 300 \
      "k6, exact request (payment-service alone: $(srv pay 0.99 "${ROUTE_CREATE_PAY[@]}") ms)"
  nfr "GET /v1/payments/{id} p99" "$c_get" 100 \
      "k6, exact request (payment-service alone: $(srv pay 0.99 "${ROUTE_GET_PAY[@]}") ms)"
  nfr "confirm to AUTHORIZED/DECLINED p95 (normal paths)" "$(cut -d' ' -f3 <<<"$term_norm")" 3000 "payment_status_history"
  nfr "ledger lag p99" "$(cut -d' ' -f4 <<<"$ledger")" 5000 "journal_entries"
  nfr "read-model lag p99" "$(cut -d' ' -f4 <<<"$readm")" 10000 "reporting event_log"
  nfr "first webhook attempt p95" "$(cut -d' ' -f3 <<<"$hook")" 5000 "webhook_delivery_attempts"

  # -- verdict
  if [[ $dropped != 0 ]]; then VERDICT=INVALID; why="k6 dropped $dropped iterations: the stated load was not offered"
  elif [[ $k6avg != - ]] && ! lt "$k6avg" $((90 * K6_CPUS)); then
    VERDICT=INVALID; why="k6 averaged ${k6avg} % CPU of its ${K6_CPUS} CPU: the generator, not the system, was the limit"
  elif [[ -n $starved ]]; then
    VERDICT=INVALID; why="${starved% *} was thrashing (${starved##* } major page faults/s, limit $THRASH_FAULTS_PER_S): memory-starved, so the numbers measure the starvation, not the design"
  elif [[ ${fails_inv:-0} -gt 0 ]]; then VERDICT=FAIL; why="$fails_inv invariant(s) failed"
  elif [[ $failed == - ]] || ! lt "$failed" 0.01; then VERDICT=FAIL; why="request failure rate $failed (limit 1 %)"
  elif [[ $nfr_missed -gt 0 ]]; then VERDICT=MISSED; why="$nfr_missed NFR target(s) missed (recorded as findings)"
  else VERDICT=PASS; why="correct, and every NFR target met"; fi
  case $VERDICT in PASS) VERDICT_RC=0 ;; MISSED) VERDICT_RC=2 ;; *) VERDICT_RC=1 ;; esac

  {
    echo "# Phase 15 load run: $RUN"
    echo
    echo "**Verdict: $VERDICT**: $why"
    echo
    echo "| | |"
    echo "|---|---|"
    echo "| Profile | \`$PROFILE\`: ${K6_ENV[*]} |"
    echo "| Measured window (UTC, DB clock) | $T0 → $T1 |"
    environment
    echo
    echo "## Load offered and served"
    echo
    echo "| | Value |"
    echo "|---|---|"
    # rates over the measured window itself (k6's own "rate" divides by the whole test, warm-up included)
    perwin() { awk -v c="$1" -v w="$win" 'BEGIN { if (w > 0 && c != "-") printf "%.1f/s over %.0f s", c / w, w; else printf "-" }'; }
    echo "| Payments acknowledged in the window | $(km 'payments_acked{phase:measure}' count) ($(perwin "$(km 'payments_acked{phase:measure}' count)")) |"
    echo "| Payments refused (non-2xx create) | $(km 'payments_refused{phase:measure}' count) |"
    echo "| HTTP requests in the window | $(km 'http_reqs{phase:measure}' count) ($(perwin "$(km 'http_reqs{phase:measure}' count)")) |"
    echo "| Request failure rate | $(awk -v f="${failed/-/0}" 'BEGIN { printf "%.3f %%", f * 100 }') |"
    echo "| Dropped iterations (load not offered) | $dropped |"
    echo "| k6 CPU (of $K6_CPUS core) | avg ${k6avg} %, max ${k6max} % |"
    echo
    echo "## Blueprint NFRs (§2.2)"
    echo
    echo "| NFR | Measured | Target | | Source |"
    echo "|---|---|---|---|---|"
    printf '%s' "$NFR_ROWS"
    echo
    echo "## Client-side latency (k6, ms; includes gateway queueing, no internet round trip)"
    echo
    echo "| Request | Count | p50 | p95 | p99 | max |"
    echo "|---|---|---|---|---|---|"
    for n in create get capture refund list summary; do
      row="http_req_duration{phase:measure,name:$n}"
      echo "| $n | $(km "$row" count) | $(r1 "$(km "$row" med)") | $(r1 "$(km "$row" 'p(95)')") | $(r1 "$(km "$row" 'p(99)')") | $(r1 "$(km "$row" max)") |"
    done
    echo "| create → terminal seen by a polling merchant | $(km 'client_create_to_terminal{phase:measure}' count) | $(r1 "$(km 'client_create_to_terminal{phase:measure}' med)") | $(r1 "$(km 'client_create_to_terminal{phase:measure}' 'p(95)')") | $(r1 "$(km 'client_create_to_terminal{phase:measure}' 'p(99)')") | $(r1 "$(km 'client_create_to_terminal{phase:measure}' max)") |"
    if [[ $PROFILE == noisy ]]; then
      echo
      echo "Quiet merchants only: create p99 $(r1 "$(km 'http_req_duration{phase:measure,name:create,merchant:quiet}' 'p(99)')") ms, failure rate $(km 'http_req_failed{phase:measure,merchant:quiet}' rate). Hot merchant failure rate (429 expected): $(km 'http_req_failed{phase:measure,merchant:hot}' rate)."
    fi
    echo
    echo "## Server-side latency (Micrometer histograms, bucket deltas over the window, ms)"
    echo
    echo "| Service | Route | Requests | p50 | p95 | p99 |"
    echo "|---|---|---|---|---|---|"
    srow gateway "route payments, POST (create, capture, refund)" gw "${ROUTE_POST_GW[@]}"
    srow gateway "route payments, GET" gw "${ROUTE_GET_GW[@]}"
    srow payment "POST /v1/payments" pay "${ROUTE_CREATE_PAY[@]}"
    srow payment "GET /v1/payments/{id}" pay "${ROUTE_GET_PAY[@]}"
    echo
    echo "## Asynchronous pipeline (DB timestamps, one clock; ms)"
    echo
    echo "| Step | Count | p50 | p95 | p99 | max |"
    echo "|---|---|---|---|---|---|"
    printf '| confirm → AUTHORIZED/DECLINED/FAILED, normal paths | %s |\n' "$(rowfmt "$term_norm")"
    printf '| confirm → first decision, injected bank timeout (tok_timeout_then_success: UNKNOWN, then inquiry) | %s |\n' "$(rowfmt "$term_unk")"
    printf '| capture → booked in the ledger | %s |\n' "$(rowfmt "$ledger")"
    printf '| event → in the read model | %s |\n' "$(rowfmt "$readm")"
    printf '| event → first webhook attempt | %s |\n' "$(rowfmt "$hook")"
    echo
    echo "## Outcomes of the window's payments, per card"
    echo
    echo "| Card | Status | Payments |"
    echo "|---|---|---|"
    outcomes | awk -F'\t' 'NF { print "| " $1 " | " $2 " | " $3 " |" }'
    echo
    echo "## Resources (every ${SAMPLE_EVERY} s; CPU % of one core, so 400 = all 4 busy)"
    echo
    echo "| Resource | avg | max |"
    echo "|---|---|---|"
    echo "| host CPU (% of all cores) | $(col_stat host_cpu avg) | $(col_stat host_cpu max) |"
    local svc; for svc in $(head -1 "$OUT/samples.csv" | tr ',' '\n' | grep '_cpu$' | grep -v '^host'); do
      echo "| ${svc%_cpu} JVM | $(col_stat "$svc" avg) | $(col_stat "$svc" max) |"
    done
    for svc in mysql kafka redis; do echo "| $svc container | $(container_stat "paystream-$svc" avg) | $(container_stat "paystream-$svc" max) |"; done
    for svc in mysql kafka; do echo "| $svc container memory (% of its limit) | $(mem_stat "paystream-$svc" avg) | $(mem_stat "paystream-$svc" max) |"; done
    echo "| major page faults/s over the window (INVALID at $THRASH_FAULTS_PER_S) | | $(awk -v w="$win" 'FNR == NR { a[$1] = $2; next } ($1 in a) && w > 0 { printf "%s%s %.1f", sep, $1, ($2 - a[$1]) / w; sep = ", " }' "$OUT/faults-start.txt" "$OUT/faults-end.txt" 2>/dev/null) |"
    echo "| payment-service Hikari active / pending | $(col_stat hikari_active avg) / $(col_stat hikari_pending avg) | $(col_stat hikari_active max) / $(col_stat hikari_pending max) |"
    echo "| payment outbox oldest pending (s) | $(col_stat outbox_age_s avg) | $(col_stat outbox_age_s max) |"
    for svc in ${CONSUMER_GROUPS:-}; do
      read -r lmax llast <<<"$(lag_stat "$svc")"; echo "| Kafka lag, group $svc (messages; max / at the end) | | ${lmax:-0} / ${llast:-0} |"
    done
    echo "| MySQL threads running | $(col_stat mysql_threads_running avg) | $(col_stat mysql_threads_running max) |"
    echo "| MySQL row-lock waits, redo fsyncs (window total) | $(awk -F, 'NR == 2 { a = $(NF-1); b = $NF } NR > 1 { c = $(NF-1); d = $NF } END { print c - a ", " d - b }' "$OUT/samples.csv") | |"
    echo
    echo "## Correctness after the load (Phase 14 invariants I1-I9)"
    echo
    grep "^INV|$SCENARIO|" "$OUT/results.txt" | awk -F'|' '{ printf "- %s **%s** %s\n", $3, $4, $5 }'
    echo
    echo "Raw: \`k6-summary.json\`, \`k6-metrics.tsv\`, \`samples.csv\`, \`docker-stats.csv\`, \`*.prom\` (scrapes at the window's edges), \`logs/\`."
  } >"$md"

  printf '{"run":"%s","profile":"%s","verdict":"%s","reason":"%s","t0":"%s","t1":"%s","dropped_iterations":%s,"failure_rate":"%s","invariant_failures":%s,"nfr_missed":%s}\n' \
    "$RUN" "$PROFILE" "$VERDICT" "$why" "$T0" "$T1" "$dropped" "$failed" "${fails_inv:-0}" "$nfr_missed" >"$OUT/report.json"
  echo "verdict: $VERDICT ($why)"
}
