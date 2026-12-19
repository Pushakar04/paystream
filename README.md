# Paystream

[![ci](../../actions/workflows/ci.yml/badge.svg)](../../actions/workflows/ci.yml)

A distributed payment processing platform built as an engineering portfolio project: idempotent payment APIs, orchestrated sagas, transactional outbox, double-entry ledger, signed webhooks and reconciliation.

**Stack:** Java 21 · Spring Boot 4.2 · Kafka 4 (KRaft) · MySQL 8.4 · Redis 7 · Testcontainers · Prometheus/Grafana · Docker · AWS

> **Status:** Phase 1 of 18 (foundation). See [PROGRESS.md](PROGRESS.md).
> **No performance claims** are made until benchmarks are recorded in `docs/benchmarks/`.

## Documentation

| Doc | |
|---|---|
| [System Design Blueprint](docs/00-system-design-blueprint.md) | Requirements, capacity estimates, HLD/LLD, events, saga, security, deployment, roadmap |
| [Phase docs](docs/phases/) | What each phase built, why, how it was tested |
| [ADRs](docs/adr/) | Architecture decision records |
| [Git workflow](docs/git-workflow.md) | Branching, commits, what (not) to push |
| [Security](docs/security/) | Threat model (STRIDE), the security checklist, and the secrets inventory (`secrets.md`) |
| [Learning notes](docs/learning/) | The concepts behind each phase, explained from first principles, with interview answers |

## Quick start (local)

Prerequisites: Java 21, Docker (Docker Desktop: give it ≥ 6 GB RAM), ~16 GB RAM machine recommended.

```bash
cp deploy/docker-compose/.env.example deploy/docker-compose/.env
```
```bash
make up          # infra with 3 Kafka brokers; or `make up-lite` for 1 broker
```
**MySQL volume created before Phase 8 (or Phase 10, 12, 12c)?** The ledger's append-only grants, notification-service's no-DELETE grants, reporting-service's append-only archive and its rebuild grants (12c) are set when the volume is first created. Apply them once to an existing volume (idempotent):
```bash
make db-grants
```
Without `make` (PowerShell), for the reporting grants (the same for `02-ledger-grants.sql` and `03-notification-grants.sql`):
```powershell
Get-Content -Raw deploy/docker-compose/mysql/init/04-reporting-grants.sql | docker compose --project-directory deploy/docker-compose -f deploy/docker-compose/compose.yml exec -T mysql sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD"'
```
```bash
make build       # format check + all tests (Testcontainers needs Docker)
```
```bash
make run-merchant   # terminal 1: merchant-service on :8081
```
```bash
make run-payment    # terminal 2: payment-service on :8082
```
```bash
make run-gateway    # terminal 3: api-gateway on :8080, the public entry point
```
```bash
make e2e            # terminal 4: payments through the authorization saga against the fake bank, incl. authorization-service killed mid-POST (Phase 7)
```
The Phase 7 check runs **its own** payment-service, authorization-service and acquirer-simulator (with short timeouts; it `kill -9`s and restarts authorization-service, about 3 minutes in all), so stop the one in terminal 2 first; merchant-service and the gateway stay up. Build everything first (`./mvnw -DskipTests install`). Earlier phases:
```bash
make e2e-06         # events through the outbox (kills its own payment-service, stops all brokers and Redis) and key revocation over Kafka (Phase 6)
```
```bash
make e2e-05         # Kafka topics + broker round trip, incl. one broker stopped (Phase 5)
```
```bash
make e2e-04         # idempotency through the gateway, incl. a Redis outage (Phase 4)
```

Without `make` (e.g. Windows):

```bash
docker compose --project-directory deploy/docker-compose -f deploy/docker-compose/compose.yml -f deploy/docker-compose/compose.kafka-cluster.yml up -d
```
```bash
./mvnw spotless:check verify
```

**Port 3306 (or 6379, 3000...) already in use?** Set e.g. `MYSQL_HOST_PORT=3307` in `deploy/docker-compose/.env`, then run services with the environment variable `DB_PORT=3307`.

