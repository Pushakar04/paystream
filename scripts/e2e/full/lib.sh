#!/usr/bin/env bash
# Shared helpers for the Phase 14 full-stack failure suite (docs/phases/phase-14-failure-testing.md).
# Sourced by run.sh, stack.sh, invariants.sh and every scenario. Plain bash + curl + docker, so it
# runs on Linux, macOS and Git Bash on Windows, like every phase E2E script.

ROOT="${ROOT:-$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)}"
JAR_VERSION="0.1.0-SNAPSHOT"

# -- the stack (ports are each service's local defaults)
GW="${GATEWAY_URL:-http://localhost:8080}"
GW2="http://localhost:8070"                         # F2's second gateway, in front of payment B
MERCHANT_URL="http://localhost:8081"
PAYMENT_URL="http://localhost:8082"
PAYMENT_B_URL="http://localhost:8092"
AUTH_MGMT="http://localhost:8183"
LEDGER_MGMT="http://localhost:8184"
NOTIF_MGMT="http://localhost:8185"
RECON_MGMT="http://localhost:8186"
REPORTING_MGMT="http://localhost:8187"
GATEWAY_MGMT="http://localhost:8180"
GATEWAY_B_MGMT="http://localhost:8170"
SIM="http://localhost:8090"
SIM_KEY="${ACQUIRER_API_KEY:-local-acquirer-key-change-me}"   # LOCAL-ONLY simulator key (application-local.yml)
RECEIVER_PORT="${RECEIVER_PORT:-4242}"
RECEIVER="http://127.0.0.1:$RECEIVER_PORT"
OPS_TOKEN="${PAYSTREAM_OPS_TOKEN:-pso_local_LOCAL-ONLY_operator_token_never_use_outside}"   # LOCAL-ONLY operator token (matches application-local.yml)
MYSQL="${MYSQL_CONTAINER:-paystream-mysql}"
REDIS_CONTAINER="${REDIS_CONTAINER:-paystream-redis}"
K1="${KAFKA_CONTAINER:-paystream-kafka-1}"
KBOOT="localhost:19092"
PASSWORD="correct horse battery staple"

# -- per-run state: everything under var/ (git-ignored)
RUN="${RUN:-$(date -u +%Y%m%dT%H%M%SZ)-$RANDOM}"
OUT="${OUT:-$ROOT/var/e2e-report/$RUN}"
LOGS="$OUT/logs"
STATE="$OUT/state"          # pids, acknowledged payments, merchants, DLT baselines
mkdir -p "$LOGS" "$STATE/pids"

# -- results. A scenario's checks are counted; invariants are recorded by name (report.sh).
SCENARIO="${SCENARIO:-setup}"
CHECKS=0
FAILS=0
pass() { CHECKS=$((CHECKS + 1)); printf '  \033[32mPASS\033[0m %s\n' "$1"; echo "PASS|$SCENARIO|$1" >>"$OUT/results.txt"; }
fail() {
  CHECKS=$((CHECKS + 1)); FAILS=$((FAILS + 1))
  printf '  \033[31mFAIL\033[0m %s\n' "$1"; echo "FAIL|$SCENARIO|$1" >>"$OUT/results.txt"
}
check() { if eval "$1"; then pass "$2"; else fail "$2${3:+ ($3)}"; fi; }
note() { printf '  %s\n' "$1"; }

json() { grep -o "\"$1\":\"[^\"]*\"" <<<"$2" | head -1 | sed "s/^\"$1\":\"//; s/\"$//"; }
num() { grep -o "\"$1\":[0-9]*" <<<"$2" | head -1 | cut -d: -f2; }
wait_until() { for _ in $(seq 1 "$1"); do eval "$2" && return 0; sleep 1; done; return 1; }
now_ms() { date +%s%3N; }

