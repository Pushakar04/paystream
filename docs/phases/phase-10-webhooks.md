# Phase 10: Webhooks & notification-service

| | |
|---|---|
| **Status** | Design approved (P10-1..15, §11). 10a merged (#35, §12), 10b merged (#36, §13); **10c** in review (§14). Both exit criteria met |
| **Branch** | `phase/10-webhooks` (design), `phase/10a-endpoints`, `phase/10b-delivery`, `phase/10c-log-redelivery` |
| **Blueprint sections** | §2.1 FR-10 (webhook registration, signed delivery, retries, delivery log, manual redelivery); §2.2 NFR "first delivery attempt p95 < 5 s"; §2.3 (webhooks at-least-once, unordered); §2.4 F8 (endpoint down for hours); §5 (notification-service row); §7.2 (webhook endpoints API); §8.4 (`notification_db`); §12.6 (delivery failure and retry); §14.1 (merchant webhook: 10 s timeout, per-host bulkhead); §15 (webhook signatures, SSRF protection); ADR-011 (retries scheduled in the DB); §19.2 row 10 |
| **Exit criteria (blueprint §19.2)** | **A failing endpoint follows the retry schedule.** **A signature-verification sample is in the README.** |
| **Planned PRs** | **10a** notification-service skeleton, endpoint management API, secrets (encrypted, rotation), SSRF check at registration, gateway routes · **10b** event consumer → public events → deliveries; the delivery scheduler (lease, signed POST through an SSRF-safe client, the schedule, DEAD, auto-disable) · **10c** delivery log + manual redelivery, sample receiver + README verification, E2E, learning doc (P10-14) |
| **Headline challenges** | (1) **Internal events are not a public API**: the webhook body needs its own contract (§2.3). (2) **A webhook URL is attacker-chosen input that our servers will call**: SSRF, and DNS that changes between the check and the call (§2.7). (3) **Never hold a DB transaction across a merchant's HTTP call**, but never lose or double-send a delivery because of it (§2.5). (4) The blueprint's retry schedule **doesn't add up to its own 72 h** (§2.6). (5) One slow merchant must not delay everyone else's webhooks (§2.8) |

---

## 1. Business problem

Today a merchant learns what happened to a payment only by **polling**.

```
t0  Acme confirms pay_A                  → 202 AUTHORIZATION_PENDING
t1  the saga authorizes and captures it  (Acme isn't told)
t2  Acme polls GET /v1/payments/pay_A every 2 s, for every open order, forever
t3  Phase 9: a STUCK payment resolved from tomorrow's file is CAPTURED a day later.
    Acme stopped polling hours ago: the shoes never ship
```

Polling is wasteful for everyone and **misses late outcomes**: exactly the outcomes Phases 7–9 worked hardest to resolve (inquiries, STUCK, the reconciliation file). Every payment platform solves this with **webhooks**: Paystream calls an HTTPS URL the merchant registered and says "payment pay_A was captured".

A webhook is a promise with sharp edges:
- **It must arrive even if the merchant is down for a day.** We retry on a schedule, and the merchant can ask for a redelivery.
- **It must be provably from us.** Anyone can POST "payment captured, ship the goods" to Acme's URL, so we sign every request.
- **It may arrive twice or out of order.** We say so, and give the merchant what it needs to cope: a stable event id, a timestamp, and a version.
- **It is an outbound call to a URL a stranger typed.** It must not become a way to make our servers call `http://169.254.169.254/` (the cloud metadata service) or our own internal network.

### 1.1 What Phase 10 delivers

| In | Out (later phase) |
|---|---|
| **notification-service** (:8085 / :8185, `notification_db`), behind the gateway | — |
| `/v1/webhook-endpoints` CRUD, `rotate-secret`; up to 16 endpoints per merchant and mode | A dashboard UI (D-12: Swagger is the demo surface) |
| Signing secret: shown once, stored AES-GCM encrypted; rotation with an overlap during which both signatures are sent | KMS-managed encryption keys (Phase 15/17: AWS KMS behind the same port) |
| Public event types for payments and refunds (§2.3), fanned out to subscribed endpoints | Merchant/key events (`api_key.*`) as webhooks (nobody asked; easy to add) |
| Retries scheduled in the DB (ADR-011), ~71 h, then DEAD; auto-disable of an endpoint failing for 72 h | Email or dashboard notice when an endpoint is disabled (no email system; logged + metric) |
| SSRF guard at registration **and** at connect time; HTTPS only; no redirects | Egress through a dedicated proxy with a fixed IP for merchants' allow-lists (Phase 17) |
| Per-host concurrency limit (bulkhead) | Circuit breaker per host, tuned (Phase 11 Resilience4j) |
| Delivery log, manual redelivery | Delivery log retention and partitioning (Phase 14 performance / archival) |
| Sample receiver + README verification (**exit criterion**) | SDKs |

---

## 2. System design

### 2.1 The picture

```mermaid
flowchart LR
    PAY[payment-service] -- "payment.* / refund.*<br/>(outbox → Kafka)" --> K[(paystream.payment.events.v1)]
    K -- "group notification-service" --> C[EventConsumer]
    subgraph NS [notification-service]
        C -- "TX: inbox + webhook_event<br/>+ 1 delivery per subscribed endpoint" --> DB[(notification_db)]
        S[DeliveryScheduler] -- "claim due rows<br/>(SKIP LOCKED, lease)" --> DB
        S --> W[DeliveryWorker<br/>virtual threads,<br/>per-host limit 5]
        W -- "result: SUCCEEDED / reschedule / DEAD" --> DB
        API[Endpoints & delivery-log API] --> DB
    end
    GW[api-gateway] -- "/v1/webhook-endpoints, /v1/events,<br/>/v1/webhook-deliveries" --> API
    W -- "POST, Paystream-Signature<br/>(SSRF-checked connect)" --> M[Merchant endpoint]
```

Three independent loops, each restartable on its own:

| Loop | Input | Output | If it dies |
|---|---|---|---|
| Consumer | Kafka payment events | a `webhook_event` and its deliveries, once (inbox) | lag grows; nothing is lost (offsets) |
| Scheduler + workers | due deliveries | HTTP calls, results | due rows wait; a lease that expires sends again (at-least-once, §2.5) |
| API | merchant requests | endpoints, redeliveries | nothing else stops |

### 2.2 Challenge: why a new service (not a module in payment-service)

The blueprint planned notification-service from day one (§5). The test is whether it earns its keep:
- **Fault isolation.** Webhook I/O goes to thousands of slow, broken, hostile endpoints. In payment-service it would share the JVM, the thread budget and the DB pool with the money path. A merchant endpoint that hangs for 10 s × 5 must never slow a payment confirm.
- **Different scaling signal.** Webhooks scale on delivery backlog and lag, not on API CPU (blueprint §13).
- **Different security posture.** It is the only service that calls **user-supplied URLs**. Its egress can be locked down separately (Phase 17: only this service gets a NAT route to the internet).

So: a new service, justified by isolation, not by "microservices are nicer". It reads only Kafka events and its own DB, and calls no other Paystream service.

### 2.3 Challenge: internal events are not a public contract

Our Kafka events are **internal** (`payment.capture_pending`, `acquirer_request_id`, `aggregate_version`, envelope `causation_id`). If we posted them verbatim:
- every internal refactor would break merchants;
- internal details would leak (bank request ids, our saga steps).

**Decision (P10-2): a separate, versioned public event shape**, built from the internal event by an explicit mapper (`PublicEvents`), with its own JSON schemas in the contracts library (`public/webhooks/...`) and the same compatibility rules (P5).

```json
{
  "id": "evt_01MA18BPD9E1HT1V3JJQNYPPHR",
  "object": "event",
  "type": "payment.captured",
  "created": "2026-12-17T05:45:12.345Z",
  "livemode": false,
  "data": {
    "object": {
      "id": "pay_01MA18BPD9E1HT1V3JJQNYPPHR",
      "object": "payment",
      "status": "CAPTURED",
      "amount": 125000,
      "currency": "INR",
      "amount_captured": 125000,
      "captured_at": "2026-12-17T05:45:12.300Z"
    },
    "object_version": 4
  }
}
```

- **`id` is the internal event id.** Kafka redeliveries and our own retries carry the same id, so the merchant dedupes on it.
- **`data.object` is partial.** It holds what the event knows, with the same field names and values as `GET /v1/payments/{id}` (or `/v1/refunds/{id}`). Phase 6's events carry deltas, not snapshots. The docs say so: "for the full current state, GET the object". The alternatives are worse:
  - calling payment-service at fan-out time couples the services synchronously and returns a *newer* state than the event describes;
  - a full payment projection in notification-service duplicates payment state.
- **`object_version`** is the payment's `aggregate_version`. Webhooks are unordered (blueprint §2.3). With this field a merchant can ignore an update older than one it already applied: `payment.authorized` (v2) arriving after `payment.captured` (v4) is dropped. It costs one field and prevents a classic bug (status going backwards).

**Public event types (P10-3).** These are the outcomes a merchant acts on; transient internal states stay internal.

| Public type | From internal | Why public |
|---|---|---|
| `payment.authorized` | `payment.authorized` | MANUAL capture: the merchant may now capture |
| `payment.captured` | `payment.captured` | ship the goods |
| `payment.declined` | `payment.declined` | tell the buyer |
| `payment.failed` | `payment.failed` | same |
| `payment.cancelled` | `payment.cancelled` | incl. capture failed → cancelled (P7-7) |
| `payment.expired` | `payment.expired` | release the order |
| `payment.outcome_unknown` | `payment.outcome_unknown` | "don't ship, don't cancel yet": the next event resolves it |
| `payment.capture_failed` | `payment.capture_failed` | MANUAL capture refused |
| `refund.succeeded` | `refund.succeeded` | money went back |
| `refund.failed` | `refund.failed` | refund didn't happen; the merchant may retry |

Not public: `payment.created`, `authorization_pending`, `capture_pending`, `capture_unknown` (transient states, or the merchant's own request) and `refund.created` (the merchant's own request). Adding a type later is backwards compatible (merchants subscribe by name).

### 2.4 Fan-out at consume time

```
t0  Kafka: payment.captured evt_1 (mer_A, test)
t1  consumer TX:
      inbox(notification-service, evt_1)         → first time
      endpoints of mer_A, test mode, ENABLED, subscribed to payment.captured: whe_1, whe_2
      INSERT webhook_events(evt_1, body)          the public body, rendered once
      INSERT webhook_deliveries(evt_1, whe_1), (evt_1, whe_2): PENDING, next_attempt_at = now
    COMMIT, then commit the Kafka offset
t2  the same event redelivered → inbox: seen → nothing
```

- **The body is rendered once and stored.** Every attempt and every manual redelivery sends the same bytes. Only the timestamp and signature in the headers change.
- **Endpoints are matched when the event arrives.** An endpoint created later doesn't receive older events (Stripe behaves the same). An endpoint disabled later keeps its already-created deliveries (§2.9).
- **Mode isolation.** Test events go only to test endpoints. The envelope carries `livemode`.
- An event type that isn't public is acknowledged without DB work (as reconciliation's projection skips unknown types).

