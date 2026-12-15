# Phase 3 — Payment Service & Database Design

| | |
|---|---|
| **Status** | DESIGN approved (P3-1..8). **DONE.** 3a merged (Pushakar04/paystream#14) · 3b merged (Pushakar04/paystream#15) · tagged `phase-03` |
| **Branch** | `phase/03-payment-core` |
| **Blueprint sections** | §7.2–7.4 (API), §8.1–8.2 (payment_db), §11.1 (state machine) |
| **Exit criteria (blueprint §19.2)** | State-machine unit tests cover every legal **and** illegal transition; repository ITs run on real MySQL |
| **Planned PRs** | **3a** shared passport verification (refactor, no behaviour change) · **3b** payment-service + gateway route |

---

## 1. Business problem

A merchant's checkout says "charge ₹1,250 for order 78123". Before any money moves, Paystream needs a **record of that intention**, called the *payment*. Everything later hangs off it:

- authorization (Phase 7)
- capture (Phase 7)
- ledger entries (Phase 8)
- refunds (Phase 9)
- webhooks (Phase 10)
- reports (Phase 12)

If the payment record is wrong, every later phase is wrong too. Three classes of bugs must be impossible by design, not by care:

| Bug class | Real-world example | Phase 3 defence |
|---|---|---|
| **Money arithmetic** | `0.1 + 0.2 = 0.30000000000000004`; ¥500 treated as ¥5.00; overflow wraps to a negative number | `Money` value object over `long` minor units, per-currency exponent, `Math.addExact` |
| **Illegal lifecycle** | Capturing a declined payment; cancelling a refunded one | One `PaymentStateMachine` transition table; the database `CHECK` constraints refuse impossible states |
| **Concurrent updates** | A merchant cancels at the same instant the expiry job expires the payment, and both "win" | Optimistic locking (`version`) and a `SKIP LOCKED` sweeper |

**In scope**
- The `payment-service` module.
- `Money` and `Currency`.
- The `Payment` aggregate and the full state-machine table.
- Status history.
- Flyway schema.
- Three endpoints: `POST /v1/payments`, `GET /v1/payments/{id}`, `POST /v1/payments/{id}/cancel`.
- The expiry sweeper.
- A gateway route.
- Passport verification shared as a library.

**Out of scope, and why**

| Item | Phase | Reason |
|---|---|---|
| `confirm`, authorization, capture | 6 | Needs the saga and the acquirer simulator |
| Idempotency **enforcement** | 4 | Its own design (Redis + DB). See §2.6 for why that's safe here |
| Events and outbox | 5, 8 | Event contracts don't exist yet; no table without a contract |
| Refunds, `refunds` table | 9 | |
| `GET /v1/payments` list | 12 | Served from the reporting read model, not payment_db (blueprint §7.2) |
| Per-merchant limits | 5 | Needs merchant events. Platform-wide config until then (§2.5) |

---

## 2. System design

### 2.1 Components

```mermaid
flowchart LR
    M["Merchant server<br/>(API key)"] --> GW["api-gateway :8080<br/>auth · rate limit · passport"]
    D["Dashboard user<br/>(JWT)"] --> GW
    GW -- "passport (ES256, 60 s)" --> PS["payment-service :8082"]
    GW --> MS["merchant-service :8081"]
    PS -- "JWKS (cached)" --> GW
    PS --> PDB[("payment_db<br/>payments<br/>payment_status_history")]
    SW["ExpirySweeper<br/>(inside payment-service)"] --> PDB
```

payment-service is a plain Spring MVC + JPA service, like merchant-service. It doesn't talk to Redis, Kafka or merchant-service in this phase. It trusts only the gateway passport.

Internal layering follows the hexagonal style of blueprint §6.1:

```
api/             controllers + DTOs (HTTP only, no business rules)
application/     PaymentService (use cases, transactions), ExpirySweeper
domain/          Money, Currency, Payment, PaymentStatus, PaymentStateMachine,
                 StatusChange, CaptureMethod, CancellationReason   (no Spring, no JPA annotations*)
infrastructure/  PaymentRepository, Flyway, clock
```
\* Exception: `Payment` is the JPA entity, as in merchant-service. A separate persistence model would double the code for no gain at this size. The domain rules live in its methods, not in services.

### 2.2 Money: why `long` minor units

**Example.** ₹1,250.00 is stored as `amount = 125000, currency = INR`. ¥1,250 is `amount = 1250, currency = JPY`, because yen has no minor unit.

**Rules**
- `Money(long minor, Currency currency)` is immutable and validated: amount ≥ 0 and the currency is in the allow-list.
- Arithmetic uses `Math.addExact` / `subtractExact`. Overflow throws instead of wrapping to a negative number.
- Mixing currencies (`INR + USD`) throws. There's no implicit conversion anywhere.
- `Currency` is our own enum with an ISO-4217 code and an `exponent` (INR 2, USD 2, EUR 2, GBP 2, JPY 0). Validation and display use the exponent.
- No `double` anywhere. No `BigDecimal` in the domain either: minor units are exact integers. `BigDecimal` only appears when formatting for humans.
- The database stores `BIGINT amount` + `CHAR(3) currency`. The JSON API uses an integer `amount` + `currency`, exactly like the blueprint example.

### 2.3 The state machine

The **full** table from blueprint §11.1 is implemented and tested now, because it's the contract every later phase relies on. Phase 3 only *reaches* three transitions through the API and sweeper (highlighted):

```mermaid
stateDiagram-v2
    [*] --> CREATED : POST /v1/payments
    CREATED --> CANCELLED : POST /cancel  (Phase 3)
    CREATED --> EXPIRED : ExpirySweeper, 30 min  (Phase 3)
    CREATED --> AUTHORIZATION_PENDING : confirm (Phase 7)
    AUTHORIZATION_PENDING --> AUTHORIZED
    AUTHORIZATION_PENDING --> DECLINED
    AUTHORIZATION_PENDING --> OUTCOME_UNKNOWN
    AUTHORIZATION_PENDING --> FAILED
    OUTCOME_UNKNOWN --> AUTHORIZED
    OUTCOME_UNKNOWN --> DECLINED
    AUTHORIZED --> CAPTURE_PENDING
    AUTHORIZED --> CANCELLED
    AUTHORIZED --> EXPIRED
    CAPTURE_PENDING --> CAPTURED
    CAPTURE_PENDING --> AUTHORIZED
    CAPTURE_PENDING --> CAPTURE_UNKNOWN
    CAPTURE_UNKNOWN --> CAPTURED
    CAPTURE_UNKNOWN --> AUTHORIZED
    CAPTURED --> PARTIALLY_REFUNDED
    CAPTURED --> REFUNDED
    PARTIALLY_REFUNDED --> PARTIALLY_REFUNDED
    PARTIALLY_REFUNDED --> REFUNDED
```

**Design**
- `PaymentStatus` is an enum of the 13 states, with `isTerminal()`.
- `PaymentStateMachine` holds one `Map<PaymentStatus, Set<PaymentStatus>>` and `boolean canTransition(from, to)`. It's the only place transitions are defined.
- `Payment.cancel(reason, actor, now)` and `Payment.expire(now)` are intention-revealing methods. Both call a private `transitionTo(target, reason, actor, now)`, which:
  1. asks the state machine;
  2. throws `PaystreamException(INVALID_STATE_TRANSITION)` when illegal, naming the current status;
  3. sets the status and timestamps;
  4. appends a `StatusChange` to the history collection.
- History is written **in the same transaction** as the status, so the two can never disagree.
- An HTTP request with an illegal transition gets **409**. (From Phase 7, an illegal transition caused by a stale *event* is logged and acknowledged, not thrown. Blueprint §11.1.)

### 2.4 Concurrency: cancel vs expiry

**Optimistic locking for API updates.** `payments.version` is a JPA `@Version`. A cancel reads the row without a lock, then runs `UPDATE … SET status='CANCELLED', version=version+1 WHERE id=? AND version=?`. If another transaction changed the row in between, zero rows match and JPA throws `OptimisticLockException`. `PaymentService` then **re-reads once** and re-applies the business rule:
- The payment is now `EXPIRED`: **409 `INVALID_STATE_TRANSITION`** ("payment is EXPIRED"). A truthful answer.
- It's still `CREATED` (someone touched only an irrelevant field; impossible today, possible later): retry once, then **409 `CONCURRENT_MODIFICATION`**.

**`SKIP LOCKED` for the sweeper.** Every 30 s, each payment-service instance runs one transaction:

```sql
SELECT id FROM payments
 WHERE status = 'CREATED' AND expires_at <= :now
 ORDER BY expires_at
 LIMIT 100
 FOR UPDATE SKIP LOCKED;
-- then, through JPA, payment.expire(now) for each row (history row + version bump), COMMIT
```

- `FOR UPDATE` locks the claimed rows, so the cancel's `UPDATE` waits for the sweeper to commit and then finds `version` changed.
- `SKIP LOCKED` makes a second instance skip rows the first one holds instead of waiting. Two instances expire **different** payments, so `@Scheduled` needs no leader election or ShedLock.
- `:now` comes from the application `Clock`, not `NOW()`. Tests can then move time, and all comparisons use one clock (`expires_at` was computed from it too).

```mermaid
sequenceDiagram
    autonumber
    participant SW as ExpirySweeper (instance A)
    participant DB as payment_db
    participant API as POST /cancel (instance B)
    SW->>DB: BEGIN · SELECT ... FOR UPDATE SKIP LOCKED (row v=0 locked)
    API->>DB: SELECT payment (v=0, CREATED), no lock
    SW->>DB: UPDATE status=EXPIRED, version=1 WHERE version=0 · INSERT history
    API->>DB: UPDATE status=CANCELLED WHERE version=0 (waits on row lock)
    SW->>DB: COMMIT (lock released)
    DB-->>API: 0 rows updated → OptimisticLockException
    API->>DB: re-read → EXPIRED
    API-->>API: 409 INVALID_STATE_TRANSITION "payment is EXPIRED"
```

### 2.5 Merchant-specific rules without reading merchant_db

The blueprint limits amounts per merchant. payment-service must **not** read merchant_db (blueprint §8.1, ADR-0014: the grants forbid it), and a synchronous call to merchant-service on every payment would couple their availability. Until merchant events exist (Phase 6, which gives payment-service a local merchant-settings table), the limits are **platform config**:

```yaml
paystream.payments:
  currencies:            # allow-list; exponent comes from the Currency enum
    INR: { max-amount: 10000000 }   # ₹100,000.00
    USD: { max-amount: 1000000 }    # $10,000.00
    EUR: { max-amount: 1000000 }
    GBP: { max-amount: 1000000 }
    JPY: { max-amount: 1000000 }    # ¥1,000,000
  expire-after: 30m
  sweeper: { interval: 30s, batch-size: 100 }
```

The merchant's **status** (active or disabled) is already enforced by the gateway: a disabled merchant's keys fail verification.

### 2.6 Idempotency in Phase 3: required, validated, not yet enforced

`Idempotency-Key` is **required** on `POST /v1/payments` and `POST /cancel` from day one, with the blueprint's format (1–64 chars, `[A-Za-z0-9_-]`). A missing key gives 400 `IDEMPOTENCY_KEY_MISSING`; a malformed one gives 400 `IDEMPOTENCY_KEY_INVALID`. Clients write correct retry code now and the contract never changes.

The key is **not yet deduplicated**. That is safe *only* because of what Phase 3 can't do:
- A retried create makes a second `CREATED` payment. Nothing in Phase 3 can confirm or charge it, and it expires in 30 minutes. That's harmless clutter, not a double charge.
- A retried cancel of a payment that is already cancelled returns 409 instead of replaying the first 200. That's annoying, not dangerous.

**Hard rule:** Phase 4 (idempotency) must ship before Phase 7 adds `confirm`. The API docs say "accepted, enforced from Phase 4" so nobody believes otherwise.

### 2.7 Who may call what

payment-service verifies the same gateway passport as merchant-service (§2.8). Authorization rules, enforced in `PaymentService`, not only at the gateway:

| Endpoint | API key | Dashboard user (any role) | Other merchant | Anonymous / service |
|---|---|---|---|---|
| `POST /v1/payments` | ✅ `livemode` = key's mode | 403 `FORBIDDEN` (create via API key) | n/a | 403 |
| `GET /v1/payments/{id}` | ✅ same mode, else 403 `MODE_MISMATCH` | ✅ either mode (dashboard toggle comes later) | **404** (no existence leak) | 403 |
| `POST /v1/payments/{id}/cancel` | ✅ same mode, else 403 `MODE_MISMATCH` | 403 (role-based cancel arrives with the dashboard) | **404** | 403 |

All lookups go **by primary key, then compare `merchant_id`**. The comparison happens in one place, `PaymentService.loadOwned(caller, id)`, so no endpoint can forget it.

### 2.8 Sharing passport verification (PR 3a)

merchant-service verifies passports in 4 classes:
- `PassportAuthenticationConverter`
- `Caller`
- the passport part of `SecurityConfig`
- `SecurityProperties`

payment-service needs exactly the same code, and five more services will later. Copying it means 7 copies of security-critical code drifting apart. A new library, **`libs/paystream-security-starter`** (Spring Boot auto-configuration), provides:
- **The JWT decoder:** reads the gateway's JWKS URL from config, accepts only ES256, and checks issuer `paystream-gateway`, audience `paystream-services` and expiry, with 30 s clock skew.
- **The converter:** turns a passport into a shared `Caller(type, subjectId, merchantId, role, mode, clientIp)`. `role` is a `String`, because each service interprets roles itself.
- **A default `SecurityFilterChain`:**
  - stateless, no CSRF;
  - `/actuator/health/**`, `/actuator/info` and `/actuator/prometheus` stay on the management port;
  - everything else needs an authenticated, non-anonymous caller, unless the service declares public paths (merchant-service: register, login, refresh, JWKS);
  - JSON 401/403 problem responses.

merchant-service keeps `Role`, `Permission` and `can()` as its own domain logic, in a small `MerchantPermissions` helper over the shared `Caller`. **PR 3a must not change behaviour:** all 61 existing merchant-service tests and the Phase 2 E2E must pass unchanged.

---

## 3. Technology choices

| Need | Choice | Why / rejected alternative |
|---|---|---|
| Web + persistence | Spring MVC + Spring Data JPA (Hibernate 7) | Same as merchant-service. JDBC is blocking, so WebFlux would add complexity for no gain here |
| Migrations | Flyway, `payment_migrator` user | Least privilege, as in Phase 2 (ADR-0014). The app runs as `payment_app` (DML only) |
| Scheduled expiry | Spring `@Scheduled(fixedDelay)` + `FOR UPDATE SKIP LOCKED` | No ShedLock or Quartz: row locks already make it multi-instance safe |
| Concurrency control | JPA `@Version` (optimistic) | Conflicts are rare (one merchant touching one payment). Pessimistic locks only in the sweeper's claim |
| Time | Injected `Clock` (1 µs tick, as in merchant-service) | Deterministic tests; matches `DATETIME(6)` |
| Tests | JUnit 5, AssertJ, Testcontainers MySQL 8.4 | The exit criterion demands real MySQL (CHECK constraints, SKIP LOCKED) |

Nothing new is introduced. No Redis or Kafka dependency in payment-service yet.

---

## 4. Database design (payment_db)

Two tables only. `refunds`, `saga_instances`, `idempotency_records`, `outbox_events` and `processed_events` are created in the phase that designs them.

```sql
-- V1__baseline.sql: empty marker, as in merchant-service
-- V2__payments.sql
CREATE TABLE payments (
  id                    BINARY(16)   NOT NULL,             -- UUIDv7
  merchant_id           BINARY(16)   NOT NULL,
  livemode              BOOLEAN      NOT NULL,
  status                VARCHAR(32)  NOT NULL,
  amount                BIGINT       NOT NULL,             -- minor units
  currency              CHAR(3)      NOT NULL,
  capture_method        VARCHAR(16)  NOT NULL,             -- AUTOMATIC | MANUAL
  amount_authorized     BIGINT       NOT NULL DEFAULT 0,
  amount_captured       BIGINT       NOT NULL DEFAULT 0,
  amount_refunded       BIGINT       NOT NULL DEFAULT 0,
  payment_method_type   VARCHAR(16)  NOT NULL,             -- 'card'
  payment_method_token  VARCHAR(64)  NOT NULL,             -- tok_...; never a PAN
  card_brand            VARCHAR(16)  NULL,                 -- filled at authorization (Phase 7)
  card_last4            CHAR(4)      NULL,                 -- filled at authorization (Phase 7)
  merchant_reference    VARCHAR(64)  NULL,
  description           VARCHAR(255) NULL,
  customer_reference    VARCHAR(64)  NULL,
  metadata              JSON         NULL,
  cancellation_reason   VARCHAR(32)  NULL,
  failure_code          VARCHAR(48)  NULL,
  failure_message       VARCHAR(255) NULL,
  acquirer_reference    VARCHAR(64)  NULL,
  expires_at            DATETIME(6)  NOT NULL,
  authorized_at         DATETIME(6)  NULL,
  captured_at           DATETIME(6)  NULL,
  cancelled_at          DATETIME(6)  NULL,
  created_at            DATETIME(6)  NOT NULL,
  updated_at            DATETIME(6)  NOT NULL,
  version               INT          NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  KEY idx_pay_status_expires (status, expires_at),         -- ExpirySweeper
  CONSTRAINT chk_pay_amount     CHECK (amount > 0),
  CONSTRAINT chk_pay_currency   CHECK (currency REGEXP '^[A-Z]{3}$'),
  CONSTRAINT chk_pay_amounts    CHECK (amount_authorized >= 0 AND amount_authorized <= amount),
  CONSTRAINT chk_pay_captured   CHECK (amount_captured <= amount_authorized),
  CONSTRAINT chk_pay_refunded   CHECK (amount_refunded <= amount_captured),
  CONSTRAINT chk_pay_status     CHECK (status IN ('CREATED','AUTHORIZATION_PENDING','AUTHORIZED',
        'DECLINED','OUTCOME_UNKNOWN','FAILED','CAPTURE_PENDING','CAPTURED','CAPTURE_UNKNOWN',
        'PARTIALLY_REFUNDED','REFUNDED','CANCELLED','EXPIRED')),
  CONSTRAINT chk_pay_capture_method CHECK (capture_method IN ('AUTOMATIC','MANUAL'))
) ENGINE=InnoDB;

CREATE TABLE payment_status_history (
  id                  BIGINT       NOT NULL AUTO_INCREMENT,  -- strict order within a payment
  payment_id          BINARY(16)   NOT NULL,
  from_status         VARCHAR(32)  NULL,                     -- NULL for creation
  to_status           VARCHAR(32)  NOT NULL,
  reason              VARCHAR(64)  NULL,                     -- e.g. 'requested_by_customer', 'expired'
  actor_type          VARCHAR(16)  NOT NULL,                 -- API_KEY | USER | SYSTEM
  actor_id            BINARY(16)   NULL,                     -- key/user id; NULL for SYSTEM
  causation_event_id  BINARY(16)   NULL,                     -- Phase 7: the event that caused it
  created_at          DATETIME(6)  NOT NULL,
  PRIMARY KEY (id),
  KEY idx_psh_payment (payment_id, id),
  CONSTRAINT fk_psh_payment FOREIGN KEY (payment_id) REFERENCES payments (id)
) ENGINE=InnoDB;
```

**Changes from the blueprint, and why**

| Change | Why |
|---|---|
| Added `description`, `customer_reference`, `card_brand`, `cancellation_reason`, `cancelled_at` | The blueprint's API example (§7.3) returns them but its table (§8.2) had no columns: an inconsistency found while designing |
| **Dropped** `idx_pay_merchant_created`, `idx_pay_merchant_ref`, `idx_pay_status_updated` for now | Every index slows every insert. No Phase 3 query uses them: history lists come from reporting (Phase 12), and sagas have their own deadline column. Each comes back with the query that needs it |
| Added `idx_pay_status_expires (status, expires_at)` | The sweeper's exact query. Equality column first, range column second |
| `CHECK` on `status`, `capture_method` and the amount chain | A buggy code path or a manual SQL fix can't store an impossible state. Adding a state then needs a migration, which is a feature |
| History `actor_type` + `actor_id` instead of one `actor` string | Queryable: "everything this API key did" |

No `merchant_id` index: Phase 3 loads by primary key and compares `merchant_id` in memory (§2.7).

---

## 5. API contracts

Base path `/v1`, snake_case JSON, unknown fields rejected, body ≤ 16 KB, RFC 9457 errors.

### 5.1 Create

```http
POST /v1/payments
Authorization: Bearer ps_test_...
Idempotency-Key: order-78123-attempt-1
Content-Type: application/json

{
  "amount": 125000,
  "currency": "INR",
  "payment_method": { "type": "card", "token": "tok_success" },
  "capture_method": "AUTOMATIC",
  "merchant_reference": "order-78123",
  "description": "2x Running shoes",
  "customer": { "reference": "cust-551" },
  "metadata": { "channel": "web" }
}
```
```http
HTTP/1.1 201 Created
Location: /v1/payments/pay_01JF3Z8Q4M2K7V9T1B6X5N0C3R

{
  "id": "pay_01JF3Z8Q4M2K7V9T1B6X5N0C3R",
  "object": "payment",
  "status": "CREATED",
  "amount": 125000,
  "amount_capturable": 0,
  "amount_captured": 0,
  "amount_refunded": 0,
  "currency": "INR",
  "capture_method": "AUTOMATIC",
  "payment_method": { "type": "card", "token": "tok_success", "brand": null, "last4": null },
  "merchant_reference": "order-78123",
  "description": "2x Running shoes",
  "customer": { "reference": "cust-551" },
  "metadata": { "channel": "web" },
  "cancellation_reason": null,
  "failure_code": null,
  "failure_message": null,
  "livemode": false,
  "created_at": "2026-12-14T10:15:30.123456Z",
  "expires_at": "2026-12-14T10:45:30.123456Z"
}
```

**Validation** (400 `VALIDATION_FAILED` with `errors[]`):

| Field | Rule |
|---|---|
| `amount` | integer, 1 ≤ amount ≤ the currency's `max-amount` |
| `currency` | in the allow-list (uppercase ISO code) |
| `payment_method.type` | `card` |
| `payment_method.token` | `^tok_[a-z0-9_]{1,60}$`. Anything that looks like a card number (13–19 digits) is rejected outright and never logged |
| `capture_method` | `AUTOMATIC` (default) or `MANUAL` |
| `merchant_reference`, `customer.reference` | ≤ 64 chars |
| `description` | ≤ 255 chars |
| `metadata` | ≤ 20 keys; keys ≤ 40 chars; string values ≤ 500 chars; flat (no nested objects) |
| `confirm` | **not accepted yet**: unknown field → 400. It's added in Phase 7, an additive change |

- `amount_capturable` is *derived* (`amount_authorized − amount_captured` while AUTHORIZED, else 0), not stored.
- `brand`/`last4` are null until the acquirer returns them at authorization (Phase 7). A card's details come from the network, not from our guess about a token.

### 5.2 Retrieve

`GET /v1/payments/{id}` → `200` with the same body. Answers:
- malformed or wrong-prefix ID: 400 `VALIDATION_FAILED`;
- other merchant or unknown ID: 404;
- test key on a live payment (or the reverse): 403 `MODE_MISMATCH`.

### 5.3 Cancel

```http
POST /v1/payments/pay_01JF.../cancel
Idempotency-Key: cancel-78123
Content-Type: application/json

{ "cancellation_reason": "requested_by_customer" }    // optional
```
- Reasons: `requested_by_customer` | `duplicate` | `fraudulent` | `abandoned`. The sweeper uses `expired` internally; it isn't accepted from clients.
- `200` with the payment in `CANCELLED`.
- `409 INVALID_STATE_TRANSITION` when the status isn't `CREATED`. Phase 7 adds `AUTHORIZED → CANCELLED`, which voids the authorization. The `detail` names the current status.

### 5.4 Gateway route

| Route id | Paths | Access | Rate-limit policy |
|---|---|---|---|
| `payments` | `/v1/payments`, `/v1/payments/**` | protected (API key or user) | **new `payments`**: capacity 100, 50 per second, keyed `mer:` for API keys and `usr:` for users |

These limits are starting values for a laptop. They are **not** capacity claims; Phase 15 measures and tunes them. A per-key sub-limit (your Phase 2 self-check answer) needs a second bucket per request and is deferred to Phase 11 (reliability).

---

## 6. Flows

### 6.1 Create

```mermaid
sequenceDiagram
    autonumber
    participant C as Merchant server
    participant GW as api-gateway
    participant PS as payment-service
    participant DB as payment_db
    C->>GW: POST /v1/payments (API key, Idempotency-Key)
    GW->>GW: authenticate key (cache) · rate limit mer: · mint passport
    GW->>PS: POST /v1/payments (passport)
    PS->>PS: verify passport (JWKS) → Caller(API_KEY, mer, mode)
    PS->>PS: validate header + body · Money.of(amount, INR) · limits
    PS->>DB: BEGIN · INSERT payments (CREATED, v0) · INSERT history (null→CREATED) · COMMIT
    PS-->>GW: 201 + Location
    GW-->>C: 201
```

### 6.2 Cancel vs expiry

See §2.4.

---

## 7. Code structure

```
libs/paystream-security-starter/            (PR 3a)
  PassportSecurityAutoConfiguration, PassportProperties,
  PassportAuthenticationConverter, Caller, SecurityProblemHandlers

services/payment-service/                   (PR 3b)
  api/            PaymentController, PaymentDtos, IdempotencyKeys, RequestBodyLimitFilter, WebConfig
  application/    PaymentService, CreatePayment, ExpirySweeper, ExpirySweeperSchedule, PaymentProperties
  domain/         Money, Currency, Payment, PaymentStatus, PaymentStateMachine,
                  StatusChange, CaptureMethod, CancellationReason, Actor
  infrastructure/ PaymentRepository (incl. native claim query), InfrastructureConfig (clock, strict JSON)
  resources/db/migration/V1__baseline.sql, V2__payments.sql

services/api-gateway/   RoutesConfig + application.yml (route `payments`, policy `payments`)
scripts/e2e/phase-03.sh
```

---

## 8. Test plan

| Level | What | Proves |
|---|---|---|
| Unit | `MoneyTest`: exponent validation, `addExact` overflow, currency mismatch, no negatives | Money can't be wrong silently |
| Unit | `PaymentStateMachineTest`: **all 13 × 13 = 169 pairs**, parameterized; exactly the blueprint's 21 legal pairs pass | Exit criterion 1 |
| Unit | `PaymentTest`: cancel/expire happy paths, illegal calls throw `INVALID_STATE_TRANSITION`, a history entry per transition, terminal states absorb | Aggregate rules |
| IT (MySQL) | `PaymentRepositoryIT`: round-trip of every column (UUID, `DATETIME(6)`, JSON metadata); **each CHECK constraint rejects a bad row inserted with raw SQL**; a stale `version` throws | Exit criterion 2 |
| IT (MySQL) | `ExpirySweeperIT`: only expired `CREATED` rows change; **two sweepers in parallel expire disjoint sets** with every row expired exactly once; cancel racing the sweeper yields exactly one terminal status and one history row per transition | SKIP LOCKED + optimistic locking |
| IT (HTTP) | `PaymentApiIT`: validation matrix; idempotency header missing/malformed; auth matrix of §2.7 (other merchant 404, mode mismatch 403, user create 403, anonymous 403); unknown field `confirm` 400; card-number-looking token rejected | API contract |
| IT | merchant-service suite unchanged after PR 3a | No behaviour change |
| IT (gateway) | route + `payments` rate-limit policy | Edge wiring |
| E2E | `scripts/e2e/phase-03.sh`: register → login → create key → create payment → get → cancel → cancel again 409 → another merchant gets 404 (see §13.2: live keys can't be created yet, so mode mismatch is covered by `PaymentApiIT`) | Whole path |

---

## 9. Failure scenarios

| Scenario | Behaviour |
|---|---|
| Cancel and expiry at the same instant | Exactly one wins. The loser's request gets a truthful 409 (§2.4) |
| Two payment-service instances sweeping | `SKIP LOCKED`: disjoint batches, no double expiry, no waiting |
| Sweeper crashes mid-batch | Transaction rolls back; rows unlocked; the next run picks them up. Expiry is late, never lost or doubled |
| Sweeper falls behind (huge backlog) | Payments stay `CREATED` past `expires_at`. Phase 3 has no `confirm`, so no harm. From Phase 7, `confirm` re-checks `expires_at` itself and returns 422 `PAYMENT_EXPIRED`, so it never relies on the sweeper having run |
| Client retries create after a timeout | Second `CREATED` payment (§2.6). Harmless now; Phase 4 fixes it before money can move |
| MySQL down | 503 problem+json via the Hikari timeout. Nothing half-written: one transaction per request |
| Gateway restarts with a new key | Unknown `kid` → payment-service refetches the JWKS (the Phase 2 fix applies via the shared starter) |
| A bug tries to store `amount_captured > amount_authorized` | MySQL `CHECK` rejects the write; the request fails with 500; the impossible state is never stored |
| Client sends a real card number as `token` | 400 before anything is stored or logged |

---

## 10. Learning topics (→ `docs/learning/phase-03-concepts.md`)

Money representation (floating point, minor units, currency exponents) · value objects and invariants · aggregates · state machines as data · optimistic vs pessimistic locking · lost updates · `FOR UPDATE SKIP LOCKED` and work queues in SQL · composite index column order · `CHECK` constraints as a second defence · why a status history table · designing for the next phase without building it.

---

## 11. Decisions (please review)

| # | Decision | Recommendation |
|---|---|---|
| **P3-1** | Extract passport verification into `paystream-security-starter` now, and migrate merchant-service in a behaviour-neutral PR 3a | **Yes**. A second consumer appears now, five more later |
| **P3-2** | `Idempotency-Key` required and validated now, deduplicated from Phase 4; Phase 4 is a hard prerequisite of `confirm` | **Yes** (§2.6) |
| **P3-3** | Build the expiry sweeper in Phase 3 (vs deferring to Phase 7) | **Yes**. It's the cleanest place to learn SKIP LOCKED and optimistic-lock races before the saga makes everything concurrent |
| **P3-4** | Amount limits and currencies from platform config until merchant events (Phase 6, via the outbox) | **Yes** (§2.5). *Update (Phase 6 P6-10): no per-merchant settings exist to project yet; moved to the backlog item "per-merchant settings" in `PROGRESS.md`* |
| **P3-5** | Card `brand`/`last4` null until authorization | **Yes**. They come from the network, not from token guessing |
| **P3-6** | Schema deviations from the blueprint (added columns, only the indexes Phase 3 queries use, status `CHECK`) | **Yes** (§4) |
| **P3-7** | Dashboard users: read-only (`GET`) in Phase 3; create/cancel via API key only | **Yes** |
| **P3-8** | Two PRs: 3a (starter refactor) then 3b (payment-service) | **Yes**. A pure refactor reviews fast; mixing it with features hides regressions |

---

## 12. Implementation notes (PR 3a: paystream-security-starter)

### 12.1 What was built

- **`libs/paystream-security-starter`** (package `com.paystream.security`):
  - `Caller`, with `requireUser()` / `requireApiKey()`;
  - `PassportAuthenticationConverter`;
  - `PassportClaims` (the claim names and `KNOWN_ROLES`);
  - `PassportProperties`;
  - `PublicEndpoints`;
  - `SecurityProblemResponses`;
  - `PassportSecurityAutoConfiguration`. It's ordered before Spring Boot's servlet-security, user-details, management-security and resource-server auto-configurations, so theirs back off.
- **merchant-service:**
  - Its passport classes are deleted. `SecurityConfig` now only declares `PublicEndpoints` and its own token, key and password beans.
  - Role → permission rules moved from the old `Caller.can()` into `MerchantAccess`.
- **`TestPassports`** moved to `paystream-test-support` (`com.paystream.test.passport`), so payment-service tests mint passports the same way.

### 12.2 Changes from the design (and why)

| Change | Why |
|---|---|
| `Caller.role` is a `String`, validated against `PassportClaims.KNOWN_ROLES` in the converter | A passport with an unknown role must still be a 401, as before. A merchant-service test (`RoleTest.roleNamesMatchThePassportContract`) keeps the two lists identical, so the role *names* are a shared contract while their *meaning* stays in merchant-service |
| The default chain's `anyRequest()` needs `CALLER_USER`, `CALLER_API_KEY` or `CALLER_SERVICE` (it used to be `authenticated()`) | An ANONYMOUS passport on a protected endpoint is now refused by the filter (403 `FORBIDDEN`) instead of relying on each service's own check (merchant-service used to answer 403 `INSUFFICIENT_ROLE`). **Same status, different `code`**: the only visible change. Safer default for services that forget a check |
| `PassportProperties` defaults: issuer `paystream-gateway`, audience `paystream-services`, clock skew 30 s | Every service would otherwise repeat the same three lines. The key source (`jwk-set-uri` or `public-jwk`) has no default: startup fails without exactly one |

### 12.3 Evidence

| Check | Result |
|---|---|
| `./mvnw clean verify` (whole repo) | ✅ 125 tests, 0 failures: common 29, web-starter 9, security-starter 6 unit + 7 IT, merchant 16 unit + 43 IT, gateway 6 unit + 16 IT |
| merchant-service ITs after the refactor | ✅ all 43 unchanged and green (the "no behaviour change" proof) |
| Starter with no `PublicEndpoints` | ✅ no passport → 401 problem+json with `WWW-Authenticate: Bearer`; ANONYMOUS → 403; USER/API_KEY → 200 with a `Caller`; `/internal/**` only for SERVICE; forged, expired, wrong-audience or wrong-issuer passports → 401; health open |
| Misconfiguration | ✅ startup fails with "Set exactly one of …" for no key source and for both |
| Spring Boot's default security backs off | ✅ no "generated security password" in any test log |
| `scripts/e2e/phase-02.sh` on Compose with both services | ✅ 13/13; revoked key rejected after 40 ms |

**Correction:** earlier Phase 2 docs said the E2E script had "14/14" checks. It has 13 (9 status checks + 4 content checks). All 13 passed then and pass now. Fixed in the Phase 2 doc and `PROGRESS.md`.

---

## 13. Implementation notes (PR 3b: payment-service + gateway route)

### 13.1 What was built

- **`services/payment-service`** (port 8082, `payment_db`, Flyway as `payment_migrator`, runtime as `payment_app` with DML only):
  - `V2__payments.sql`: `payments` with 8 `CHECK` constraints and `idx_pay_status_expires (status, expires_at)`; `payment_status_history` with an FK and an actor `CHECK`.
  - **Domain:** `Money` (minor units, `addExact`, no negatives, no mixed currencies), `Currency` (exponents), `PaymentStatus` + `PaymentStateMachine` (21 legal transitions as data), `Payment` aggregate (`create`, `cancel`, `expire`; every transition appends a `StatusChange`), `@Version` optimistic locking.
  - **Application:** `PaymentService` (create, get, cancel; one retry on an optimistic-lock conflict, then 409 `CONCURRENT_MODIFICATION`), `ExpirySweeper` (`FOR UPDATE SKIP LOCKED` batches) and `ExpirySweeperSchedule` (switchable with `paystream.payments.sweeper.enabled`).
  - **API:** `POST /v1/payments`, `GET /v1/payments/{id}`, `POST /v1/payments/{id}/cancel`; `Idempotency-Key` required and validated; 16 KB body limit; metric `paystream_payments_transitions_total{to}`.
- **api-gateway:** route `payments` (`/v1/payments`, `/v1/payments/**`, protected) to `PAYMENT_SERVICE_URL`, and rate-limit policy `payments` (100, 50 per second).
- **web-starter:** unreadable request bodies now name the bad field (`errors[].field`) without echoing its value; 4xx logging never includes rejected values.
- **Ops:** `make run-payment`, `make e2e` now runs Phase 3 (`make e2e-02` for Phase 2), Prometheus scrapes `:8082`, README updated.

### 13.2 Changes from the design (and why)

| Change | Why |
|---|---|
| Strict JSON for payment-service: unknown fields, `12.5`, `"125000"` and `1e3` for `amount` are all 400 | Jackson's defaults would silently round `12.5` to `12` or accept a string. For money, a silent conversion is a wrong charge. Unknown fields are refused so a client sending `confirm: true` today learns it does nothing |
| web-starter: field-level errors for unreadable bodies; safe logging | Before, a type error gave only "body is not valid JSON". The value is never echoed or logged because the field might be a card number |
| Token regex rejects any run of 13+ digits (`tok_4242424242424242` → 400) | A cheap guard against a merchant pasting a real card number into `token`. Neither the response nor the logs contain it (checked in `PaymentApiIT` and the E2E) |
| `RequestBodyLimitFilter` (16 KB) instead of a Tomcat setting | Tomcat's `max-swallow-size`/`max-http-form-post-size` don't cover JSON bodies. The filter also counts chunked bodies without a `Content-Length` |
| MySQL `CHECK` violations surface as `UncategorizedSQLException` (error 3819), not `DataIntegrityViolationException` | Spring's MySQL error-code table doesn't list 3819. Tests assert `DataAccessException` + the constraint name. In production such a violation is a bug, so the generic 500 is right |
| History collection is a Hibernate "bag" (`List`, `mappedBy`, no order column) | Appending a `StatusChange` doesn't load the existing history. Proven in `PaymentRepositoryIT` with Hibernate statistics (0 collection loads), so a payment with 20 transitions doesn't read 20 rows to add a 21st |
| E2E uses a second merchant instead of "test key reads live payment" | Live keys need `live_mode_enabled`, which has no API yet (P2-5). `MODE_MISMATCH` is covered by `PaymentApiIT` with a live passport |
| No gateway IT for the `payments` rate-limit *numbers* | The limiter itself is tested in Phase 2; a test of the configured numbers would only restate the YAML. The new IT checks the route, the passport and that `Idempotency-Key` passes through the gateway unchanged |

### 13.3 Evidence

| Check | Result |
|---|---|
| `./mvnw clean spotless:check verify` (whole repo) | ✅ **346 tests**, 0 failures: common 29, web-starter 12, security-starter 6 + 7 IT, merchant 16 + 43 IT, **payment 183 unit + 27 IT**, gateway 6 + 17 IT |
| Exit criterion 1: every legal **and** illegal transition | ✅ `PaymentStateMachineTest`: all 169 pairs; the 21 legal ones are written out independently of the production table |
| Exit criterion 2: repository ITs on real MySQL | ✅ `PaymentRepositoryIT` (5) and `ExpirySweeperIT` (3) on MySQL 8.4 via Testcontainers |
| Lost update | ✅ two overlapping transactions on one payment: the second commit fails with `ObjectOptimisticLockingFailureException`; history has exactly one entry from the winner |
| Two sweepers in parallel (batch 5, 60 due payments) | ✅ every payment expired exactly once; `ExpirySweeperIT` repeated 3×, stable |
| Cancel racing the sweeper | ✅ cancel blocks on the row lock, then gets 409 `INVALID_STATE_TRANSITION` naming `EXPIRED`; history is `CREATED → EXPIRED` only |
| `scripts/e2e/phase-03.sh` (Compose MySQL + Redis, all three services, profile `local`) | ✅ **21/21** (15 status checks + 6 content checks) |
| `scripts/e2e/phase-02.sh` on the same stack | ✅ 13/13 (revoked key rejected after 40 ms) |
| Real database | ✅ history rows `null→CREATED` and `CREATED→CANCELLED` with actor `API_KEY`; `payment_app` has only `SELECT, INSERT, UPDATE, DELETE` on `payment_db` |
| Logs | ✅ only expected 4xx at INFO; no card number, no rejected value |
| gitleaks | ✅ no leaks |

No performance figures: nothing here was load-tested (Phase 15).

### 13.4 Known limitations (carried forward)

- **Retried creates make duplicates** until Phase 4 deduplicates `Idempotency-Key`. Harmless while no money moves. **Phase 4 must merge before Phase 7 adds `confirm`.**
- Currency list and amount limits are platform config, not per merchant, until merchant events arrive (Phase 6, via the outbox).
- No list endpoint (`GET /v1/payments?…`): it needs cursor pagination and the reporting read model (Phase 12).

