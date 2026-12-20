#!/usr/bin/env bash
# Helpers for the Phase 15 load harness (docs/phases/phase-15-performance.md §2, §5).
# Sourced by run.sh after the Phase 14 suite's lib.sh, stack.sh and invariants.sh, which it reuses
# unchanged in behaviour (STACK_MODE=load only drops the E2E suite's shorter timers).

K6_IMAGE="${K6_IMAGE:-grafana/k6@sha256:3d8e5c7f1d53ec59408c2ffbd9943602a0985ffcbd4a2430ec00f3ffca89796e}"   # k6 v2.4.0
K6_CPUS="${K6_CPUS:-1}"
LOAD_MERCHANTS="${LOAD_MERCHANTS:-50}"
SAMPLE_EVERY="${SAMPLE_EVERY:-5}"

# -- merchants (§2.5). Registration and login go to merchant-service directly, on loopback: this is
# the test environment's seed step, like loading fixtures. Through the gateway, 50 merchants would
# wait out the per-IP sign-up limit (10, refilled 5/min) for 20 minutes; that limit is the gateway's
# job and stays as it is. API keys and webhook endpoints go through the gateway, as a merchant does.
# Keys are LOCAL-ONLY test keys made for this run, kept under var/ (git-ignored), mode 600.
load_merchant() {
  local i=$1 email="load-$RUN-$1@example.com" tmp
  call POST /v1/merchants "" "{\"display_name\":\"Load $i\",\"country\":\"IN\",\"default_currency\":\"INR\",\"owner\":{\"email\":\"$email\",\"password\":\"$PASSWORD\"}}" "" "$MERCHANT_URL"
  [[ $STATUS == 201 ]] || { fail "register merchant $i (status $STATUS)"; return 1; }
  MER=$(grep -o '"merchant":{"id":"[^"]*"' <<<"$BODY" | cut -d'"' -f6); [[ -z $MER ]] && MER=$(json id "$BODY")
  MER_HEX=$(hexid "$MER")
  call POST /v1/auth/login "" "{\"email\":\"$email\",\"password\":\"$PASSWORD\"}" "" "$MERCHANT_URL"
  ACCESS=$(json access_token "$BODY")
  [[ -n $ACCESS ]] || { fail "login merchant $i (status $STATUS)"; return 1; }
  call POST /v1/api-keys "$ACCESS" '{"name":"load","mode":"test"}'
  [[ $STATUS == 201 ]] || { fail "API key for merchant $i (status $STATUS)"; return 1; }
  KEY=$(json secret "$BODY")
  call POST /v1/webhook-endpoints "$KEY" "{\"url\":\"$RECEIVER/webhooks\",\"enabled_events\":[\"*\"]}"
  [[ $STATUS == 201 ]] || { fail "webhook endpoint for merchant $i (status $STATUS: $BODY)"; return 1; }
  (umask 077; echo "$KEY" >>"$STATE/keys")
  json secret "$BODY" >>"$STATE/webhook-secrets"
  echo "$SCENARIO $MER $MER_HEX $email" >>"$STATE/merchants"
  echo "$SCENARIO $MER_HEX $(json id "$BODY")" >>"$STATE/endpoints"
}
load_merchants() {
  local i; : >"$STATE/keys"; chmod 600 "$STATE/keys"
  for ((i = 1; i <= LOAD_MERCHANTS; i++)); do load_merchant "$i" || return 1; done
  restart_receiver                                 # once, with every endpoint's secret
  note "$LOAD_MERCHANTS merchants, each with a test API key and a webhook endpoint"
}

# -- numbers. pcts: numbers on stdin -> "count p50 p95 p99 max" (nearest rank; "0 - - - -" if none)
pcts() {
  sort -n | awk '{ v[NR] = $1 } END {
    if (NR == 0) { print "0 - - - -"; exit }
    split("50 95 99", q, " "); out = NR
    for (i = 1; i <= 3; i++) { r = int((q[i] * NR + 99) / 100); if (r < 1) r = 1; out = out " " v[r] }
    print out " " v[NR] }'
}
window_s() { sql "SELECT TIMESTAMPDIFF(MICROSECOND, '$T0', '$T1') / 1000000" 2>/dev/null; }   # measured window length (DB clock)
db_now() { sql "SELECT DATE_FORMAT(UTC_TIMESTAMP(6), '%Y-%m-%d %H:%i:%s.%f')"; }

