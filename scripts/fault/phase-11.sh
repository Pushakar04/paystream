#!/usr/bin/env bash
# Phase 11 fault-injection suite: every test tagged @Tag("fault") (docs/phases/phase-11-reliability.md
# §8, F11-a..n), and nothing else. Each one starts its own MySQL / Kafka / Redis / Toxiproxy
# containers with Testcontainers and breaks them on purpose: latency, a dead port, a reset
# connection, a paused container.
#
# Prerequisites: Docker running (Docker Desktop on Windows/macOS). Nothing else: no Compose stack.
# Then:  bash scripts/fault/phase-11.sh      (Linux/macOS, or Git Bash on Windows)
#        bash scripts/fault/phase-11.sh -o   (offline Maven, when the dependencies are cached)
#
# The same tests also run in the normal build (./mvnw verify); this runner is for running just
# them, e.g. after changing a timeout. It takes a few minutes, mostly container start-ups.
set -euo pipefail   # pipefail: a failing Maven run fails the script through the tee

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$ROOT"
MODULES="libs/paystream-outbox,libs/paystream-web-starter,services/api-gateway,services/authorization-service,services/ledger-service,services/payment-service,services/reporting-service"

echo "Phase 11 fault suite (modules: $MODULES)"
LOG="$(mktemp)"
./mvnw -B "$@" verify -pl "$MODULES" -am \
  -Dgroups=fault \
  -Dsurefire.failIfNoSpecifiedTests=false -Dfailsafe.failIfNoSpecifiedTests=false | tee "$LOG"

echo
echo "Fault test classes that ran:"
grep -a -E 'Tests run: [0-9]+, .* -- in ' "$LOG" | sed -E 's/.*Tests run: ([0-9]+), Failures: ([0-9]+), Errors: ([0-9]+).* -- in [a-z0-9.]*\.([A-Za-z0-9]+)$/  \4: \1 run, \2 failed, \3 errors/'
rm -f "$LOG"
echo "Phase 11 fault suite: passed"