### 2.5 Challenge: never hold a transaction across a merchant's HTTP call

A delivery is "send, then record the result". If the worker held `SELECT … FOR UPDATE` across a 10 s POST, a few hanging endpoints would pin DB connections and row locks: the pool is the bulkhead, and it would be gone. The outbox relay solved the same problem in Phase 6 ("no locks across Kafka I/O"). Webhooks use the same idea: a **lease**.

```
t0  scheduler TX (short): SELECT due deliveries ORDER BY next_attempt_at LIMIT 50 FOR UPDATE SKIP LOCKED
                          UPDATE them: status IN_FLIGHT, lease_until = now + 30 s, attempts + 1
                          COMMIT                       (row locks released here)
t1  worker: POST to the endpoint (≤ 10 s), no transaction open
t2  worker TX (short): UPDATE … WHERE id = ? AND status = 'IN_FLIGHT' AND attempts = :n
                          → SUCCEEDED, or PENDING with the next time, or DEAD
                          INSERT the attempt row (status code, duration, error kind)
t3  crash between t1 and t2? at lease_until the row is due again → sent again (same event id)
```

- **SKIP LOCKED** lets several scheduler instances claim disjoint rows without waiting for each other.
- **The lease** makes a crashed worker's rows come back by themselves. The price is a possible second POST of the same event, which the merchant dedupes by event id. That is the at-least-once promise of blueprint §2.3, stated in the docs.
- **The `attempts = :n` guard** on the result write means a slow worker whose lease expired (and whose row someone else re-sent) can't overwrite the newer attempt's result.

**Latency (NFR: first attempt p95 < 5 s).** A new delivery is due at once. The scheduler polls every 500 ms and is also woken right after a consumer commit (an in-process signal, best effort). Phase 10 records `paystream.webhooks.first_attempt_delay` (event `occurred_at` → first attempt). The E2E reports what it observes on a laptop. The p95 claim is measured in Phase 15, not here.

### 2.6 Challenge: the retry schedule (blueprint §12.6 doesn't add up)

Blueprint §12.6 says "next = now + 30 s × 2^n + jitter" and lists "30 s, 1 m, 2 m, 5 m, 15 m, 1 h, 3 h, 6 h, 12 h, 24 h (about 72 h total)". These disagree with each other:
- 30 s × 2^n gives 30 s, 1 m, 2 m, 4 m, 8 m…;
- the listed delays add up to **46.4 h**, not 72 h.

**Decision (P10-6): an explicit table, not a formula**, chosen to cover ~3 days:

| After attempt | 1 | 2 | 3 | 4 | 5 | 6 | 7 | 8 | 9 | 10 | 11 |
|---|---|---|---|---|---|---|---|---|---|---|---|
| wait before the next | 30 s | 2 m | 10 m | 30 m | 1 h | 3 h | 6 h | 12 h | 24 h | 24 h | → **DEAD** |

That is 11 attempts over **70.7 h** (sum of the waits), each wait ±10 % jitter so a merchant's recovery isn't met by a synchronized burst. The table is configuration (`paystream.webhooks.retry-schedule`), so the IT and the E2E can compress it (e.g. `1s,2s,3s`), and the **exit-criterion test asserts the configured table**, attempt by attempt, with a controllable clock.

What counts as failure:
- any non-2xx (3xx included: **redirects are not followed**, §2.7), a timeout (connect 3 s, total 10 s), a refused connection or a TLS error;
- an SSRF block at connect time. It is recorded as `blocked_address`, still retried (DNS may be fixed), and **not** fetched.

A 410 Gone is treated like any failure. Some platforms disable the endpoint on 410; that would let one bad deploy at the merchant silently turn webhooks off.

### 2.7 Challenge: SSRF, and DNS that changes after the check

A merchant (or an attacker who stole an API key) registers `https://internal.example.com/`, which resolves to `10.0.3.7`: our private network. Or it registers `https://evil.example/` that resolves to a public IP at registration and to `169.254.169.254` a minute later (**DNS rebinding**). Our server would then POST into our own infrastructure.

Rules (blueprint §15, P10-7):

| Rule | Where |
|---|---|
| `https` only; no user-info (`user:pass@`); host is a DNS name or a public IP literal; length ≤ 2,048 | registration |
| Every resolved address must be public: not loopback, private (10/8, 172.16/12, 192.168/16), link-local (169.254/16, incl. cloud metadata), CGNAT (100.64/10), unspecified, multicast, broadcast, IPv6 ULA (fc00::/7), link-local (fe80::/10), and not an IPv4-mapped form of any of these | registration (fail fast: 422 `url_not_allowed`) **and at connect time** |
| **The check runs inside the HTTP client's DNS resolver**, so the address checked is the address connected to (no check-then-connect race) | send |
| Redirects are never followed | send |
| Response bodies are not read beyond 1 KB and not stored | send |

**Implementation choice (P10-8): Apache HttpClient 5 with a custom `DnsResolver`.** The JDK's `HttpClient` (used for the acquirer) has no per-client resolver hook. Validating before calling it leaves exactly the rebinding gap. HttpClient 5 calls our resolver for every new connection, and the resolver returns only validated addresses. Connection reuse is per host, and a reused connection was validated when it was opened.

**Local and E2E.** The sample receiver runs on `http://localhost`. A **local-profile-only** setting `paystream.webhooks.allow-insecure-local-urls=true` permits `http://localhost` / `127.0.0.1` / `host.docker.internal` for **test-mode endpoints only**. It logs a WARN at startup, defaults to false, and a test pins that live-mode endpoints are refused even when it is on.

### 2.8 Challenge: one slow merchant must not delay everyone

10 endpoints of one merchant hang for 10 s each. With a shared pool of 50 workers, a burst of their deliveries would occupy every worker, and everyone else's webhooks would wait.

- **Per-host concurrency limit 5** (blueprint §14.1). A worker that can't get the host's permit at once leaves the delivery for the next scheduler pass (≤ 500 ms later), without spending an attempt. A slow host slows itself, not the pool.
- **Virtual threads** for the POSTs (Java 21): waiting on I/O costs no platform thread. The limits are the semaphores, not the threads.
- Claim batches are ordered by `next_attempt_at`, so a host's backlog doesn't starve others' first attempts.
- **Circuit breaker per host: Phase 11** (Resilience4j tuning). The retry schedule already limits a dead host to 11 attempts per delivery, and the per-host limit already caps concurrency. A breaker would add "stop trying this host for a while", which matters at a scale this phase doesn't reach. Documented as a limit.

### 2.9 Endpoint lifecycle, auto-disable, redelivery

```
ENABLED ──merchant PATCH {"disabled": true}──▶ DISABLED (reason MANUAL) ──PATCH {"disabled": false}──▶ ENABLED
ENABLED ──every attempt failed for 72 h (no 2xx since failing_since)──▶ DISABLED (reason FAILING)
any     ──DELETE──▶ DELETED (row kept: the delivery log refers to it; not listed, no new deliveries)
```

