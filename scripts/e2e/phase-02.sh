#!/usr/bin/env bash
# Phase 2 end-to-end check: the real api-gateway + merchant-service + MySQL + Redis.
#
# Prerequisites (see docs/phases/phase-02-merchant-auth.md §13):
#   make up                                         # Docker Compose infrastructure
#   merchant-service running with profile "local"   # :8081
#   api-gateway running with profile "local"        # :8080
# Then:  bash scripts/e2e/phase-02.sh      (Linux/macOS, or Git Bash on Windows)
#
# Uses only bash, curl, sed and grep, so it runs anywhere Git is installed.
set -uo pipefail

GW="${GATEWAY_URL:-http://localhost:8080}"
EMAIL="e2e-$(date +%s)-$RANDOM@example.com"
PASSWORD="correct horse battery staple"
FAILED=0

pass() { printf '  \033[32mPASS\033[0m %s\n' "$1"; }
fail() { printf '  \033[31mFAIL\033[0m %s\n' "$1"; FAILED=1; }
# First occurrence of a string field (grep -o, not a greedy sed, which would take the last one).
json() { grep -o "\"$1\":\"[^\"]*\"" <<<"$2" | head -1 | sed "s/^\"$1\":\"//; s/\"$//"; }
# call METHOD PATH [TOKEN] [JSON]  -> sets STATUS and BODY
call() {
  local args=(-s -o /tmp/e2e-body -w '%{http_code}' -X "$1" "$GW$2")
  [[ -n "${3:-}" ]] && args+=(-H "Authorization: Bearer $3")
  [[ -n "${4:-}" ]] && args+=(-H 'Content-Type: application/json' -d "$4")
  STATUS=$(curl "${args[@]}"); BODY=$(cat /tmp/e2e-body)
}
expect() { if [[ "$STATUS" == "$1" ]]; then pass "$2 ($STATUS)"; else fail "$2: expected $1, got $STATUS: $BODY"; fi; }

echo "Phase 2 E2E against $GW"

call POST /v1/merchants "" "{\"display_name\":\"E2E Shop\",\"country\":\"IN\",\"default_currency\":\"INR\",\"owner\":{\"email\":\"$EMAIL\",\"password\":\"$PASSWORD\"}}"
expect 201 "register merchant through the gateway"
MERCHANT_ID=$(json id "$BODY")

call POST /v1/auth/login "" "{\"email\":\"$EMAIL\",\"password\":\"$PASSWORD\"}"
expect 200 "login"
ACCESS=$(json access_token "$BODY")

call GET /v1/merchants/me "$ACCESS"
expect 200 "dashboard call with user access token"
[[ "$(json id "$BODY")" == "$MERCHANT_ID" ]] && pass "token resolves to the right merchant" || fail "wrong merchant: $BODY"

call POST /v1/api-keys "$ACCESS" '{"name":"e2e","mode":"test"}'
expect 201 "create test API key"
KEY=$(json secret "$BODY"); KEY_ID=$(json id "$BODY")

call GET /v1/merchants/me "$KEY"
expect 200 "call with the API key"

call POST /v1/api-keys "$KEY" '{"name":"escalation","mode":"test"}'
expect 403 "an API key cannot create API keys"

call POST /internal/v1/api-keys/verify "" "{\"api_key\":\"$KEY\"}"
expect 404 "internal endpoint is not reachable through the gateway"

call DELETE "/v1/api-keys/$KEY_ID" "$ACCESS"
expect 204 "revoke the key"
START=$(date +%s%3N)
for _ in $(seq 1 100); do
  call GET /v1/merchants/me "$KEY"
  [[ "$STATUS" == 401 ]] && break
  sleep 0.05
done
ELAPSED=$(( $(date +%s%3N) - START ))
if [[ "$STATUS" == 401 && $ELAPSED -lt 2000 ]]; then pass "revoked key rejected after ${ELAPSED} ms (< 2000)";
else fail "revoked key still accepted after ${ELAPSED} ms (status $STATUS)"; fi

call GET "/v1/audit-events?limit=10" "$ACCESS"
expect 200 "read audit log"
grep -q '"action":"API_KEY_REVOKED"' <<<"$BODY" && pass "revocation is audited" || fail "no API_KEY_REVOKED event"
IP=$(json ip_address "$BODY")
[[ -n "$IP" ]] && pass "audit records the client IP from the passport ($IP)" || fail "no client IP in audit"

exit $FAILED