| URL | What |
|---|---|
| http://localhost:8080 | **api-gateway**: the public API (`/v1/...`). Clients call this, not the services |
| http://localhost:8180/actuator/health | api-gateway health (management port, never public) |
| http://localhost:8081/actuator/health | merchant-service health |
| http://localhost:8082/actuator/health | payment-service health |
| http://localhost:8184/actuator/health | ledger-service health (`make run-ledger`). Books captures from Kafka; `GET /v1/balances` goes through the gateway (start ledger-service before checking balances) |
| http://localhost:8185/actuator/health | notification-service health (`make run-notification`). Webhook endpoints: `/v1/webhook-endpoints` through the gateway. The local profile allows `http://localhost` URLs for **test-mode** endpoints only. Since 10b it consumes `payment.events` (needs Kafka, `make up`) and POSTs signed webhooks: see [Receiving webhooks](#receiving-webhooks) |
| http://localhost:8186/actuator/health | reconciliation-service health (`make run-recon`, Phase 9). Operators: `GET`/`POST http://localhost:8186/actuator/reconciliation` (status, rescan) with an operator token: see [Operator access](#operator-access) |
| http://localhost:8187/actuator/health | reporting-service health (`make run-reporting`, Phase 12). Builds the history and summary read models from `payment.events` and `ledger.events`; through the gateway it serves `GET /v1/payments` (the list) and `GET /v1/reports/summary` (12b). Operators: `GET`/`POST http://localhost:8187/actuator/projections` with an operator token ([Operator access](#operator-access)) with `{"action":"verify"}` or `{"action":"rebuild"}` (12c; management port only, never through the gateway; run it only once every reporting instance runs 12c) |
| http://localhost:3000 | Grafana (admin / `GRAFANA_ADMIN_PASSWORD` from `.env`) → *Paystream / Service Overview* |
| http://localhost:9090 | Prometheus |
| http://localhost:8089 | Kafka UI (start with `--profile tools`) |

## Receiving webhooks

Register an endpoint (`POST /v1/webhook-endpoints`, the `secret` is shown once) and Paystream POSTs each event it subscribes to:

```
POST /your/webhook/path
Content-Type: application/json; charset=UTF-8
User-Agent: Paystream-Webhooks/1.0
Paystream-Event-Id: evt_01MA...
Paystream-Event-Type: payment.captured
Paystream-Signature: t=1734084931,v1=607cc8a1...
```

**Verify every request before trusting it:**
1. `v1` = hex HMAC-SHA256 with your secret (as UTF-8) as the key, over `t + "." + raw body`. Use the **raw bytes** you received, not JSON you parsed and re-serialized: one space changes the signature.
2. Compare in **constant time**.
3. Refuse a `t` more than 5 minutes from now, so a captured request can't be replayed later.
4. While a secret rotation overlaps, the header carries two `v1` values (new secret, old secret). Accept a match with either.

Then:
- **Deduplicate by `Paystream-Event-Id`.** Delivery is at-least-once: the same event can arrive twice.
- **Answer 2xx within 10 s** and do slow work afterwards.

Anything other than a 2xx is retried for about 3 days: 30 s, 2 m, 10 m, 30 m, 1 h, 3 h, 6 h, 12 h, 24 h, 24 h. Redirects are not followed. An endpoint that has failed for 72 h is disabled. Events can arrive out of order: `data.object_version` tells you which state of the object is newer.

Java (JDK only), from [`samples/webhook-receiver/WebhookReceiver.java`](samples/webhook-receiver/WebhookReceiver.java). `SampleReceiverTest` compiles that file, checks it against our signer and fails if this snippet drifts from it:

```java
/** A signature older or newer than this is refused: a captured request can't be replayed. */
static final long TOLERANCE_SECONDS = 300;

/**
 * True if {@code Paystream-Signature} ({@code t=<unix seconds>,v1=<hex>[,v1=<hex>]}) carries a
 * valid HMAC-SHA256 of {@code t + "." + rawBody} under one of {@code secrets}, and {@code t} is
 * within 5 minutes of now. During a rotation Paystream sends two v1 values (new and old secret):
 * any match is enough.
 */
public static boolean verify(
        String signatureHeader, byte[] rawBody, List<String> secrets, long nowSeconds) {
    if (signatureHeader == null) {
        return false;
    }
    long t = -1;
    List<String> signatures = new ArrayList<>();
    for (String part : signatureHeader.split(",")) {
        String[] kv = part.trim().split("=", 2);
        if (kv.length != 2) {
            return false;
        }
        if (kv[0].equals("t")) {
            try {
                t = Long.parseLong(kv[1]);
            } catch (NumberFormatException e) {
                return false;
            }
        } else if (kv[0].equals("v1")) {
            signatures.add(kv[1]);
        } // other schemes (v2, ...) are ignored: they may be added later
    }
    if (t < 0 || Math.abs(nowSeconds - t) > TOLERANCE_SECONDS) {
        return false;
    }
    for (String secret : secrets) {
        byte[] expected = hmacHex(secret, t, rawBody).getBytes(StandardCharsets.US_ASCII);
        for (String candidate : signatures) {
            // constant time: an attacker can't learn the signature byte by byte from timings
            if (MessageDigest.isEqual(expected, candidate.getBytes(StandardCharsets.US_ASCII))) {
                return true;
            }
        }
    }
    return false;
}

/** hex(HMAC-SHA256(key = secret as UTF-8, message = t + "." + rawBody)). */
static String hmacHex(String secret, long t, byte[] rawBody) {
    try {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((t + ".").getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(mac.doFinal(rawBody));
    } catch (Exception e) {
        throw new IllegalStateException(e);
    }
}
```

