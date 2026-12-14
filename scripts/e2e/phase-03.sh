#!/usr/bin/env bash
# Phase 3 end-to-end check: api-gateway + merchant-service + payment-service + MySQL + Redis.
#
# Prerequisites (see docs/phases/phase-03-payment-core.md §13):
#   make up                                          # Docker Compose infrastructure
#   merchant-service running with profile "local"    # :8081
#   payment-service running with profile "local"     # :8082
#   api-gateway running with profile "local"         # :8080
# Then:  bash scripts/e2e/phase-03.sh      (Linux/macOS, or Git Bash on Windows)
#
# Uses only bash, curl, sed and grep, so it runs anywhere Git is installed.
set -uo pipefail

GW="${GATEWAY_URL:-http://localhost:8080}"
PASSWORD="correct horse battery staple"
TMP="$(mktemp)"; trap 'rm -f "$TMP"' EXIT
FAILED=0

pass() { printf '  \033[32mPASS\033[0m %s\n' "$1"; }
fail() { printf '  \033[31mFAIL\033[0m %s\n' "$1"; FAILED=1; }
json() { grep -o "\"$1\":\"[^\"]*\"" <<<"$2" | head -1 | sed "s/^\"$1\":\"//; s/\"$//"; }
num()  { grep -o "\"$1\":[0-9]*" <<<"$2" | head -1 | sed "s/^\"$1\"://"; }
# call METHOD PATH [TOKEN] [JSON] [IDEMPOTENCY_KEY]  -> sets STATUS and BODY
call() {
  local args=(-s -o "$TMP" -w '%{http_code}' -X "$1" "$GW$2")
  [[ -n "${3:-}" ]] && args+=(-H "Authorization: Bearer $3")
  [[ -n "${4:-}" ]] && args+=(-H 'Content-Type: application/json' -d "$4")
  [[ -n "${5:-}" ]] && args+=(-H "Idempotency-Key: $5")
  STATUS=$(curl "${args[@]}"); BODY=$(cat "$TMP")
}
expect() { if [[ "$STATUS" == "$1" ]]; then pass "$2 ($STATUS)"; else fail "$2: expected $1, got $STATUS: $BODY"; fi; }
code_is() { [[ "$(json code "$BODY")" == "$1" ]] && pass "  error code $1" || fail "  expected code $1: $BODY"; }
# merchant NAME -> sets ACCESS (user token) and KEY (test API key) for a fresh merchant
merchant() {
  local email="e2e-$(date +%s)-$RANDOM@example.com"
  call POST /v1/merchants "" "{\"display_name\":\"$1\",\"country\":\"IN\",\"default_currency\":\"INR\",\"owner\":{\"email\":\"$email\",\"password\":\"$PASSWORD\"}}"
  expect 201 "register $1"
  call POST /v1/auth/login "" "{\"email\":\"$email\",\"password\":\"$PASSWORD\"}"
  ACCESS=$(json access_token "$BODY")
  call POST /v1/api-keys "$ACCESS" '{"name":"e2e","mode":"test"}'
  expect 201 "create a test API key for $1"
  KEY=$(json secret "$BODY")
}

echo "Phase 3 E2E against $GW"

merchant "E2E Shop"; OWNER_ACCESS=$ACCESS; SHOP_KEY=$KEY
PAYMENT='{"amount":125000,"currency":"INR","payment_method":{"type":"card","token":"tok_visa_e2e"},"merchant_reference":"order-1001","metadata":{"cart":"c-77"}}'

call POST /v1/payments "$SHOP_KEY" "$PAYMENT"
expect 400 "create without Idempotency-Key is refused"; code_is IDEMPOTENCY_KEY_MISSING

call POST /v1/payments "$SHOP_KEY" "$PAYMENT" "order-1001-$RANDOM"
expect 201 "create payment with an API key"
PAY_ID=$(json id "$BODY")
[[ "$PAY_ID" == pay_* && "$(json status "$BODY")" == CREATED && "$(num amount "$BODY")" == 125000 ]] \
  && pass "  $PAY_ID is CREATED for 125000 minor units (1250.00 INR)" || fail "  unexpected body: $BODY"
[[ "$(grep -o '"livemode":[a-z]*' <<<"$BODY")" == '"livemode":false' ]] && pass "  test key -> livemode false" || fail "  livemode: $BODY"

call POST /v1/payments "$SHOP_KEY" '{"amount":12.5,"currency":"INR","payment_method":{"type":"card","token":"tok_visa"}}' "frac-$RANDOM"
expect 400 "fractional amount is rejected, not rounded"

call POST /v1/payments "$SHOP_KEY" '{"amount":100,"currency":"INR","payment_method":{"type":"card","token":"tok_4242424242424242"}}' "pan-$RANDOM"
expect 400 "a card number in the token field is rejected"
grep -q 4242424242424242 <<<"$BODY" && fail "  card number echoed back: $BODY" || pass "  card number not echoed"

call GET "/v1/payments/$PAY_ID" "$SHOP_KEY"
expect 200 "read it back with the API key"

call GET "/v1/payments/$PAY_ID" "$OWNER_ACCESS"
expect 200 "dashboard user can read it"

call POST "/v1/payments/$PAY_ID/cancel" "$OWNER_ACCESS" "" "cancel-u-$RANDOM"
expect 403 "dashboard user cannot cancel (API keys move money)"

merchant "Other Shop"; OTHER_KEY=$KEY
call GET "/v1/payments/$PAY_ID" "$OTHER_KEY"
expect 404 "another merchant cannot see it (not even that it exists)"

call POST "/v1/payments/$PAY_ID/cancel" "$SHOP_KEY" '{"cancellation_reason":"abandoned"}' "cancel-$RANDOM"
expect 200 "cancel"
[[ "$(json status "$BODY")" == CANCELLED && "$(json cancellation_reason "$BODY")" == abandoned ]] \
  && pass "  CANCELLED, reason abandoned" || fail "  unexpected body: $BODY"

call POST "/v1/payments/$PAY_ID/cancel" "$SHOP_KEY" "" "cancel-again-$RANDOM"
expect 409 "cancel again"; code_is INVALID_STATE_TRANSITION

call POST /v1/payments "" "$PAYMENT" "anon-$RANDOM"
expect 401 "no credential never reaches payment-service"

exit $FAILED
