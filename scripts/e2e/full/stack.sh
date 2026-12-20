#!/usr/bin/env bash
# The full stack for the Phase 14 suite (design §2.4, §2.5): all nine services and the webhook sample
# receiver, started from the built jars with profile "local" against Compose, with SHORTER TIMERS
# passed on the command line (nothing in application.yml changes):
#   webhook retries 1s,2s,2s (4 attempts) instead of up to 72 h; confirm shedding after 20 s of
#   stuck outbox instead of 5 min; the ledger's invariant check every 5 s instead of 60 s.
# F2 adds a second payment-service (8092) and a second gateway (8070) in front of it.
# Sourced by run.sh after lib.sh.
#
# STACK_MODE=load (Phase 15, load-tests/run.sh): none of the shorter timers, and the simulator at its
# configured latency (blueprint: 100-800 ms). JVM options come from E2E_JVM_OPTS either way.
STACK_MODE="${STACK_MODE:-e2e}"
STACK_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

# JVM options for every service: small heaps so 11 JVMs fit a 16 GB laptop or a CI runner.
JVM_OPTS=(${E2E_JVM_OPTS:--Xmx384m -XX:+UseSerialGC -XX:TieredStopAtLevel=1})
SERVICES=(simulator merchant authorization payment ledger notification reconciliation reporting gateway)
FILES_DIR="$OUT/acquirer-files"     # the bank's activity files for this run (its memory; recon reads them)

jar_of() {
  case $1 in
    simulator) echo "$ROOT/simulators/acquirer-simulator/target/acquirer-simulator-$JAR_VERSION.jar" ;;
    payment|payment-b) echo "$ROOT/services/payment-service/target/payment-service-$JAR_VERSION.jar" ;;
    gateway|gateway-b) echo "$ROOT/services/api-gateway/target/api-gateway-$JAR_VERSION.jar" ;;
    reconciliation) echo "$ROOT/services/reconciliation-service/target/reconciliation-service-$JAR_VERSION.jar" ;;
    *) echo "$ROOT/services/$1-service/target/$1-service-$JAR_VERSION.jar" ;;
  esac
}
health_of() {
  case $1 in
    simulator) echo "$SIM/actuator/health" ;;
    merchant) echo "$MERCHANT_URL/actuator/health" ;;
    authorization) echo "$AUTH_MGMT/actuator/health" ;;
    payment) echo "$PAYMENT_URL/actuator/health" ;;
    payment-b) echo "$PAYMENT_B_URL/actuator/health" ;;
    ledger) echo "$LEDGER_MGMT/actuator/health" ;;
    notification) echo "$NOTIF_MGMT/actuator/health" ;;
    reconciliation) echo "$RECON_MGMT/actuator/health" ;;
    reporting) echo "$REPORTING_MGMT/actuator/health" ;;
    gateway) echo "$GATEWAY_MGMT/actuator/health" ;;
    gateway-b) echo "$GATEWAY_B_MGMT/actuator/health" ;;
  esac
}
PAYMENT_ARGS=(--paystream.shedding.outbox-age=20s --paystream.shedding.check-interval=1s)
[[ $STACK_MODE == load ]] && PAYMENT_ARGS=()
# start_svc NAME [EXTRA_ARGS...] -> launches the jar in the background; pid in $STATE/pids/NAME
start_svc() {
  local name=$1; shift
  local args=() envs=()
  case $name in
    simulator) envs=(ACQUIRER_FILES_DIR="$FILES_DIR")
               [[ $STACK_MODE == load ]] || envs+=(ACQUIRER_LATENCY_MIN=10ms ACQUIRER_LATENCY_MAX=50ms) ;;
    payment) args=("${PAYMENT_ARGS[@]}" --paystream.outbox.instance-id="full-a-$RUN") ;;
    payment-b) envs=(SERVER_PORT=8092); args=("${PAYMENT_ARGS[@]}" --paystream.outbox.instance-id="full-b-$RUN") ;;
    ledger) args=(--paystream.ledger.invariants.interval=5s) ;;
    notification) args=(--paystream.webhooks.retry-schedule=1s,2s,2s --paystream.webhooks.jitter=0
                        --paystream.webhooks.scheduler.interval=200ms) ;;
    reconciliation) envs=(RECON_FILES_DIR="$FILES_DIR") ;;
    gateway) envs=(PASSPORT_SIGNING_JWK="$(cat "$STATE/passport.jwk")") ;;
    gateway-b) envs=(PASSPORT_SIGNING_JWK="$(cat "$STATE/passport.jwk")"
                     SERVER_PORT=8070 MANAGEMENT_PORT=8170 PAYMENT_SERVICE_URL="$PAYMENT_B_URL") ;;
  esac
  # load mode: the configured timers (only the instance id and the passport key stay)
  [[ $STACK_MODE == load && $name =~ ^(ledger|notification)$ ]] && args=()
  env ${envs[@]+"${envs[@]}"} java "${JVM_OPTS[@]}" -jar "$(jar_of "$name")" --spring.profiles.active=local \
    ${args[@]+"${args[@]}"} "$@" >>"$LOGS/$name.log" 2>&1 &
  echo $! >"$STATE/pids/$name"
}
pid_of() { cat "$STATE/pids/$1" 2>/dev/null; }
# Output captured first, then matched: under pipefail, "producer | grep -q" can fail when grep stops
# reading at its first match and the producer dies of SIGPIPE (a false result, true under "!").
is_up() { [[ $(curl -sf -m 3 "$(health_of "$1")" 2>/dev/null) == *'"UP"'* ]]; }
wait_up() { wait_until "${2:-120}" "is_up $1"; }
# stop_svc NAME [SIGNAL] -> stops it and waits until the process is gone (default TERM; KILL = crash)
stop_svc() {
  local pid; pid=$(pid_of "$1"); [[ -z $pid ]] && return 0
  kill "-${2:-TERM}" "$pid" 2>/dev/null
  wait_until 60 "! kill -0 $pid 2>/dev/null" || kill -9 "$pid" 2>/dev/null
  wait "$pid" 2>/dev/null
  rm -f "$STATE/pids/$1"
}
restart_svc() { local name=$1; shift; stop_svc "$name"; start_svc "$name" "$@"; wait_up "$name"; }