**Test vector**, to check an implementation in any language:

| | |
|---|---|
| secret | `whsec_test_secret_for_the_readme_000000000000` |
| `t` | `1734084931` |
| raw body | `{"id":"evt_01JG7A00000000000000000016","object":"event","type":"payment.captured"}` |
| expected `v1` | `607cc8a1611348c23e2b662c25849aa373838b09bfae04811af478493e59f2e4` |

The sample receiver, runnable as is:

```bash
WEBHOOK_SECRETS=whsec_your_secret java samples/webhook-receiver/WebhookReceiver.java
```

On Windows (PowerShell):

```powershell
$env:WEBHOOK_SECRETS="whsec_your_secret"; java samples/webhook-receiver/WebhookReceiver.java
```

Register `http://localhost:4242/webhooks` as a **test-mode** endpoint. Plain `http` to localhost is allowed only by the local profile, and only in test mode. Deliveries are visible in:
- `GET /v1/webhook-endpoints/{id}/deliveries`
- `GET /v1/webhook-deliveries/{id}`

A delivery can be sent again with `POST /v1/webhook-deliveries/{id}/redeliver`.

## Operator access

The ops endpoints on the management ports (`/actuator/reconciliation` on 8186, `/actuator/projections` on 8187) need an **operator token** (Phase 13). `health`, `info` and `prometheus` stay open for probes and scrapers; everything else on a management port answers 401 without a token.

- **Local profile**: the services accept a LOCAL-ONLY token. Never use it outside a laptop:

  ```powershell
  curl.exe -s -X POST http://localhost:8187/actuator/projections `
    -H "Authorization: Bearer pso_local_LOCAL-ONLY_operator_token_never_use_outside" `
    -H "Content-Type: application/json" -d '{\"action\":\"verify\"}'
  ```

- **Anywhere else**: mint a token per person and give the service only its hash:

  ```bash
  scripts/ops/new-operator-token.sh alice
  ```

  It prints `token: pso_alice_…` (give it to Alice once; never commit it, the secret scan fails on it) and `entry: alice:<sha256>`. Set `PAYSTREAM_OPERATORS` to the comma-separated entries. Removing an entry revokes that operator at the next restart. Without `PAYSTREAM_OPERATORS` no one has operator access.
- Every call except the open GETs is logged on the `paystream.audit` logger (operator, action such as `projections.rebuild`, outcome, status, client address; never the token) and counted in `paystream_ops_actions_total{action,outcome}`.
- The `local` profile runs only against this machine: if any database, Redis, Kafka, JWKS, downstream or acquirer address isn't `localhost`/`127.x`/`::1`, the service refuses to start and names the property (Phase 13b). Its LOCAL-ONLY secrets can't reach a real host.
- JSON logs (every profile except `local`) mask secrets as a safety net: `ps_test_…_[redacted]`, `rt_[redacted]`, `j[redacted]@example.com`. Seeing `[redacted]` in a log means some code logged a secret: report it.
- The gateway answers every request with `Cache-Control: no-store`, `X-Content-Type-Options: nosniff` and `Referrer-Policy: no-referrer`, and refuses bodies over 1 MB (`413 PAYLOAD_TOO_LARGE`) and headers over 16 KB (`431 REQUEST_HEADERS_TOO_LARGE`) (Phase 13c).
- `audit_events` in merchant_db and notification_db is append-only for the services' DB users. On a MySQL volume created before Phase 13c, run `make db-grants` once (or the `05-merchant-grants.sql` and `03-notification-grants.sql` lines of the `db-grants` target).
- CI builds a CycloneDX SBOM per service and checks it for known vulnerabilities (`scripts/ci/osv-scan.sh`, also weekly on `main`). To accept a finding, add it to `osv-scanner.toml` with a reason and an expiry date.
- Optional: `MANAGEMENT_SERVER_ADDRESS=127.0.0.1` keeps a management port off your network. It is not the default, because the Compose Prometheus scrapes the services through `host.docker.internal` (phase-13 §12.2).

## Repository layout

```
libs/        shared technical libraries (ids, error contract, event contracts, outbox, inbox, test containers)
services/    deployable Spring Boot services
simulators/  stand-ins for external systems (acquirer-simulator: the fake bank, port 8090)
deploy/      docker-compose (and later terraform, k8s)
observability/  prometheus + grafana dashboards as code
docs/        blueprint, phases, ADRs
```