# call METHOD PATH TOKEN [JSON] [IDEMPOTENCY_KEY] [BASE_URL] -> STATUS, BODY, HEADERS (names lower-case)
call() {
  local base=${6:-$GW} tmp="$STATE/call.$BASHPID"
  local args=(-s -m 30 -o "$tmp.body" -D "$tmp.headers" -w '%{http_code}' -X "$1" "$base$2")
  [[ -n "${3:-}" ]] && args+=(-H "Authorization: Bearer $3")
  [[ -n "${4:-}" ]] && args+=(-H 'Content-Type: application/json' -d "$4")
  [[ -n "${5:-}" ]] && args+=(-H "Idempotency-Key: $5")
  STATUS=$(curl "${args[@]}"); BODY=$(cat "$tmp.body" 2>/dev/null)
  HEADERS=$(tr -d '\r' <"$tmp.headers" 2>/dev/null | tr 'A-Z' 'a-z')
  rm -f "$tmp.body" "$tmp.headers"
}

# sql QUERY -> rows, tab separated. Root, read-only use only (the suite never writes product data,
# except the invariant self-test, which writes to its own throwaway schema).
# A failed query is never silent: its error goes to $OUT/sql-errors, and invariants.sh fails any
# invariant run during which that file grew (an empty answer must not read as "nothing wrong").
sql() {
  local err="$STATE/sql.$BASHPID.err" rc
  docker exec "$MYSQL" sh -c "mysql -uroot -p\"\$MYSQL_ROOT_PASSWORD\" -N -B -e \"$1\"" 2>"$err"; rc=$?
  if grep -qv 'Using a password on the command line' "$err" 2>/dev/null || [[ $rc != 0 ]]; then
    { echo "[$SCENARIO] rc=$rc: $(grep -v 'Using a password' "$err")"; echo "  query: $1"; } >>"$OUT/sql-errors"
  fi
  rm -f "$err"; return $rc
}
q() { printf "'%s'" "$1"; }   # SQL string literal (ids and codes only: no quotes inside)