# The README's sample receiver, holding every endpoint secret this run created.
restart_receiver() {
  local pid; pid=$(pid_of receiver)
  [[ -n $pid ]] && { kill "$pid" 2>/dev/null; wait "$pid" 2>/dev/null; }
  WEBHOOK_SECRETS="$(paste -sd, "$STATE/webhook-secrets")" PORT="$RECEIVER_PORT" \
    java "$ROOT/samples/webhook-receiver/WebhookReceiver.java" >>"$LOGS/receiver.log" 2>&1 &
  echo $! >"$STATE/pids/receiver"
  wait_until 60 "curl -s -o /dev/null -m 2 '$RECEIVER/_control/received'"
}
receiver_up() { curl -s -o /dev/null -m 2 "$RECEIVER/_control/received"; }

stack_preflight() {
  local ok=0 name url
  for name in "${SERVICES[@]}"; do
    [[ -f $(jar_of "$name") ]] || { echo "not built: $(jar_of "$name") (./mvnw -B -DskipTests package)"; ok=1; }
  done
  for url in "$GW" "$GW2" "$PAYMENT_B_URL" "$RECEIVER"; do
    curl -s -o /dev/null -m 2 "$url" && { echo "already in use: $url (stop it: this suite runs its own stack)"; ok=1; }
  done
  for name in "${SERVICES[@]}"; do
    curl -s -o /dev/null -m 2 "$(health_of "$name")" && { echo "already running: $name ($(health_of "$name"))"; ok=1; }
  done
  for c in "$MYSQL" "$REDIS_CONTAINER" "$K1"; do
    container_running "$c" || { echo "container not running: $c (make up-lite)"; ok=1; }
  done
  return $ok
}

# stack_up -> starts everything at once, then waits for each (about 1-2 minutes)
stack_up() {
  mkdir -p "$FILES_DIR"; : >"$STATE/webhook-secrets"
  # One passport signing key for both gateways, as every gateway instance shares one in a deployment
  # (F2 runs two). LOCAL-ONLY, made for this run, under var/ (git-ignored).
  (umask 077; java "$STACK_DIR/PassportKey.java" >"$STATE/passport.jwk") || { fail "could not make the passport key"; return 1; }
  local name start; start=$(date +%s)
  for name in "${SERVICES[@]}"; do start_svc "$name"; done
  for name in "${SERVICES[@]}"; do
    if wait_up "$name" 180; then note "$name up"; else fail "$name did not start (log: $LOGS/$name.log)"; return 1; fi
  done
  note "stack up in $(( $(date +%s) - start )) s"
}

stack_down() {
  local f; for f in "$STATE"/pids/*; do
    [[ -e $f ]] || continue
    stop_svc "$(basename "$f")"
  done
}

# health_report -> names of services that should run and are not UP (empty = all healthy)
health_report() {
  local name down=""
  for name in "${SERVICES[@]}"; do is_up "$name" || down+="$name "; done
  receiver_up || [[ ! -s $STATE/webhook-secrets ]] || down+="receiver "
  echo "$down"
}
