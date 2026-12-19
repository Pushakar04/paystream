#!/usr/bin/env bash
# Phase 13 end-to-end check: security hardening (docs/phases/phase-13-security-hardening.md, §8).
#   - operator access (13a): reporting-service's management port refuses an operator endpoint
#     without a token, with a wrong one, and opens it with the LOCAL-ONLY operator token; health
#     and prometheus stay open for probes and scrapers;
#   - log masking (13b): a real service writes a value that must be masked into a JSON log line,
#     on purpose, and the line comes out masked;
#   - the local-profile guard (13b): a service started with profile "local" and a non-loopback
#     database host refuses to start, naming the property;
#   - the gateway (13c): no-store / nosniff / no-referrer on success and error responses, 413 for a
#     2 MB body, 431 for a 32 KB header;
#   - audit (13c): webhook endpoint changes leave one audit row each with the user as actor, and
#     the app users can't UPDATE or DELETE either service's audit_events (grants, live MySQL).
#
# Prerequisites:
#   make up-lite                              # or make up
#   make db-grants                            # once, on a MySQL volume created before Phase 13c
#   merchant-service and api-gateway running with profile "local", built from this branch
#   BUILT but NOT running (this script starts them): notification-service, reporting-service
#     ./mvnw -B -DskipTests install
# Then:  bash scripts/e2e/phase-13.sh      (Linux/macOS, or Git Bash on Windows)
#
# About 1-2 minutes. Uses bash, curl, grep, sed, head and docker (for the MySQL grant checks).
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
GW="${GATEWAY_URL:-http://localhost:8080}"
NOTIF_MGMT="${NOTIFICATION_MANAGEMENT_URL:-http://localhost:8185}"
REPORTING_MGMT="${REPORTING_MANAGEMENT_URL:-http://localhost:8187}"
OPS_TOKEN="${PAYSTREAM_OPS_TOKEN:-pso_local_LOCAL-ONLY_operator_token_never_use_outside}"   # LOCAL-ONLY operator token (matches application-local.yml)
MYSQL_CONTAINER="${MYSQL_CONTAINER:-paystream-mysql}"
JAR_VERSION="0.1.0-SNAPSHOT"
NOTIF_JAR="$ROOT/services/notification-service/target/notification-service-$JAR_VERSION.jar"
REPORTING_JAR="$ROOT/services/reporting-service/target/reporting-service-$JAR_VERSION.jar"
PASSWORD="correct horse battery staple"
DIR="$(mktemp -d)"
PIDS=()
cleanup() {
  for pid in "${PIDS[@]}"; do kill "$pid" 2>/dev/null; wait "$pid" 2>/dev/null; done
  [[ ${#PIDS[@]} -gt 0 ]] && echo "  (services started by this script stopped; logs in $DIR)"
}
trap cleanup EXIT
FAILED=0
RUN="$(date +%s)-$RANDOM"

pass() { printf '  \033[32mPASS\033[0m %s\n' "$1"; }
fail() { printf '  \033[31mFAIL\033[0m %s\n' "$1"; FAILED=1; }
check() { if eval "$1"; then pass "$2"; else fail "$2${3:+ ($3)}"; fi; }
json() { grep -o "\"$1\":\"[^\"]*\"" <<<"$2" | head -1 | sed "s/^\"$1\":\"//; s/\"$//"; }
# call METHOD PATH TOKEN [JSON] -> STATUS, BODY, HEADERS (lower-cased names)
call() {
  local args=(-s -o "$DIR/body" -D "$DIR/headers" -w '%{http_code}' -X "$1" "$GW$2")
  [[ -n "${3:-}" ]] && args+=(-H "Authorization: Bearer $3")
  [[ -n "${4:-}" ]] && args+=(-H 'Content-Type: application/json' -d "$4")
  STATUS=$(curl "${args[@]}"); BODY=$(cat "$DIR/body")
  HEADERS=$(tr -d '\r' <"$DIR/headers" | tr 'A-Z' 'a-z')
}
header() { grep -m1 "^$1:" <<<"$HEADERS" | sed "s/^$1: *//"; }
wait_until() { for _ in $(seq 1 "$1"); do eval "$2" && return 0; sleep 1; done; return 1; }
start() {
  local name=$1 health=$2 jar=$3; shift 3
  java -jar "$jar" --spring.profiles.active=local "$@" >>"$DIR/$name.log" 2>&1 &
  PIDS+=($!)
  wait_until 90 "curl -sf '$health' 2>/dev/null | grep -q '\"UP\"'"
}
# sql_as USER SQL -> mysql's exit code; output in $DIR/sql.out. Passwords stay inside the container.
sql_as() {
  local pw='$PAYSTREAM_DB_APP_PASSWORD'
  [[ $1 == root ]] && pw='$MYSQL_ROOT_PASSWORD'
  docker exec -i "$MYSQL_CONTAINER" sh -c "mysql -N -u$1 -p\"$pw\" 2>&1" <<<"$2" >"$DIR/sql.out"
}

echo "Phase 13 E2E (gateway $GW)"
echo "-- prerequisites"
for jar in "$NOTIF_JAR" "$REPORTING_JAR"; do
  [[ -f $jar ]] || { fail "missing $jar (./mvnw -B -DskipTests install)"; exit 1; }
done
curl -sf "$GW/.well-known/passport-jwks.json" >/dev/null || { fail "gateway not reachable at $GW"; exit 1; }
docker exec "$MYSQL_CONTAINER" true 2>/dev/null || { fail "container $MYSQL_CONTAINER not running (make up-lite)"; exit 1; }
for url in "$NOTIF_MGMT/actuator/health" "$REPORTING_MGMT/actuator/health"; do
  if curl -s -o /dev/null "$url" 2>/dev/null; then fail "already running: $url (stop it, this script runs its own)"; exit 1; fi
done

# reporting-service with JSON console logs (the local profile is plain text, which isn't masked:
# §13.3) and one extra profile whose name is an e-mail address. Spring Boot logs the active
# profiles at startup, so a real service writes a value the redactor must mask, through the real
# logging pipeline.
CANARY="e2e.canary.$RUN@example.com"
CANARY="${CANARY//-/}"
java -jar "$REPORTING_JAR" --spring.profiles.active="local,$CANARY" \
  --logging.structured.format.console=logstash --spring.main.banner-mode=off >>"$DIR/reporting.log" 2>&1 &
PIDS+=($!)
wait_until 90 "curl -sf '$REPORTING_MGMT/actuator/health' 2>/dev/null | grep -q '\"UP\"'"
check '[[ $? == 0 ]]' "reporting-service started (JSON logs)"
start notification "$NOTIF_MGMT/actuator/health" "$NOTIF_JAR"
check '[[ $? == 0 ]]' "notification-service started"

echo "-- operator access on the management port (13a)"
mgmt() { curl -s -o "$DIR/mgmt" -w '%{http_code}' "$@"; }
check '[[ $(mgmt "$REPORTING_MGMT/actuator/projections") == 401 ]]' "no token: 401"
WRONG_TOKEN="pso_local_$(head -c 64 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c 43)"   # random: well-formed, unknown
check '[[ $(mgmt -H "Authorization: Bearer $WRONG_TOKEN" "$REPORTING_MGMT/actuator/projections") == 401 ]]' "wrong token: 401"
check '[[ $(mgmt -H "Authorization: Bearer $OPS_TOKEN" "$REPORTING_MGMT/actuator/projections") == 200 ]]' "LOCAL-ONLY operator token: 200"
check '[[ $(mgmt "$REPORTING_MGMT/actuator/health") == 200 && $(mgmt "$REPORTING_MGMT/actuator/prometheus") == 200 ]]' "health and prometheus stay open"
check 'grep -q "\"audit.operator\":\"local\"" "$DIR/reporting.log"' "the operator call left a paystream.audit event naming 'local'"
check '! grep -q "$OPS_TOKEN" "$DIR/reporting.log"' "the operator token is in no log line"

echo "-- log masking (13b)"
LOCAL_PART="${CANARY%@*}"
check 'grep -q "${CANARY:0:1}\[redacted\]@example.com" "$DIR/reporting.log"' "the e-mail address came out masked: ${CANARY:0:1}[redacted]@example.com"
check '! grep -q "$LOCAL_PART" "$DIR/reporting.log"' "the address itself is in no log line"
NON_JSON=$(grep -v '^{' "$DIR/reporting.log" | grep -v '^\s*$' | grep -vc '^Picked up ' || true)
check '[[ $NON_JSON == 0 ]]' "every log line is JSON (masking never broke a line)" "$NON_JSON other lines"

echo "-- local profile refuses a non-loopback database (13b)"
java -jar "$REPORTING_JAR" --spring.profiles.active=local --server.port=0 --management.server.port=0 \
  --spring.datasource.url=jdbc:mysql://db.example.com:3306/reporting_db >"$DIR/guard.log" 2>&1 &
GUARD=$!
wait_until 60 "! kill -0 $GUARD 2>/dev/null"
wait "$GUARD" 2>/dev/null; GUARD_EXIT=$?
check '[[ $GUARD_EXIT != 0 ]]' "it did not start (exit $GUARD_EXIT)"
check 'grep -q "spring.datasource.url points to db.example.com" "$DIR/guard.log"' "the message names the property and the host"

echo "-- gateway headers and limits (13c)"
call POST /v1/auth/login "" '{"email":"nobody@example.com","password":"wrong password here"}'
check '[[ $(header cache-control) == no-store && $(header x-content-type-options) == nosniff && $(header referrer-policy) == no-referrer ]]' \
  "error response ($STATUS): no-store, nosniff, no-referrer"
call GET /v1/merchants/me ""
check '[[ $STATUS == 401 && $(header cache-control) == no-store ]]' "401 from the gateway itself: no-store"
head -c 2097152 /dev/zero | tr '\0' ' ' | sed 's/^ /{/; s/ $/}/' >"$DIR/big.json"
STATUS=$(curl -s -o "$DIR/body" -w '%{http_code}' -X POST "$GW/v1/auth/login" -H 'Content-Type: application/json' --data-binary @"$DIR/big.json")
check '[[ $STATUS == 413 ]] && grep -q PAYLOAD_TOO_LARGE "$DIR/body"' "2 MB body: 413 PAYLOAD_TOO_LARGE" "status $STATUS"
STATUS=$(curl -s -o "$DIR/body" -w '%{http_code}' -X POST "$GW/v1/auth/login" -H "X-Note: $(head -c 32768 /dev/zero | tr '\0' a)")
check '[[ $STATUS == 431 ]] && grep -q REQUEST_HEADERS_TOO_LARGE "$DIR/body"' "32 KB header: 431 REQUEST_HEADERS_TOO_LARGE" "status $STATUS"

echo "-- audit (13c)"
EMAIL="e2e-security-$RUN@example.com"
call POST /v1/merchants "" "{\"display_name\":\"E2E Security\",\"country\":\"IN\",\"default_currency\":\"INR\",\"owner\":{\"email\":\"$EMAIL\",\"password\":\"$PASSWORD\"}}"
check '[[ $STATUS == 201 ]]' "register merchant" "status $STATUS"
call POST /v1/auth/login "" "{\"email\":\"$EMAIL\",\"password\":\"$PASSWORD\"}"
ACCESS=$(json access_token "$BODY")
check '[[ $STATUS == 200 && $(header cache-control) == no-store ]]' "login: 200 with no-store (the response carries tokens)"
HOOK_URL="http://localhost:65000/paystream-$RUN?token=e2e-query-secret"   # unique per run: the lookup below finds this run's endpoint only
call POST /v1/webhook-endpoints "$ACCESS" "{\"url\":\"$HOOK_URL\",\"enabled_events\":[\"payment.captured\"],\"livemode\":false}"
check '[[ $STATUS == 201 ]]' "create a webhook endpoint" "status $STATUS: $BODY"
ENDPOINT=$(json id "$BODY")
call POST "/v1/webhook-endpoints/$ENDPOINT/rotate-secret" "$ACCESS" '{"expire_previous_in":"PT0S"}'
check '[[ $STATUS == 200 ]]' "rotate its secret"
call DELETE "/v1/webhook-endpoints/$ENDPOINT" "$ACCESS"
check '[[ $STATUS == 204 ]]' "delete it"
sql_as root "SELECT CONCAT(action,'|',actor_type,'|',IFNULL(CAST(details AS CHAR),'')) FROM notification_db.audit_events
  WHERE target_id = (SELECT id FROM notification_db.webhook_endpoints WHERE url = '$HOOK_URL') ORDER BY id;"
check '[[ $(grep -c "|USER|" "$DIR/sql.out") == 3 ]]' "three audit rows, each with the user as actor" "$(tr '\n' ' ' <"$DIR/sql.out")"
check 'grep -q "^webhook_endpoint.created|" "$DIR/sql.out" && grep -q "^webhook_endpoint.secret_rotated|" "$DIR/sql.out" && grep -q "^webhook_endpoint.deleted|" "$DIR/sql.out"' "created, secret_rotated, deleted"
check '! grep -q "e2e-query-secret\|whsec_" "$DIR/sql.out"' "no query-string token and no signing secret in them"

sql_as merchant_app "UPDATE merchant_db.audit_events SET action = 'forged' LIMIT 1;"
check 'grep -q "UPDATE command denied" "$DIR/sql.out"' "merchant_app: UPDATE audit_events denied" "$(head -1 "$DIR/sql.out")"
sql_as merchant_app "DELETE FROM merchant_db.audit_events LIMIT 1;"
check 'grep -q "DELETE command denied" "$DIR/sql.out"' "merchant_app: DELETE audit_events denied" "$(head -1 "$DIR/sql.out")"
sql_as notification_app "UPDATE notification_db.audit_events SET action = 'forged' LIMIT 1;"
check 'grep -q "UPDATE command denied" "$DIR/sql.out"' "notification_app: UPDATE audit_events denied" "$(head -1 "$DIR/sql.out")"

echo
if [[ $FAILED == 0 ]]; then echo "Phase 13 E2E: all checks passed"; else echo "Phase 13 E2E: FAILED (logs in $DIR)"; fi
exit $FAILED