# -- server-side latency from Micrometer histograms (§2.7): two scrapes of /actuator/prometheus,
# bucket deltas summed over the series that match every given label, linear interpolation inside
# the bucket. hist_pct START END METRIC Q LABEL... -> milliseconds ("-" if no requests)
scrape() { curl -s -m 10 "$1/actuator/prometheus"; }
hist_pct() {
  local start=$1 end=$2 metric=$3 q=$4; shift 4
  awk -v m="${metric}_bucket{" -v q="$q" -v labels="$*" '
    function matches(line,   n, i, l) { if (index(line, m) != 1) return 0
      n = split(labels, l, " "); for (i = 1; i <= n; i++) if (index(line, l[i]) == 0) return 0; return 1 }
    function le(s) { sub(/.*le="/, "", s); sub(/".*/, "", s); return s }
    function series(s) { s = $1; gsub(/,?le="[^"]*"/, "", s); return s "|" le($1) }
    FNR == NR { if (matches($0)) b[series()] = $NF; next }
    matches($0) { k = series(); d[le($1)] += $NF - ((k in b) ? b[k] : 0) }
    END { total = d["+Inf"]; if (total <= 0) { print "-"; exit }
      n = 0; for (x in d) if (x != "+Inf") { les[++n] = x + 0; cnt[x + 0] = d[x] }
      for (i = 2; i <= n; i++) { v = les[i]; j = i - 1; while (j > 0 && les[j] > v) { les[j + 1] = les[j]; j-- } les[j + 1] = v }
      target = q * total; prev = 0; cum_prev = 0
      for (i = 1; i <= n; i++) { c = cnt[les[i]]
        if (c >= target) { f = (c > cum_prev) ? (target - cum_prev) / (c - cum_prev) : 1
                           printf "%.1f\n", (prev + f * (les[i] - prev)) * 1000; exit }
        prev = les[i]; cum_prev = c }
      printf ">%.0f\n", les[n] * 1000 }' "$start" "$end"
}
hist_count() {   # START END METRIC LABEL... -> requests in the window
  local start=$1 end=$2 metric=$3; shift 3
  awk -v m="${metric}_count{" -v labels="$*" '
    function matches(line,   n, i, l) { if (index(line, m) != 1) return 0
      n = split(labels, l, " "); for (i = 1; i <= n; i++) if (index(line, l[i]) == 0) return 0; return 1 }
    FNR == NR { if (matches($0)) b[$1] = $NF; next } matches($0) { t += $NF - ($1 in b ? b[$1] : 0) } END { print t + 0 }' "$start" "$end"
}

# -- pipeline times (§2.7), from timestamps on the one MySQL clock, for the scope's payments in the
# measured window [T0, T1]. Each prints "count p50 p95 p99 max" in ms.
in_window() { echo "BETWEEN '$T0' AND '$T1'"; }
pipe_terminal() {   # TOKEN_FILTER (SQL): confirm (AUTHORIZATION_PENDING) to the first AUTHORIZED/DECLINED/FAILED
  sql "SELECT TIMESTAMPDIFF(MICROSECOND, c.created_at, t.created_at) / 1000
       FROM $PDB.payments p
       JOIN $PDB.payment_status_history c ON c.id = (SELECT MIN(id) FROM $PDB.payment_status_history
            WHERE payment_id = p.id AND to_status = 'AUTHORIZATION_PENDING')
       JOIN $PDB.payment_status_history t ON t.id = (SELECT MIN(id) FROM $PDB.payment_status_history
            WHERE payment_id = p.id AND to_status IN ('AUTHORIZED','DECLINED','FAILED'))
       WHERE p.merchant_id IN ($MERS) AND p.created_at $(in_window) AND $1" | pcts
}
pipe_ledger() {
  sql "SELECT TIMESTAMPDIFF(MICROSECOND, e.effective_at, e.created_at) / 1000
       FROM $LDB.journal_entries e JOIN $PDB.payments p ON p.id = e.reference_id
       WHERE e.entry_type = 'PAYMENT_CAPTURE' AND p.merchant_id IN ($MERS) AND e.effective_at $(in_window)" | pcts
}
pipe_readmodel() {
  sql "SELECT TIMESTAMPDIFF(MICROSECOND, occurred_at, received_at) / 1000 FROM $RDB.event_log
       WHERE merchant_id IN ($MERS) AND occurred_at $(in_window)" | pcts
}
pipe_webhook() {
  sql "SELECT TIMESTAMPDIFF(MICROSECOND, e.created_at, MIN(a.started_at)) / 1000
       FROM $NDB.webhook_events e JOIN $NDB.webhook_deliveries d ON d.event_id = e.id
       JOIN $NDB.webhook_delivery_attempts a ON a.delivery_id = d.id AND a.attempt = 1 AND NOT a.redelivery
       WHERE e.merchant_id IN ($MERS) AND e.created_at $(in_window) GROUP BY e.id" | pcts
}
outcomes() {   # token, status, count for the window's payments
  sql "SELECT payment_method_token, status, COUNT(*) FROM $PDB.payments
       WHERE merchant_id IN ($MERS) AND created_at $(in_window) GROUP BY payment_method_token, status ORDER BY 1, 2"
}

# -- resources (§2.7), every SAMPLE_EVERY s until $STATE/sampling is removed.
# samples.csv: time, host CPU %, then CPU % per service JVM (of one core: 100 = one core busy),
# payment-service Hikari active/pending, outbox oldest pending age (s), MySQL threads running and
# cumulative row-lock waits and redo fsyncs. docker-stats.csv: containers (MySQL, Kafka, Redis, k6).
proc_ticks() { awk '{ print $14 + $15 }' "/proc/$1/stat" 2>/dev/null || echo 0; }
host_ticks() { awk '/^cpu / { idle = $5 + $6; t = 0; for (i = 2; i <= NF; i++) t += $i; print t, idle }' /proc/stat; }
sampler() {
  local svcs=() s hz; hz=$(getconf CLK_TCK); for f in "$STATE"/pids/*; do s=$(basename "$f"); [[ $s == receiver ]] || svcs+=("$s"); done
  echo "time,host_cpu$(printf ',%s_cpu' "${svcs[@]}"),hikari_active,hikari_pending,outbox_age_s,mysql_threads_running,mysql_row_lock_waits,mysql_log_fsyncs" >"$OUT/samples.csv"
  declare -A last; local lt li t i now line m my
  read -r lt li < <(host_ticks); for s in "${svcs[@]}"; do last[$s]=$(proc_ticks "$(pid_of "$s")"); done
  while [[ -e $STATE/sampling ]]; do
    sleep "$SAMPLE_EVERY"; now=$(date -u +%T)
    read -r t i < <(host_ticks); line="$now,$(awk -v dt=$((t - lt)) -v di=$((i - li)) 'BEGIN { printf "%.0f", dt ? 100 * (dt - di) / dt : 0 }')"
    lt=$t; li=$i
    for s in "${svcs[@]}"; do
      local cur; cur=$(proc_ticks "$(pid_of "$s")")
      line+=",$(awk -v d=$((cur - ${last[$s]:-0})) -v hz="$hz" -v w="$SAMPLE_EVERY" 'BEGIN { printf "%.0f", 100 * d / hz / w }')"; last[$s]=$cur
    done
    m=$(scrape "$PAYMENT_URL")
    line+=",$(awk '/^hikaricp_connections_active\{/ { print $NF; exit }' <<<"$m"),$(awk '/^hikaricp_connections_pending\{/ { print $NF; exit }' <<<"$m")"
    line+=",$(awk '/^paystream_outbox_oldest_pending_age_seconds\{/ { print $NF; exit }' <<<"$m")"
    my=$(sql "SELECT VARIABLE_VALUE FROM performance_schema.global_status WHERE VARIABLE_NAME IN
              ('Threads_running','Innodb_row_lock_waits','Innodb_os_log_fsyncs') ORDER BY FIELD(VARIABLE_NAME,
              'Threads_running','Innodb_row_lock_waits','Innodb_os_log_fsyncs')" | paste -sd,)
    echo "$line,$my" >>"$OUT/samples.csv"
  done
}
docker_sampler() {
  echo "time,container,cpu_pct,mem,mem_pct" >"$OUT/docker-stats.csv"
  while [[ -e $STATE/sampling ]]; do
    docker stats --no-stream --format '{{.Name}},{{.CPUPerc}},{{.MemUsage}},{{.MemPerc}}' 2>/dev/null | tr -d '%' \
      | awk -v t="$(date -u +%T)" -F, '{ split($3, mem, " /"); print t "," $1 "," $2 "," mem[1] "," $4 }' >>"$OUT/docker-stats.csv"
    sleep "$SAMPLE_EVERY"
  done
}
# Kafka consumer lag per group every LAG_EVERY s (lags.csv: time,group,lag). A group that falls behind
# is a stage that can't keep up, even when every HTTP answer is fast (the first T1 run).
LAG_EVERY="${LAG_EVERY:-15}"
lag_sampler() {
  echo "time,group,lag" >"$OUT/lags.csv"
  while [[ -e $STATE/sampling ]]; do
    all_lags | awk -v t="$(date -u +%T)" 'NF == 2 { print t "," $1 "," $2 }' >>"$OUT/lags.csv"
    sleep "$LAG_EVERY"
  done
}
lag_stat() {   # GROUP -> "max last"
  awk -F, -v g="$1" '$2 == g { if ($3 + 0 > m) m = $3 + 0; l = $3 } END { printf "%d %d", m, l }' "$OUT/lags.csv" 2>/dev/null
}
# column average/max of samples.csv: col_stat NAME avg|max
col_stat() {
  awk -F, -v name="$1" -v how="$2" 'NR == 1 { for (i = 1; i <= NF; i++) if ($i == name) c = i; next }
    c && $c != "" { n++; s += $c; if (n == 1 || $c + 0 > m + 0) m = $c + 0 } END { if (!n) print "-"; else if (how == "avg") printf "%.0f\n", s / n; else print m }' "$OUT/samples.csv"
}
container_stat() {   # NAME_SUBSTRING avg|max -> CPU % (100 = one core) over the measured samples
  awk -F, -v name="$1" -v how="$2" 'NR > 1 && index($2, name) { n++; s += $3; if ($3 > m) m = $3 }
    END { if (!n) print "-"; else if (how == "avg") printf "%.0f\n", s / n; else printf "%.0f\n", m }' "$OUT/docker-stats.csv"
}

# Memory as % of the container's limit (of the host when it has none): information for the report.
# It is NOT the starvation test: Kafka keeps its limit full of page cache by design (P15-15).
mem_stat() {   # NAME_SUBSTRING avg|max
  awk -F, -v name="$1" -v how="$2" 'NR > 1 && index($2, name) && $5 != "" { n++; s += $5; if ($5 + 0 > m) m = $5 + 0 }
    END { if (!n) print "-"; else if (how == "avg") printf "%.0f\n", s / n; else printf "%.0f\n", m }' "$OUT/docker-stats.csv"
}
# Thrashing = major page faults: a container squeezed against its memory limit keeps losing its file
# pages and reading them back (T1 run 3: MySQL at 1020 MiB of 1 GiB, ~500 MB/s of re-reads, every query
# waiting). A healthy container faults ~0/s. Read from the container's own cgroup, so it works on
# cgroup v1, v2 and Docker Desktop alike.
THRASH_FAULTS_PER_S="${THRASH_FAULTS_PER_S:-200}"
majfaults() {   # CONTAINER -> cumulative major page faults of its cgroup
  docker exec "$1" sh -c 'cat /sys/fs/cgroup/memory.stat 2>/dev/null || cat /sys/fs/cgroup/memory/memory.stat' 2>/dev/null \
    | awk '$1 == "pgmajfault" { print $2; exit }'
}
fault_snapshot() {   # FILE: "container faults", one line per Compose container
  local c; for c in $(docker ps --format '{{.Names}}' | grep '^paystream-' | grep -v '^paystream-k6'); do
    echo "$c $(majfaults "$c")"; done >"$1"
}
thrashing() {   # START_FILE END_FILE SECONDS -> "container faults/s" of the worst container at or over the limit, or ""
  awk -v w="$3" -v lim="$THRASH_FAULTS_PER_S" 'FNR == NR { a[$1] = $2; next }
    w > 0 && ($1 in a) && $2 != "" && a[$1] != "" { r = ($2 - a[$1]) / w; if (r >= lim && r > m) { m = r; c = $1 } }
    END { if (c != "") printf "%s %.0f\n", c, m }' "$1" "$2" 2>/dev/null
}

# -- environment, for the report header (§5)
environment() {
  local cpu; cpu=$(awk -F: '/model name/ { sub(/^ /, "", $2); print $2; exit }' /proc/cpuinfo 2>/dev/null)
  echo "| Commit | \`$(git -C "$ROOT" rev-parse --short HEAD)$(git -C "$ROOT" diff --quiet -- . ':!var' 2>/dev/null || echo ' (uncommitted changes)')\` |"
  echo "| Machine | ${cpu:-unknown CPU}, $(nproc) vCPU, $(awk '/MemTotal/ { printf "%.1f GB", $2 / 1048576 }' /proc/meminfo 2>/dev/null) RAM, $(uname -sr) |"
  echo "| **Placement** | **single host: all nine services, MySQL, Kafka (1 broker), Redis, the simulator, the webhook receiver AND k6 (capped at $K6_CPUS CPU). Numbers for this machine, not a capacity claim for a deployment (P15-2)** |"
  echo "| Docker / Java / k6 | $(docker version --format '{{.Server.Version}}' 2>/dev/null) / $(java -version 2>&1 | grep -v '^Picked up' | head -1) / $(docker run --rm "$K6_IMAGE" version 2>/dev/null | head -1 | cut -d' ' -f1-2) |"
  echo "| JVM options (every service) | \`${JVM_OPTS[*]}\`${_JAVA_OPTIONS:+, plus the _JAVA_OPTIONS of this machine \`$_JAVA_OPTIONS\` (set by the environment, applies to every JVM)} |"
  echo "| Simulator latency | configured default (blueprint: 100-800 ms per call) |"
  echo "| Data already in MySQL at the start of the window | ${DATA_AT_START:-unknown} (runs share one database; growth is the soak test's subject) |"
  echo "| Merchants | $LOAD_MERCHANTS (test API keys, one webhook endpoint each, all to the sample receiver) |"
}