- **`failing_since`** is set on the first failure after a success and cleared by any 2xx. The scheduler disables the endpoint once `failing_since` is older than 72 h. Log ERROR + counter `paystream.webhooks.endpoints.disabled{reason}`. A real system would also email the merchant; we have no email (§1.1).
- A **DISABLED** endpoint gets no new deliveries. Its pending deliveries are not sent (they go `DEAD`, reason `endpoint_disabled`) and can be redelivered once it is re-enabled.
- **Manual redelivery** (`POST /v1/webhook-deliveries/{id}/redeliver`) works on SUCCEEDED or DEAD deliveries of an ENABLED endpoint:
  - it makes the delivery due now, as one extra attempt (`redelivery = true` in the log; the column was planned as `manual`, a MySQL 8.4 keyword, §13.2);
  - it does not restart the schedule: if it fails, the delivery is DEAD again;
  - a delivery that is PENDING or IN_FLIGHT answers 409 `delivery_in_progress`.

### 2.10 Signatures and secrets

**Headers on every attempt:**
```
Content-Type: application/json
User-Agent: Paystream-Webhooks/1.0
Paystream-Event-Id: evt_01MA...
Paystream-Event-Type: payment.captured
Paystream-Signature: t=1734084931,v1=5257a8…e2
```
`v1 = hex(HMAC-SHA256(secret, t + "." + raw_body))`, as in blueprint §15. The merchant:
1. recomputes the signature over the **raw** bytes (not re-serialized JSON) and compares in constant time;
2. rejects `|now − t| > 300 s` (a captured request can't be replayed later);
3. dedupes by `Paystream-Event-Id`.

**Rotation.** `POST /v1/webhook-endpoints/{id}/rotate-secret {"expire_previous_in": "PT24H"}` (0 to 24 h, default 24 h) returns the new secret once. Until the old one expires every request carries **both** signatures: `t=…,v1=<new>,v1=<old>`. The merchant deploys the new secret without a window of failing verifications.

**Secrets at rest (P10-10):**
- A secret is `whsec_` plus 32 random bytes, base64url, shown once.
- It is stored **encrypted with AES-256-GCM**, never hashed: we need the plaintext to sign.
  - The key comes from `WEBHOOK_SECRETS_KEY` (base64, 32 bytes; `.env` locally, Secrets Manager in AWS).
  - A `key_id` column allows rotating that key later.
  - The endpoint id is bound as AAD, so a ciphertext copied onto another endpoint row doesn't decrypt.
- A leaked database dump alone doesn't reveal secrets.

### 2.11 Who may do what

| Endpoint | API key (its mode) | Dashboard user |
|---|---|---|
| create / update / delete / rotate an endpoint | ✅ (mode from the key) | OWNER, ADMIN, DEVELOPER (body states `livemode`) |
| list / get endpoints, events, deliveries | ✅ (its mode only) | all roles, both modes |
| redeliver | ✅ | OWNER, ADMIN, DEVELOPER |

- Every row is scoped by `merchant_id` from the passport. Another merchant's id answers 404, not 403, so ids can't be probed.
- **No `Idempotency-Key` on these POSTs (P10-12).** Phase 4's idempotency lives inside payment-service, not in a library. A duplicate endpoint is visible, harmless to money, capped at 16, and deletable. Extracting the library for this is not worth it now.
- **Audit log of webhook changes:** Phase 13 (security), with the rest of the audit work.

---

## 3. Technology choices

| Choice | Why | Rejected |
|---|---|---|
| Retries scheduled in MySQL (`next_attempt_at`, `FOR UPDATE SKIP LOCKED`, lease) | ADR-011: 72 h schedules, per-delivery state, manual redelivery, an audit trail | Kafka retry topics (fixed delays, partition blocking or reordering, no "redeliver this one"); a job framework (Quartz, db-scheduler: one more abstraction over the same table) |
| Apache HttpClient 5 with a validating `DnsResolver` | Closes the DNS-rebinding gap (§2.7); timeouts, no redirects, a pooling manager we control | JDK `HttpClient` (no resolver hook); Spring `RestClient` over the JDK client (same gap); WebClient/Netty (reactive stack for one client) |
| Virtual threads + semaphores (global 50, per host 5) | Blocking code that reads simply; limits are explicit | A fixed platform thread pool (threads sized by the slowest host); reactive |
| AES-256-GCM via JCA, key from the environment | Standard AEAD, no dependency | Hashing (can't sign with a hash); a vault/KMS now (Phase 15/17 behind the same `SecretCipher` port) |
| JDBC (`JdbcTemplate`) like ledger and reconciliation | Claim/lease/result are a handful of set-based statements | JPA (the lease update is not entity-shaped) |
| Public event mapper + JSON schemas in the contracts library | Same compatibility tooling as internal events (P5) | Posting internal events verbatim (§2.3) |
| Sample receiver: one JDK-only Java file (`java WebhookReceiver.java`) | Merchants can read and run it with no build; the E2E uses it, so the README sample is tested | A Spring app (heavy for a sample); a new simulator module |

---

## 4. Database design (`notification_db`)

```sql
-- V1__webhooks.sql
CREATE TABLE webhook_endpoints (
  id                     BINARY(16)    NOT NULL,                 -- UUIDv7 behind whe_
  merchant_id            BINARY(16)    NOT NULL,
  livemode               BOOLEAN       NOT NULL,
  url                    VARCHAR(2048) NOT NULL,
  description            VARCHAR(255)  NULL,
  enabled_events         JSON          NOT NULL,                 -- ["payment.captured", ...] or ["*"]
  status                 VARCHAR(16)   NOT NULL,                 -- ENABLED | DISABLED | DELETED
  disabled_reason        VARCHAR(16)   NULL,                     -- MANUAL | FAILING
  secret_ciphertext      VARBINARY(128) NOT NULL,                -- AES-GCM(nonce ‖ ct ‖ tag), AAD = id
  secret_key_id          VARCHAR(16)   NOT NULL,
  previous_ciphertext    VARBINARY(128) NULL,                    -- during rotation only
  previous_expires_at    DATETIME(6)   NULL,
  failing_since          DATETIME(6)   NULL,
  created_at             DATETIME(6)   NOT NULL,
  updated_at             DATETIME(6)   NOT NULL,
  version                INT           NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  KEY ix_endpoints_fanout (merchant_id, livemode, status),
  CONSTRAINT chk_endpoint_status CHECK (status IN ('ENABLED', 'DISABLED', 'DELETED')),
  CONSTRAINT chk_endpoint_disabled CHECK ((status = 'DISABLED') = (disabled_reason IS NOT NULL)),
  CONSTRAINT chk_endpoint_rotation CHECK ((previous_ciphertext IS NULL) = (previous_expires_at IS NULL))
);

-- One row per public event, the body rendered once (§2.4).
CREATE TABLE webhook_events (
  id           BINARY(16)   NOT NULL,                  -- the internal event id (evt_)
  merchant_id  BINARY(16)   NOT NULL,
  livemode     BOOLEAN      NOT NULL,
  type         VARCHAR(64)  NOT NULL,
  object_id    VARCHAR(40)  NOT NULL,                  -- pay_... / re_...
  body         MEDIUMBLOB   NOT NULL,                  -- the exact bytes we sign and send
  created_at   DATETIME(6)  NOT NULL,                  -- the event's occurred_at
  PRIMARY KEY (id),
  KEY ix_events_merchant (merchant_id, livemode, created_at)
);

CREATE TABLE webhook_deliveries (
  id               BINARY(16)   NOT NULL,              -- UUIDv7 behind whd_
  event_id         BINARY(16)   NOT NULL,
  endpoint_id      BINARY(16)   NOT NULL,
  status           VARCHAR(16)  NOT NULL,              -- PENDING | IN_FLIGHT | SUCCEEDED | DEAD
  attempts         INT          NOT NULL DEFAULT 0,
  next_attempt_at  DATETIME(6)  NULL,                  -- PENDING only
  lease_until      DATETIME(6)  NULL,                  -- IN_FLIGHT only
  dead_reason      VARCHAR(32)  NULL,                  -- schedule_exhausted | endpoint_disabled | ...
  created_at       DATETIME(6)  NOT NULL,
  completed_at     DATETIME(6)  NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_delivery (event_id, endpoint_id),      -- one delivery per event and endpoint
  KEY ix_deliveries_due (status, next_attempt_at),     -- the scheduler's claim
  KEY ix_deliveries_lease (status, lease_until),       -- expired leases
  CONSTRAINT fk_delivery_event FOREIGN KEY (event_id) REFERENCES webhook_events (id),
  CONSTRAINT fk_delivery_endpoint FOREIGN KEY (endpoint_id) REFERENCES webhook_endpoints (id),
  CONSTRAINT chk_delivery_status CHECK (status IN ('PENDING', 'IN_FLIGHT', 'SUCCEEDED', 'DEAD')),
  CONSTRAINT chk_delivery_due CHECK ((status = 'PENDING') = (next_attempt_at IS NOT NULL)),
  CONSTRAINT chk_delivery_lease CHECK ((status = 'IN_FLIGHT') = (lease_until IS NOT NULL))
);

CREATE TABLE webhook_delivery_attempts (
  delivery_id   BINARY(16)   NOT NULL,
  attempt       INT          NOT NULL,
  redelivery    BOOLEAN      NOT NULL,   -- planned as `manual` (a MySQL 8.4 keyword, §13.2)
  started_at    DATETIME(6)  NOT NULL,
  duration_ms   INT          NOT NULL,
  status_code   SMALLINT     NULL,                     -- NULL: no HTTP response
  error_kind    VARCHAR(32)  NULL,                     -- timeout | connect | tls | blocked_address | http_status
  PRIMARY KEY (delivery_id, attempt),
  CONSTRAINT fk_attempt_delivery FOREIGN KEY (delivery_id) REFERENCES webhook_deliveries (id)
);
-- V2__inbox.sql: copied verbatim from paystream-inbox (as every consumer).
```

- **No outbox.** notification-service publishes no events. Its output is HTTP, recorded in its own tables.
- **No response bodies stored** (P10-11). They can contain the merchant's customer data, they grow the table, and status code, duration and error kind are what debugging needs. Merchants log their side.
- **Grants:** `notification_app` gets SELECT, INSERT, UPDATE on all four tables and no DELETE. Deleting an endpoint is a status change, and purging old deliveries is a Phase 14 job with its own grant.
- **Volume** (blueprint §3 at 1 M payers): ~2 webhooks per payment × 1–2 endpoints → a few rows per payment, ~2.6 KB. Retention and monthly partitioning of `webhook_deliveries` come in Phase 14. Here: indexes for the claim and the merchant views.

---

## 5. Contracts

### 5.1 API (through the gateway, P10-13)

| Method | Path | Notes |
|---|---|---|
| POST | `/v1/webhook-endpoints` | `{url, description?, enabled_events[], livemode? (users only)}` → 201 with `secret` (once) |
| GET | `/v1/webhook-endpoints` | cursor-paginated (`limit`, `starting_after`) |
| GET / PATCH / DELETE | `/v1/webhook-endpoints/{whe_}` | PATCH: `url`, `description`, `enabled_events`, `disabled` |
| POST | `/v1/webhook-endpoints/{whe_}/rotate-secret` | `{expire_previous_in?}` → 200 with the new `secret` (once) |
| GET | `/v1/events/{evt_}` | the public body as sent |
| GET | `/v1/events/{evt_}/deliveries` | per endpoint: status, attempts, last status code, next attempt |
| GET | `/v1/webhook-endpoints/{whe_}/deliveries` | the endpoint's log, newest first, cursor-paginated, `status=` filter |
| POST | `/v1/webhook-deliveries/{whd_}/redeliver` | 202; 409 `delivery_in_progress`; 409 `endpoint_disabled` |

New error codes: `url_not_allowed` (422), `endpoint_limit_reached` (409), `unknown_event_type` (422), `delivery_in_progress` (409), `endpoint_disabled` (409). New public id prefix: `whd` (webhook delivery). `whe` is already reserved in `IdPrefix`.

### 5.2 Public events (new, in the contracts library, separate from internal events)

`public/webhooks/schemas/<type>/v1/r1.json` for the 10 types of §2.3, plus the common `event` envelope. They are locked in `schemas.lock` like internal schemas: released files are never edited.

### 5.3 Configuration

```yaml
paystream:
  webhooks:
    retry-schedule: 30s, 2m, 10m, 30m, 1h, 3h, 6h, 12h, 24h, 24h   # 11 attempts, ~71 h (§2.6)
    jitter: 0.1
    disable-after: 72h                  # failing continuously (§2.9)
    max-endpoints: 16                   # per merchant and mode
    http: { connect-timeout: 3s, timeout: 10s, per-host: 5, total: 50 }
    scheduler: { enabled: true, interval: 500ms, batch: 50, lease: 30s }
    allow-insecure-local-urls: false    # local profile: true (test mode only, §2.7)
    secrets-key: ${WEBHOOK_SECRETS_KEY}   # no default: a missing key fails startup
```

---

## 6. Flows

### 6.1 Happy path

```mermaid
sequenceDiagram
    participant P as payment-service
    participant K as Kafka
    participant N as notification-service
    participant DB as notification_db
    participant M as Merchant
    P->>K: payment.captured evt_1 (outbox)
    K->>N: evt_1
    N->>DB: TX inbox + webhook_event(evt_1, body) + delivery(evt_1, whe_1) PENDING now
    N->>DB: scheduler: claim (SKIP LOCKED) → IN_FLIGHT, lease 30 s, attempts 1
    N->>M: POST body, Paystream-Signature t,v1
    M-->>N: 200
    N->>DB: SUCCEEDED, attempt 1 (200, 84 ms)
```

### 6.2 Endpoint down for a day (F8, exit criterion)

```
t0        attempt 1 → 503        next ≈ t0 + 30 s
t0+30s    attempt 2 → timeout    next ≈ + 2 m
…         attempts 3..10 fail on the table of §2.6
t0+70.7h  attempt 11 fails       → DEAD (schedule_exhausted)
t0+72h    no 2xx since t0        → endpoint DISABLED (FAILING), metric + ERROR log
later     merchant fixes it, PATCH disabled=false, redelivers the DEAD deliveries from the log
```

### 6.3 Worker crash mid-send

```
t0  claimed: IN_FLIGHT, lease_until t0+30s, attempts 3
t1  POST sent, the merchant answers 200 … the worker JVM dies before recording it
t2  t0+30s: lease expired → claimed again, attempts 4 → POST again (same evt id, new t and v1)
t3  the merchant sees evt_1 twice, dedupes by Paystream-Event-Id → no double shipment
```

---

## 7. Code structure

```
services/notification-service/src/main/java/com/paystream/notification/
  api/            EndpointController, EventController, DeliveryController, Dtos   (thin)
  endpoint/       EndpointService (rules, limits, rotation), UrlPolicy (pure: syntax + address rules)
  secret/         SecretCipher (AES-GCM port + JCA impl), Secrets (generate whsec_)
  event/          EventConsumer (inbox), PublicEvents (pure mapper internal → public body), FanOut
  delivery/       DeliveryScheduler (claim/lease), DeliveryWorker, RetrySchedule (pure),
                  Signer (pure), SafeDnsResolver, WebhookHttpClient, HostLimiter
  infrastructure/ repositories (JDBC), KafkaConfig, ServiceConfig
samples/webhooks/WebhookReceiver.java       JDK-only receiver: verify, dedupe, optional failure mode
```
Business rules are in pure classes (`UrlPolicy`, `RetrySchedule`, `Signer`, `PublicEvents`), and controllers only map HTTP. The gateway gets three routes; payment-service is unchanged.

---

## 8. Test plan

| Level | What | Exit criterion? |
|---|---|---|
| Unit | `RetrySchedule` (table, jitter bounds, DEAD after the last); `Signer` against **fixed test vectors** (published in the README); `UrlPolicy` (every blocked range incl. IPv4-mapped IPv6, user-info, http, local-profile exception); `PublicEvents` (each public type, partial object, `object_version`; non-public types skipped) | |
| Property (jqwik) | `UrlPolicy`: any address in a blocked CIDR is refused, in any textual form | |
| Contract | public schemas + samples, `schemas.lock`, compatibility | |
| IT (MySQL) | claim with two schedulers concurrently → each delivery claimed once; lease expiry → re-claimed; stale result write ignored (`attempts` guard); secret encrypt/decrypt + AAD binding | |
| **IT (MySQL + stub server)** | **an endpoint answering 503 follows the configured schedule attempt by attempt (controllable clock), then DEAD; auto-disable after `disable-after`**; success; redirect = failure; slow host doesn't block another host (per-host limit); rebinding: resolver returns 127.0.0.1 at send → `blocked_address`, no connection | **Yes: failing endpoint follows the schedule** |
| IT (Kafka) | consumer: event → one webhook_event + deliveries for subscribed endpoints of the right mode; redelivered event → nothing new | |
| IT (API) | CRUD, limits, roles, mode isolation, 404 across merchants, rotation (both signatures until expiry), redelivery states | |
| **E2E** `scripts/e2e/phase-10.sh` | Compose + the sample receiver: register an endpoint; a payment → `payment.captured` verified by the sample (signature, timestamp); receiver fails the next N → retries on a compressed schedule → delivered; receiver down → DEAD → redeliver; rotation: the sample accepts both secrets; an SSRF URL refused | **Both** (README sample exercised) |

---

## 9. Failure scenarios

| # | Scenario | Behaviour | Test |
|---|---|---|---|
| F10-a | Merchant endpoint down for hours (blueprint F8) | schedule (§2.6), DEAD, auto-disable at 72 h, manual redelivery | IT, E2E |
| F10-b | Worker crashes after the POST, before recording it | lease expires, sent again, merchant dedupes by event id | IT |
| F10-c | Two scheduler instances | `SKIP LOCKED`: disjoint claims; no double send from the claim itself | IT |
| F10-d | Endpoint hangs 10 s on every call | per-host limit 5; other hosts unaffected | IT |
| F10-e | URL resolves to a private/metadata address (at registration or later) | 422 at registration; `blocked_address` at send, no connection | unit, IT |
| F10-f | Endpoint answers 301 to another URL | failure, not followed | IT |
| F10-g | Same Kafka event twice | inbox: one webhook_event, one delivery per endpoint | IT |
| F10-h | Events arrive out of order (captured before authorized) | both delivered; `object_version` lets the merchant drop the older | unit (mapper), docs |
| F10-i | notification-service down for an hour | Kafka lag; on restart deliveries are created and sent; payments unaffected | E2E (optional) |
| F10-j | `WEBHOOK_SECRETS_KEY` missing or wrong | startup fails (missing); decrypt fails (wrong) → delivery not sent, ERROR, counted, retried | IT |
| F10-k | Merchant leaks its secret | rotate with `expire_previous_in: 0` | IT |
| F10-l | Database dump stolen | secrets encrypted; the key isn't in the DB | design |
| **Real-world limits** | Merchants allow-list our egress IPs (Phase 17: fixed NAT IP); mTLS to endpoints; per-merchant delivery quotas | documented only | — |

---

## 10. Learning topics (→ `docs/learning/phase-10-concepts.md`, written with 10c)

At-least-once delivery and why the receiver must be idempotent · HMAC signatures, timestamps and replay windows · constant-time comparison · secret rotation with overlap · encryption vs hashing (why secrets here are encrypted) · SSRF and DNS rebinding (check what you connect to) · leases vs locks across I/O · `FOR UPDATE SKIP LOCKED` as a work queue · backoff schedules and jitter · bulkheads per downstream · public contracts vs internal events · thin events and versions for out-of-order delivery.

---

## 11. Decisions (for approval)

| # | Decision | Recommendation |
|---|---|---|
| **P10-1** | New **notification-service** (:8085 / :8185, `notification_db`), consuming `paystream.payment.events.v1` (group `notification-service`, inbox); calls no Paystream service | **Yes** (§2.2) |
| **P10-2** | Public webhook body is its **own versioned contract** (mapper + schemas), not the internal event; `data.object` is partial (same fields as the GET), plus `object_version` | **Yes** (§2.3) |
| **P10-3** | 10 public types: `payment.{authorized, captured, declined, failed, cancelled, expired, outcome_unknown, capture_failed}`, `refund.{succeeded, failed}`; subscribe by list or `*` | **Yes** (§2.3) |
| **P10-4** | Fan-out at consume time; body rendered once and stored; only endpoints existing and ENABLED then receive it; test/live isolated | **Yes** (§2.4) |
| **P10-5** | DB-scheduled delivery with claim (`SKIP LOCKED`) + 30 s lease + `attempts` guard; no transaction across HTTP; at-least-once stated to merchants | **Yes** (§2.5) |
| **P10-6** | Retry **table** 30 s, 2 m, 10 m, 30 m, 1 h, 3 h, 6 h, 12 h, 24 h, 24 h (11 attempts, ~71 h), ±10 % jitter, then DEAD; configurable. **Corrects blueprint §12.6** (its list sums to 46 h, its formula disagrees with its list) | **Yes** (§2.6) |
| **P10-7** | SSRF rules of §2.7 at registration and at connect; https only; no redirects; local-profile exception for test-mode `localhost` endpoints only | **Yes** (§2.7) |
| **P10-8** | Apache HttpClient 5 with a validating `DnsResolver` (the checked address is the connected one) | **Yes** (§2.7, §3) |
| **P10-9** | Bulkhead: per-host limit 5, total 50, virtual threads; **circuit breaker per host deferred to Phase 11** | **Yes** (§2.8) |
| **P10-10** | Secrets `whsec_…`, shown once, AES-256-GCM at rest (key from env, `key_id`, AAD = endpoint id); rotation with ≤ 24 h overlap, both `v1` signatures sent | **Yes** (§2.10) |
| **P10-11** | Attempt log keeps status code, duration and error kind; **no response bodies** | **Yes** (§4) |
| **P10-12** | API keys (their mode) and dashboard users (OWNER/ADMIN/DEVELOPER write, all read); 404 across merchants; **no `Idempotency-Key`** on these POSTs; audit log → Phase 13 | **Yes** (§2.11) |
| **P10-13** | Gateway routes `/v1/webhook-endpoints/**`, `/v1/events/**`, `/v1/webhook-deliveries/**`; new prefix `whd` | **Yes** (§5.1) |
| **P10-14** | PR split: **10a** service + endpoint API + secrets + URL policy + gateway · **10b** consumer, public events, scheduler/worker, signing, schedule, auto-disable · **10c** delivery log + redelivery, sample receiver + README, E2E, learning doc | **Yes** |
| **P10-15** | **Drop "non-blocking retry topics"** from Phase 10 (blueprint §19.2 row 6 deferred them here). No consumer needs them: the notification consumer's failures are a transient DB (blocking retry is correct, order kept) or poison (DLT). Webhook retries are in the DB (ADR-011). Back to the backlog until a consumer needs them | **Yes** |

### 11.1 Corrections to earlier docs (in this PR)

- **Blueprint §12.6**: the schedule and its total (P10-6).
- **`docs/learning/phase-09-concepts.md` §12** said "a merchant who was paid out (Phase 10)". Payouts are **not** in the roadmap (phase-08 §2.9, blueprint §2 out of scope); Phase 10 is webhooks. Corrected to "a merchant whose balance was already paid out (payouts are outside this roadmap)".

---

## 12. Implementation notes (PR 10a: notification-service, endpoint API, secrets, URL policy)

### 12.1 What was built

| Part | Where | Notes |
|---|---|---|
| Service | `services/notification-service` (:8085 / :8185, `notification_db`) | Web, security starter (passports), JDBC, Flyway. No Kafka yet: the consumer, inbox and HTTP client come in 10b. `make run-notification` |
| Schema | `V1__webhook_endpoints.sql` | `webhook_endpoints` as in §4, plus `previous_key_id` (the previous secret may have been encrypted with another key) and CHECKs: status ↔ `disabled_reason`, rotation columns null together, `enabled_events` a non-empty JSON array |
| Grants | `deploy/docker-compose/mysql/init/03-notification-grants.sql` | `notification_app`: SELECT, INSERT, UPDATE; **no DELETE**. `make db-grants` now applies 02 and 03 to an existing volume |
| Secrets | `secret/Secrets`, `secret/SecretCipher` | `whsec_` + 32 random bytes (base64url). AES-256-GCM, 12-byte random nonce, 128-bit tag, **AAD = endpoint id**, `key_id` stored per ciphertext. A missing or non-32-byte key fails startup |
| URL policy | `endpoint/UrlPolicy` (pure), `endpoint/AddressResolver` (port) | Syntax (https, absolute, host, no `user:pass@`, no fragment, ≤ 2,048) then **every** resolved address must be public (§2.7 list + reserved/documentation ranges, NAT64 and 6to4 forms). `isPublic(InetAddress)` is public so 10b's DNS resolver calls the same rule |
| Event types | `endpoint/EventTypes` | The 10 public types + `*` (alone). Duplicates removed, order kept |
| Rules | `endpoint/EndpointService` | Roles, modes, limit, PATCH, DELETE (status), rotation. Controllers only map HTTP |
| Store | `infrastructure/EndpointStore` (JdbcTemplate) | Every read scoped by `merchant_id`; updates optimistic on `version` (lost update → 409 `CONCURRENT_MODIFICATION`) |
| API | `api/EndpointController`, `api/Dtos` | `POST/GET /v1/webhook-endpoints`, `GET/PATCH/DELETE /v1/webhook-endpoints/{whe_}`, `POST …/{whe_}/rotate-secret`. Secret in the create/rotate response only, with `Cache-Control: no-store` |
| Errors | `ErrorCode` | `URL_NOT_ALLOWED` 422, `UNKNOWN_EVENT_TYPE` 422, `ENDPOINT_LIMIT_REACHED` 409 (10b/10c add `DELIVERY_IN_PROGRESS`, `ENDPOINT_DISABLED`) |
| Gateway | `RoutesConfig` route `webhooks`, `GatewayProperties.notificationServiceUrl` | `/v1/webhook-endpoints`, `/v1/webhook-endpoints/**`, `/v1/events/**`, `/v1/webhook-deliveries/**`; PROTECTED; own rate-limit bucket `webhooks` (20, 10/s). `NOTIFICATION_SERVICE_URL` (local: `http://localhost:8085`) |

**Wire format** (snake_case):

```json
{ "id": "whe_01MA…", "object": "webhook_endpoint", "livemode": false,
  "url": "https://hooks.example.com/paystream", "description": "orders service",
  "enabled_events": ["payment.captured", "refund.succeeded"],
  "status": "enabled", "disabled_reason": null,
  "previous_secret_expires_at": null, "created_at": "2026-12-17T07:27:31.120Z",
  "secret": "whsec_…" }            ← create and rotate-secret only
```

### 12.2 Changes from the design (and why)

1. **V1 holds only `webhook_endpoints` (§4 had one V1 with four tables).** Events, deliveries, attempts and the inbox arrive in 10b's migrations next to the code that writes them, as in 9a ("no column it doesn't use"). The §4 DDL is still the plan for those tables.
2. **The endpoint list is not paginated (§5.1 said cursor-paginated).** At most 16 endpoints per mode (32 per merchant): one page always holds them all. The response is already `{"object":"list","data":[…]}`, so adding `has_more`/`starting_after` later is not a breaking change. The **delivery** log (10c) is paginated, as designed.
3. **Users list both modes; `?livemode=` filters.** §2.11 said "all roles, both modes". An API key sees only its mode, and `?livemode=` of the other mode is 403 `MODE_MISMATCH` (as asking for the other mode on create).
4. **`previous_key_id` column added.** Without it, a key rotation (Phase 15/17) during a secret-rotation overlap would leave the previous secret unreadable.
5. **A malformed endpoint id is 404**, unlike payments/refunds (400 since Phase 3): §2.11 says ids must not be probe-able, and "not yours", "deleted" and "garbage" all look the same.
6. **Rotating during an overlap drops the oldest secret.** At most two secrets sign at any time (current + previous); `PT0S` drops the previous at once. Allowed range `PT0S`…`PT24H` (`max-rotation-overlap`), default 24 h; otherwise 400.
7. **Live endpoints are not checked against the merchant's live-mode status.** notification-service doesn't know it, and a live endpoint of a merchant without live mode never receives anything (no live events exist). A live API key can only exist once live mode is enabled anyway.

### 12.3 Design points worth knowing

- **One rejection message for "private" and "doesn't resolve".** Otherwise the API becomes an oracle: an attacker registers `https://db-1.internal.corp/` and learns from the message whether that name exists inside our network.
- **IPv6 forms of IPv4 addresses.** `::ffff:127.0.0.1`, `64:ff9b::a00:1` (NAT64) and `2002:a00:1::` (6to4) all lead to a private IPv4 address; the policy unwraps the embedded address and checks it. Java turns `::ffff:a.b.c.d` text into an `Inet4Address`, but a resolver can return an `Inet6Address` with the same bytes, so both paths are checked (the property test builds `Inet6Address` explicitly).
- **The endpoint limit is a soft limit.** Two concurrent creates at 15 can both see 15 and both insert (17 rows). Preventing it needs a lock on a parent row that this service doesn't have; the extra endpoint is harmless (no money moves, deletable) and the limit exists to bound fan-out, not as a security boundary. Documented, not fixed.
- **No `Idempotency-Key`** (P10-12): a retried create gives a second endpoint with its own secret; the merchant deletes one.

### 12.4 Evidence

- **Unit (88):**
  - `UrlPolicyTest` (73 incl. parameterized): 19 refused URLs (http, credentials, fragment, relative, private, metadata, mixed public+private resolution, unresolvable, IP literals incl. `[::ffff:127.0.0.1]`, `localhost`), same message for private/unresolvable, the local exception (test mode only, http/https on `localhost`/`127.0.0.1`/`host.docker.internal`, never live, never other private hosts), 35 blocked and 15 public addresses at the range edges (e.g. 100.63.255.255 public, 100.64.0.1 blocked).
  - `UrlPolicyPropertyTest` (jqwik): 2,000 random addresses inside every blocked IPv4 range, each as IPv4, IPv4-mapped, NAT64 and 6to4 → all refused; 1,000 random IPv6 in fc00::/7, fe80::/10, fec0::/10, ff00::/8 → refused; 1,000 random IPv4 → public exactly when outside every range, in both forms.
  - `SecretCipherTest` (7): round trip, fresh nonce, ciphertext moved to another endpoint fails (AAD), one flipped bit fails, another key / key id fails, missing or 16-byte key fails at startup, secret format.
  - `EventTypesTest` (5).
- **IT against MySQL (17):**
  - `EndpointApiIT` (13): create (201, `Location`, `no-store`, secret once, stored encrypted and decryptable only with this endpoint id); SSRF URLs refused with nothing stored; localhost test-only; unknown types; limit 16 per mode, other mode separate, deleted ones don't count; mode isolation for keys and `MODE_MISMATCH`; users list both modes and must state `livemode` on create; roles (VIEWER reads only; OWNER/ADMIN/DEVELOPER write; no passport 401; anonymous/service 403); 404 for another merchant's id on every verb, for `whe_nope` and for a `pay_` id; PATCH (disable → `manual`, re-enable, url/description/events, SSRF on URL change leaves the row unchanged, empty description clears); re-enabling a FAILING endpoint clears `failing_since`; DELETE keeps the row as DELETED and hides it; rotation (both secrets decryptable during the overlap, a second rotation drops the oldest, `PT0S`, bad durations 400); a stale write loses (`version`).
  - `NotificationGrantsIT` (4): real init scripts; `notification_app` SELECT/INSERT/UPDATE yes, DELETE denied (1142), no DDL, no other schema; CHECKs refuse DISABLED without a reason and an empty event list; re-running 03 is idempotent.
- **Gateway:** `ApiKeyGatewayIT.webhookPathsAreRoutedWithAPassport`: the four path shapes reach notification-service with a passport carrying the merchant; no credential → 401.
- **Mutations** (each applied, run, caught, reverted):

  | Mutation | Caught by |
  |---|---|
  | M1 drop the CGNAT range (100.64/10) | `UrlPolicyPropertyTest.everyFormOfABlockedAddressIsRefused` |
  | M2 local exception also for live mode | `UrlPolicyTest.theLocalExceptionIsForTestModeOnly` |
  | M3 trust IPv4-mapped IPv6 without unwrapping | `UrlPolicyPropertyTest` (both properties) |
  | M4 encrypt without AAD | `SecretCipherTest.roundTrip` |
  | M5 API keys see endpoints of the other mode | `EndpointApiIT.anApiKeySeesOnlyItsModeAndUsersChooseTheMode` |
  | M6 re-enable keeps `failing_since` | `EndpointApiIT.reEnablingAFailingEndpointClearsFailingSince` |
- **Full build:** BUILD SUCCESS, 1,445 tests (1,339 at `phase-09`).
- **Found by the tests:** `cond ? boolean : Boolean` unboxed a null `livemode` (a user listing both modes) → NPE → 500. Rewritten without the ternary.

## 13. Implementation notes (PR 10b: public events, fan-out, the delivery scheduler)

### 13.1 What was built

| Part | Where | Notes |
|---|---|---|
| Public contract | `libs/paystream-event-contracts`: `paystream-events/public/schemas/<type>/v1/r1.json` + `public/samples/…` (10 types, 14 samples), in `schemas.lock` | `{id evt_, object "event", type, created, livemode, data{object, object_version}}`. `data.object` is a payment (`id, object, status, amount, currency` + per-type fields) or a refund (`id re_, payment_id, amount, currency, status`). `PublicWebhookContractsTest`: schemas valid, samples valid, each sample matches its internal sample, **no internal field names** (`producer`, `correlation_id`, `acquirer_request_id`, …) |
| Mapper | `event/PublicEvents` (pure) | Internal envelope → public body bytes, rendered once. `PublicEventsTest`: for every public sample, mapping the paired **internal** sample gives exactly those bytes (samples written independently, in Python) |
| Consumer | `messaging/PaymentEventsListener`, `KafkaConfig` | Group `notification-service` on `payment.events`; RECORD ack; transient DB errors retried forever, anything else → `payment.events.notification-service.dlt` (same pattern as the ledger). Internal-only types are skipped (counter) |
| Fan-out | `event/FanOut` | One transaction: inbox record, event row, one PENDING delivery per **enabled** subscribed endpoint of the same merchant **and mode**; wakes the scheduler after commit |
| Schema | `V2__inbox.sql` (verbatim `inbox.sql`), `V3__webhook_deliveries.sql` | `webhook_events`, `webhook_deliveries`, `webhook_delivery_attempts` as §4, with CHECKs tying `status` to its columns, + `ix_endpoints_failing` |
| Scheduler | `delivery/DeliveryScheduler` | Every 500 ms or on wake: auto-disable; then in **one short transaction**: expired leases (`lease_expired` attempt row; reclaimed, or DEAD if it was the last) and due rows `FOR UPDATE SKIP LOCKED` → IN_FLIGHT, `attempts + 1`, lease 30 s. Commits **before** any HTTP call; the POSTs run on virtual threads |
| Worker | `delivery/DeliveryWorker` | Reads the job (guarded by `attempts`), signs, POSTs with no transaction open, records the result in a short transaction **guarded by `status = IN_FLIGHT AND attempts = n`** (a stale worker writes nothing), updates `failing_since` |
| Retry | `delivery/RetrySchedule` | The §2.6 table from config, ±10 % jitter; 11 attempts, 70 h 42 m 30 s |
| Signature | `delivery/Signer` | `Paystream-Signature: t=<unix s>,v1=<hex HMAC-SHA256(secret, t + "." + body)>[,v1=<previous secret>]`. Test vectors computed in Python |
| HTTP | `delivery/WebhookHttpClient`, `delivery/SafeDnsResolver` | Apache HttpClient 5: **the SSRF check is the client's DNS resolver** (same rule as registration); no redirects, retries, cookies, compression, or JVM proxy; total deadline 10 s; reads ≤ 1 KB. A second client with the local exception exists only when `allow-insecure-local-urls` is on |
| Per-host limit | `delivery/HostLimiter` | 5 per host, 50 in total; no permit → the claim is given back (`attempts - 1`), no attempt spent |
| Ids | `IdPrefix.WEBHOOK_DELIVERY` (`whd_`) | Used in logs now, in the API in 10c |

**Metrics:** `paystream.webhooks.events{type}`, `…deliveries.created`, `…attempts{outcome,error}`, `…first_attempt_delay` (timer: the NFR "p95 < 5 s" is measured from here, no claim made yet), `…leases_expired`, `…host_limited`, `…endpoints.disabled{reason}`, `paystream.consumer.dlt`.

### 13.2 Changes from the design (and why)

1. **Two migrations, V2 inbox and V3 deliveries.** The inbox DDL is copied verbatim from the library (the ledger's `InboxMigrationTest` pattern); keeping it its own file keeps that comparison trivial.
2. **Events no endpoint subscribes to are not stored** (§2.4 stored every public event). Nothing would send them or show them; the inbox still records them, so a redelivered Kafka message is still a no-op. An endpoint created later doesn't get older events anyway (§2.4).
3. **`received_at` on `webhook_events`** (when we consumed it, vs `created_at`, when it happened): the gap is the consumer lag, useful for the first-attempt NFR.
4. **Disabled/deleted endpoints: their deliveries go DEAD when they come due**, not in a sweep when the endpoint is disabled. A sweep would lock delivery rows from the endpoint API's transaction (cross-table locks with the scheduler). The result is the same: nothing is sent, `dead_reason` `endpoint_disabled`/`endpoint_deleted`, an attempt row with the same `error_kind`, and `failing_since` untouched (not the merchant's failure).
5. **`manual` → `redelivery`** in `webhook_delivery_attempts`: `MANUAL` is a keyword in MySQL 8.4 (Flyway failed on it). Found by the first IT run.
6. **`failing_since` is not part of the endpoint PATCH** (it was a plain column write in 10a). The worker sets it without bumping `version`, so a PATCH that read the row before would write the old `NULL` back: a lost update that would keep a dead endpoint from ever being auto-disabled. Now `failing_since = IF(:reEnable, NULL, failing_since)`.
7. **`notification_app` gets DELETE on `processed_events` only** (the inbox purge, as the ledger). Every other table is still no-DELETE; `NotificationGrantsIT` checks both.
8. **Extra CHECKs and an index**: PENDING ↔ `next_attempt_at`, IN_FLIGHT ↔ `lease_until`, DEAD ↔ `dead_reason`, done ↔ `completed_at`, `attempts ≥ 0`; `ix_endpoints_failing (status, failing_since)` for the auto-disable scan.

### 13.3 Design points worth knowing

- **All time comes from the application clock**, passed into SQL as `now` (never `NOW()` in a comparison). That is what lets the exit-criterion IT run the **production** 70.7 h schedule in seconds with a test clock, with jitter 0.
- **A lost result is not a lost delivery.** A worker that dies mid-POST leaves the row IN_FLIGHT; after the lease (30 s, ≥ HTTP timeout + 5 s, checked at startup) the next pass records attempt *n* as `lease_expired` and sends attempt *n + 1*. The merchant may get the event twice: webhooks are at-least-once (§2.3), and `Paystream-Event-Id` lets them deduplicate.
- **The guard is `attempts`, not only `status`.** The mutation run showed why the test must write the stale result **while the newer attempt is still IN_FLIGHT**: then only `attempts = n` tells the two claims apart.
- **`SKIP LOCKED` is for throughput, not correctness.** Without it, two schedulers would still claim disjoint rows (the second waits, then re-reads them as IN_FLIGHT); it just stops one instance from waiting on another's locks.
- **No proxy for webhooks.** A forward proxy resolves the host itself, so our resolver's check would be checked against nothing. The client ignores the JVM's proxy settings on purpose.
- **A secret we can't decrypt is our fault**, recorded as `secret_unreadable`, retried on the schedule, and **not** counted toward auto-disabling the merchant's endpoint.

### 13.4 Evidence

- **Contracts lib:** 510 tests (`PublicWebhookContractsTest` 4 new).
- **notification-service unit (106):** `PublicEventsTest` 4, `RetryScheduleTest` (the production table, 11 attempts, the 70 h 42 m 30 s span, DEAD after 11, jqwik: jitter always within ±10 %), `SignerTest` (Python vectors, two secrets, empty body), `HostLimiterTest`, `PaymentEventsListenerTest` (public → fan-out, internal → skipped, unknown version of a public type → DLT, malformed → DLT), plus 10a's 88.
- **ITs against MySQL + Kafka (35):**
  - `DeliveryIT` (11):
    - a Kafka event reaches exactly the subscribed endpoint (not another type, not live mode, not another merchant), with the stored bytes, `Paystream-Event-Id`/`-Type`, and a signature the test recomputes with its own HMAC;
    - **exit criterion:** an always-503 endpoint is attempted at t0, then exactly after each wait of the production table, **never one second early**, DEAD `schedule_exhausted` after 11; `failing_since = t0`; still ENABLED at 72 h − 1 s, DISABLED `FAILING` at 72 h;
    - 500, 500, 200 → SUCCEEDED and `failing_since` cleared; a 301 is a failure and not followed; **DNS rebinding** (public at registration, 127.0.0.1 at send) → `blocked_address`, nothing sent; a 3 s answer → `timeout` at 2 s; during a rotation both secrets sign, after the overlap only the new one; disabled/deleted endpoint → DEAD, nothing sent; one slow host gets 5 at a time, 2 given back with no attempt spent, another host not held up; duplicate event → one delivery; unsubscribed event not stored.
  - `DeliveryClaimIT` (4): two concurrent claims of 20 rows are disjoint and complete; an expired lease is recorded and re-sent while the lost worker's result **and** its job are refused; a lease lost on attempt 11 → DEAD; a claim given back doesn't spend an attempt.
  - `EndpointApiIT` (14, +1): a PATCH doesn't undo the worker's `failing_since`.
  - `NotificationGrantsIT` (6, +2): the only DELETE is on `processed_events`; the delivery CHECKs refuse inconsistent rows.
- **Mutations** (each applied, run, caught, reverted):

  | Mutation | Caught by |
  |---|---|
  | M1 result write guarded by status only (no `attempts = n`) | `DeliveryClaimIT.anExpiredLeaseIsRecordedAndTheDeliveryIsSentAgain` (survived the first version of the test; test fixed) |
  | M2 the strict client's resolver allows private addresses | `DeliveryIT.aHostThatNowResolvesToAPrivateAddressIsNotContacted` |
  | M3 every failure moves `failing_since` | `DeliveryIT` schedule test, `oneSuccessStopsTheAutoDisableClock` |
  | M4 giving a claim back spends the attempt | `DeliveryClaimIT.aClaimGivenBackDoesNotSpendAnAttempt`, `DeliveryIT.oneSlowHostCannotTakeMoreThanItsShare` |
  | M5 auto-disable ignores the 72 h | `DeliveryIT` schedule test |
  | M6 the worker ignores the endpoint's status | `DeliveryIT.aDisabledOrDeletedEndpointGetsNothingAndItsDeliveryIsDead` |
  | M7 a PATCH always clears `failing_since` | `EndpointApiIT.aMerchantEditDoesNotUndoTheWorkersFailingSince` |
- **Full build:** BUILD SUCCESS, 1,485 tests (1,445 at 10a).
- **Found by the tests:** the `MANUAL` keyword (Flyway failed); the `IF()` for `failing_since` had been lost in a reformat (EndpointApiIT went 500); HttpClient advertised `Accept-Encoding` (now off); `ResultSet.wasNull()` read after the wrong column in a test helper.
- **Not measured:** the first-attempt p95 (< 5 s, blueprint NFR). The timer exists; numbers come with Phase 11/12 load tests, not before.

## 14. Implementation notes (PR 10c: delivery log, redelivery, the README sample, E2E)

### 14.1 What was built

| Part | Where | Notes |
|---|---|---|
| Event | `GET /v1/events/{evt_}` | The public body **exactly as sent** (the bytes every attempt signs), `application/json` |
| Event's deliveries | `GET /v1/events/{evt_}/deliveries` | One per endpoint (≤ 16 per mode: not paginated) |
| Endpoint log | `GET /v1/webhook-endpoints/{whe_}/deliveries` | Newest first; `limit` 1–100 (default 20), `starting_after=whd_…`, `status=pending\|in_flight\|succeeded\|dead`; `{"object":"list","data":[…],"has_more":…}` |
| Delivery | `GET /v1/webhook-deliveries/{whd_}` | The delivery with **every attempt** (`attempt`, `redelivery`, `started_at`, `duration_ms`, `status_code`, `error`) |
| Redelivery | `POST /v1/webhook-deliveries/{whd_}/redeliver` | 202. 409 `DELIVERY_IN_PROGRESS` (PENDING or IN_FLIGHT), 409 `ENDPOINT_DISABLED`. OWNER/ADMIN/DEVELOPER or an API key |
| Schema | `V4__redelivery.sql` | `webhook_deliveries.redelivery` (the next attempt is a merchant's redelivery) + `ix_deliveries_endpoint_status` for the filtered log |
| Rules | `log/DeliveryLogService`, `endpoint/Access` | Access rules shared with the endpoint API (merchant scope, API key = its mode, writes need a write role, 404 for anything not visible) |
| Store | `infrastructure/DeliveryLogStore` | Read side: one query shape (delivery + endpoint + event + latest attempt), merchant-scoped, deleted endpoints hidden; `DeliveryStore.redeliver` (status-guarded UPDATE) |
| Sample | `samples/webhook-receiver/WebhookReceiver.java` | JDK only, `java WebhookReceiver.java`: raw-body HMAC, constant-time compare, 5-minute window, either secret during a rotation, dedupe by event id; `/_control` for the E2E only |
| README | "Receiving webhooks" | Headers, the four verification rules, the sample's `verify` (identical to the file, **enforced by a test**), the test vector, how to run the receiver (bash and PowerShell) |
| E2E | `scripts/e2e/phase-10.sh` (`make e2e`) | Payments → the sample receiver: verified body = `GET /v1/events`, schedule, DEAD, redelivery, rotation, SSRF at registration, forged and old signatures |

**Delivery wire format:**

```json
{ "id": "whd_01MA…", "object": "webhook_delivery", "livemode": false,
  "endpoint_id": "whe_01MA…", "event_id": "evt_01MA…", "event_type": "payment.captured",
  "status": "dead", "attempt_count": 4, "next_attempt_at": null, "dead_reason": "schedule_exhausted",
  "last_attempt": { "attempt": 4, "redelivery": false, "started_at": "…", "duration_ms": 3,
                    "status_code": 503, "error": "http_status" },
  "created_at": "…", "completed_at": "…",
  "attempts": [ … ] }                 ← GET /v1/webhook-deliveries/{id} only
```

### 14.2 Changes from the design (and why)

1. **`GET /v1/webhook-deliveries/{id}` added.** §5.1 had only lists. Showing every attempt needs one place, and the E2E checks the schedule's gaps there. The lists show `last_attempt` only.
2. **A failed redelivery is DEAD with `dead_reason = redelivery_failed`** (not `schedule_exhausted` again), so the log says what happened. As designed, the schedule does not restart.
3. **A redelivery whose lease is lost is sent again**, even past the 11th attempt. The scheduled rule ("lease lost on the last attempt → DEAD") is about the schedule; a redelivery is outside it, and the merchant asked for one answer that never came.
4. **Deleted endpoint → its deliveries are 404** (the endpoint is gone for the merchant, so is its log). A **disabled** endpoint's log stays readable; redelivery answers 409 until it is enabled again.
5. **`GET /v1/events/{id}` is 404 for an event no endpoint subscribed to**, since those aren't stored (§13.2).
6. **Error codes** follow the existing upper-case style: `DELIVERY_IN_PROGRESS`, `ENDPOINT_DISABLED` (§5.1 wrote them in lower case).
7. **A PENDING delivery can't be hurried.** "Redeliver" on one waiting 24 h for its next attempt is 409 `DELIVERY_IN_PROGRESS`, as §2.9 says. A "retry now" button would be a separate, deliberate feature (it would let a merchant bypass the backoff that protects them).

### 14.3 Design points worth knowing

- **Concurrent redeliveries make one attempt:** the UPDATE is guarded by `status IN ('SUCCEEDED','DEAD')`, so of 6 simultaneous POSTs exactly one gets 202 (`DeliveryLogIT`).
- **The cursor is `(created_at, id)`**, not `created_at` alone: two deliveries created in the same microsecond would otherwise be skipped or repeated across pages. A cursor that isn't a delivery of this endpoint is 400.
- **The README can't drift from tested code.** `SampleReceiverTest` compiles the sample with the JDK's compiler, checks it against `Signer` and the published vector, and fails if the README's snippet differs from the file's `README:begin/end` block (mutation M9).
- **The E2E's first delivery took 1.5–2.7 s** from the payment request (which includes the payment saga and the acquirer simulator). That is one local sample each run, **not** evidence for the "p95 < 5 s" NFR. The timer `paystream.webhooks.first_attempt_delay` is there for the load tests (Phase 11/12).

### 14.4 Evidence

- **notification-service unit (112):** 10b's 106 + `SampleReceiverTest` (6): Signer's headers verify; the published vector; another secret, one changed byte, reformatted JSON refused; ±300 s accepted, ±301 s refused, a re-timestamped replay refused; either secret during a rotation, the old one not after; malformed headers; README = sample.
- **ITs (43):**
  - `DeliveryLogIT` (7):
    - a delivery's attempts, `next_attempt_at` and `last_attempt`, the same delivery in the endpoint log and in the event's deliveries;
    - pagination (5 rows by 2: 2, 2, 1, `has_more` true/true/false, newest first) and `status` filter; 400 for a bad status, limit 0 or 101, a non-`whd_` cursor, a cursor of another merchant's delivery;
    - the event body = the bytes the stub received; a live key, another merchant, a malformed or unknown id → 404;
    - redelivery of a SUCCEEDED delivery: same bytes and event id, attempt row `redelivery = true`; a failed redelivery → DEAD `redelivery_failed` with no further attempt an hour later;
    - 409 `DELIVERY_IN_PROGRESS`, 409 `ENDPOINT_DISABLED`, VIEWER reads but can't redeliver (403), re-enabled → redelivered;
    - another merchant's or a deleted endpoint's delivery → 404;
    - 6 concurrent redeliveries → one 202, five 409, one extra POST.
  - `DeliveryClaimIT` (5, +1): a redelivery's lost lease at attempt 12 → claimed again as 13, logged `lease_expired` with `redelivery = true`.
  - 10b's `DeliveryIT` (11), `EndpointApiIT` (14), `NotificationGrantsIT` (6) unchanged, all passing.
- **E2E** `scripts/e2e/phase-10.sh`: **30/30, twice** (make up-lite, merchant-service and gateway from this branch):
  - SSRF URLs → 422;
  - a payment's `payment.captured` verified by the README sample, and `GET /v1/events` returns exactly the verified bytes with no internal fields;
  - 503, 503, 200 with gaps of 1,042/2,075 ms and 1,045/2,084 ms for the 1 s/2 s schedule (never early);
  - DEAD `schedule_exhausted` after 4 attempts → redelivery 202 → delivered, logged as a redelivery;
  - rotation: old secret verifies during the overlap, new secret after redeploy; `PT0S` → old secret rejected;
  - a forged signature and a 10-minute-old timestamp → 400;
  - 0 dead-lettered events.
- **Mutations** (each applied, run, caught, reverted):

  | Mutation | Caught by |
  |---|---|
  | M1 redeliver a PENDING/IN_FLIGHT delivery | `DeliveryLogIT` in-progress test and the concurrency test |
  | M2 a failed redelivery follows the schedule | `DeliveryLogIT.aRedeliveryIsOneExtraAttemptThatDoesNotRestartTheSchedule` |
  | M3 API keys see both modes | `DeliveryLogIT` event and not-found tests |
  | M4 a deleted endpoint's log stays visible | `DeliveryLogIT.anotherMerchantsOrADeletedEndpointsDeliveryIsNotFound` |
  | M5 redeliver to a disabled endpoint | `DeliveryLogIT.notWhileInProgressNotToADisabledEndpointAndOnlyWithAWriteRole` |
  | M6 inclusive cursor (`<=`) | `DeliveryLogIT.theEndpointLogIsNewestFirstPaginatedAndFilterable` |
  | M7 a lost redelivery lease → DEAD | `DeliveryClaimIT.aRedeliveryWhoseLeaseIsLostIsSentAgainEvenAfterTheLastScheduledAttempt` |
  | M8 the sample ignores the timestamp window | `SampleReceiverTest` (window test; README test, since the snippet then differs) |
  | M9 the README snippet edited | `SampleReceiverTest.theReadmeShowsExactlyTheTestedCode` |
- **Full build:** BUILD SUCCESS, **1,499 tests** (1,485 at 10b).
- **Exit criteria (blueprint §19.2):** *a failing endpoint follows the retry schedule* — `DeliveryIT` (production table, test clock) and the E2E (compressed table, real time); *a signature-verification sample is in the README* — "Receiving webhooks", tested by `SampleReceiverTest` and used by every E2E delivery.
- **Learning doc:** [`docs/learning/phase-10-concepts.md`](../learning/phase-10-concepts.md) (14 concepts, 10 self-check questions).