# hexid PUBLIC_ID -> the 32 hex digits of the UUID behind pay_/mer_/re_/evt_ (Crockford base32,
# 26 characters = 130 bits, the top 2 always 0: PublicIds.encodeBase32).
hexid() {
  local enc=${1#*_} alphabet="0123456789ABCDEFGHJKMNPQRSTVWXYZ" bits="" c i v b
  enc=$(tr 'a-z' 'A-Z' <<<"$enc")
  for ((i = 0; i < ${#enc}; i++)); do
    c=${enc:i:1}; v=${alphabet%%"$c"*}; v=${#v}
    b=""; for _ in 1 2 3 4 5; do b="$((v % 2))$b"; v=$((v / 2)); done
    bits+=$b
  done
  bits=${bits:2}
  local hex=""; for ((i = 0; i < 128; i += 4)); do printf -v d '%X' "$((2#${bits:i:4}))"; hex+=$d; done
  echo "$hex"
}
# pubid PREFIX HEX -> the public id (pay_, whd_, ...) of a BINARY(16) read as HEX(): hexid's inverse
pubid() {
  local hex=$2 alphabet="0123456789ABCDEFGHJKMNPQRSTVWXYZ" bits="00" i v b out=""
  hex=$(tr 'a-f' 'A-F' <<<"$hex")
  for ((i = 0; i < 32; i++)); do
    v=$((16#${hex:i:1})); b=""; for _ in 1 2 3 4; do b="$((v % 2))$b"; v=$((v / 2)); done
    bits+=$b
  done
  for ((i = 0; i < 130; i += 5)); do out+=${alphabet:$((2#${bits:i:5})):1}; done
  echo "${1}_$out"
}
uuid() { echo "UNHEX('$(hexid "$1")')"; }
# hexids -> reads lines whose first field is a public id and prints each line prefixed with that
# id's hex: "HEX <line>". hexid in awk, so the invariants handle tens of thousands of payments
# (Phase 15 load runs) in one pass instead of one bash call per payment.
AWK_HEXID='function b32hex(s,   a, i, j, v, bits, hex, n) {
    sub(/^[^_]*_/, "", s); s = toupper(s); a = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"; bits = ""
    for (i = 1; i <= length(s); i++) {
      v = index(a, substr(s, i, 1)) - 1
      for (j = 4; j >= 0; j--) bits = bits (int(v / 2 ^ j) % 2)
    }
    bits = substr(bits, 3); hex = ""
    for (i = 1; i <= 128; i += 4) {
      n = 0; for (j = 0; j < 4; j++) n = n * 2 + substr(bits, i + j, 1)
      hex = hex substr("0123456789ABCDEF", n + 1, 1)
    }
    return hex
  }'
hexids() { awk "$AWK_HEXID"' NF { print b32hex($1), $0 }'; }   # SQL expression for the BINARY(16) behind a public id

# -- merchants. new_merchant LABEL -> KEY (test API key), ACCESS, MER (mer_), MER_HEX; recorded in
# $STATE/merchants (one line per scenario merchant: scenario, mer_, UUID hex, email).
# auth_call ... -> call, but a 429 from the per-IP auth limit (10, refilled 5/min) is waited out
# the way a well-behaved client does: sleep Retry-After, try again (F9 empties the bucket on purpose).
auth_call() {
  local i wait
  for i in 1 2 3 4 5 6; do
    call "$@"; [[ $STATUS == 429 ]] || return 0
    wait=$(grep -m1 '^retry-after:' <<<"$HEADERS" | tr -dc '0-9'); wait=${wait:-15}
    note "(auth rate limit: waiting ${wait} s, as Retry-After says)"; sleep "$wait"
  done
}
new_merchant() {
  local email="e2e-full-$1-$RUN@example.com"
  auth_call POST /v1/merchants "" "{\"display_name\":\"E2E $1\",\"country\":\"IN\",\"default_currency\":\"INR\",\"owner\":{\"email\":\"$email\",\"password\":\"$PASSWORD\"}}"
  [[ $STATUS == 201 ]] || { fail "register merchant $1 (status $STATUS)"; return 1; }
  MER=$(grep -o '"merchant":{"id":"[^"]*"' <<<"$BODY" | cut -d'"' -f6)
  [[ -z $MER ]] && MER=$(json id "$BODY")
  MER_HEX=$(hexid "$MER")
  auth_call POST /v1/auth/login "" "{\"email\":\"$email\",\"password\":\"$PASSWORD\"}"
  ACCESS=$(json access_token "$BODY")
  call POST /v1/api-keys "$ACCESS" '{"name":"e2e-full","mode":"test"}'
  [[ $STATUS == 201 ]] || { fail "API key for $1 (status $STATUS)"; return 1; }
  KEY=$(json secret "$BODY")
  echo "$SCENARIO $MER $MER_HEX $email" >>"$STATE/merchants"
}

# webhook_endpoint -> registers the sample receiver for the current merchant (every event type),
# adds its secret to the receiver and restarts it (stack.sh: restart_receiver).
webhook_endpoint() {
  call POST /v1/webhook-endpoints "$KEY" "{\"url\":\"$RECEIVER/webhooks\",\"enabled_events\":[\"*\"]}"
  [[ $STATUS == 201 ]] || { fail "webhook endpoint for $MER (status $STATUS: $BODY)"; return 1; }
  ENDPOINT=$(json id "$BODY")
  json secret "$BODY" >>"$STATE/webhook-secrets"
  echo "$SCENARIO $MER_HEX $ENDPOINT" >>"$STATE/endpoints"
  restart_receiver
}

# -- payments. Every payment the API acknowledged is written down with what it must end as; I3
# checks each one after the scenario ("no acknowledged payment is lost").
#   ack PAY_ID EXPECTED      EXPECTED: CAPTURED | AUTHORIZED | CREATED | TERMINAL (any end state)
ack() { [[ -n $1 ]] && echo "$1 $2 $SCENARIO" >>"$STATE/acked"; }
PAYMENT_BODY() { # AMOUNT CAPTURE_METHOD CONFIRM TOKEN
  echo "{\"amount\":$1,\"currency\":\"INR\",\"capture_method\":\"$2\",\"confirm\":$3,\"payment_method\":{\"type\":\"card\",\"token\":\"$4\"}}"
}
# pay [TOKEN] [CAPTURE_METHOD] [IDEMPOTENCY_KEY] [BASE_URL] -> PAY_ID, STATUS; acknowledged = recorded
pay() {
  local token=${1:-tok_visa} method=${2:-AUTOMATIC} idem=${3:-pay-$RUN-$RANDOM$RANDOM}
  call POST /v1/payments "$KEY" "$(PAYMENT_BODY 125000 "$method" true "$token")" "$idem" "${4:-$GW}"
  PAY_ID=$(json id "$BODY")
  if [[ $STATUS == 201 || $STATUS == 202 ]]; then
    if [[ $token == tok_visa ]]; then ack "$PAY_ID" "$([[ $method == MANUAL ]] && echo AUTHORIZED || echo CAPTURED)"
    else ack "$PAY_ID" TERMINAL; fi
  fi
}
# sim_calls REQUEST_ID -> how many times the bank received that request id
sim_calls() { num calls "$(curl -s -m 5 -H "X-Api-Key: $SIM_KEY" "$SIM/_sim/calls/$1")"; }
status_of() { call GET "/v1/payments/$1" "$KEY"; json status "$BODY"; }
db_status() { sql "SELECT status FROM payment_db.payments WHERE id = $(uuid "$1")"; }

# -- Kafka
kafka() { docker exec "$K1" /opt/kafka/bin/"$@" --bootstrap-server "$KBOOT" 2>/dev/null; }
# kafka_produce TOPIC < "headers<TAB>key<TAB>value" lines (the format kafka_read prints)
kafka_produce() {
  docker exec -i "$K1" /opt/kafka/bin/kafka-console-producer.sh --bootstrap-server "$KBOOT" --topic "$1" \
    --property parse.key=true --property parse.headers=true 2>/dev/null
}
# kafka_read TOPIC -> every record from the beginning as "headers<TAB>key<TAB>value", one per line
kafka_read() {
  kafka kafka-console-consumer.sh --topic "$1" --from-beginning --timeout-ms 8000 \
    --property print.key=true --property print.headers=true
}
# group_lag GROUP -> total lag of a consumer group over every topic it reads ("" if unknown)
group_lag() {
  kafka kafka-consumer-groups.sh --describe --group "$1" | awk '$6 ~ /^[0-9]+$/ { lag += $6; n++ } END { if (n) print lag; else print "" }'
}
# all_lags -> "group lag" for every consumer group, in one call
all_lags() {
  kafka kafka-consumer-groups.sh --describe --all-groups | awk '$1 != "GROUP" && $6 ~ /^[0-9]+$/ { lag[$1] += $6 } END { for (g in lag) print g, lag[g] }'
}
# dlt_counts -> "topic count" for every dead-letter topic (sum of its partitions' end offsets)
dlt_counts() {
  kafka kafka-get-offsets.sh --topic '.*\.dlt' | awk -F: '{ s[$1] += $3 } END { for (t in s) print t, s[t] }' | sort
}

# -- containers (stack.sh restores them on exit, even after a failed check)
container_running() { [[ $(docker inspect -f '{{.State.Running}}' "$1" 2>/dev/null) == true ]]; }
docker_stop() { docker stop "$1" >/dev/null && echo "$1" >>"$STATE/stopped-containers"; }
docker_start() {
  docker start "$1" >/dev/null && sed -i "/^$1\$/d" "$STATE/stopped-containers" 2>/dev/null
  wait_until 90 "[[ \$(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}healthy{{end}}' $1) == healthy ]]"
}
restore_containers() {
  [[ -f $STATE/stopped-containers ]] || return 0
  local c; for c in $(sort -u "$STATE/stopped-containers"); do
    note "(restoring container $c)"; docker_start "$c"
  done
  : >"$STATE/stopped-containers"
}
