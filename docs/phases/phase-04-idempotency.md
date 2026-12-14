# Phase 4: Idempotency (MySQL guarantee, Redis fast path)

| | |
|---|---|
| **Status** | DESIGN approved (P4-1..9). **DONE.** **4a** merged (Pushakar04/paystream#16) · **4b** merged (Pushakar04/paystream#17) |
| **Branch** | `phase/04-idempotency` |
| **Blueprint sections** | §7.4 (error model), §8 (`idempotency_records`), §10.1–10.2 (Redis use, algorithm), §12.2 (sequence) |
| **Exit criteria (blueprint §19.2)** | Concurrency test: **50 parallel identical requests → exactly 1 payment**; **Redis-killed test still correct** |
| **Planned PRs** | **4a** MySQL-only idempotency (the guarantee) · **4b** Redis fast path, fallback, purge job, E2E |
| **Hard rule carried from Phase 3** | Phase 4 merges **before** Phase 7 adds `confirm` (the first endpoint that moves money) |

---

## 1. Business problem

Acme Shoes' checkout server sends `POST /v1/payments` for order 78123. The network drops the response after Paystream has created the payment. Acme's server can't tell whether the request failed or only the reply was lost, so it does the only safe thing and **retries**.

Today (Phase 3) that retry creates a **second** payment. That's harmless only because nothing moves money yet. From Phase 7 a payment can be confirmed and charged, and the same retry would **charge the customer twice**.

The client already sends an `Idempotency-Key` (required since Phase 3). Phase 4 makes the promise behind it real:

> **For one merchant, one key, one request: the work happens at most once, and every retry gets the same answer.**

| Situation | Today (Phase 3) | After Phase 4 |
|---|---|---|
| Retry after a lost response (same key, same body) | Second payment | Same payment; original response replayed with `Idempotency-Replayed: true` |
| Two identical requests at the same instant (double click, aggressive retry) | Two payments | Exactly one payment. The other gets `409 REQUEST_IN_PROGRESS` (`Retry-After: 1`) or the replay |
| Same key, **different** body (a client bug reusing keys) | Second payment | `422 IDEMPOTENCY_KEY_REUSED`; nothing is executed |
| Retry of a successful **cancel** | `409 INVALID_STATE_TRANSITION` ("already CANCELLED") although it succeeded | The original `200` is replayed |
| Redis down | (not used yet) | Still exactly once. Slower, never wrong |

**In scope.** `idempotency_records` table; request fingerprint; an idempotent executor wrapping create and cancel; replay; Redis lease and fast replay; fallback when Redis is down; purge job; tests for the exit criteria; E2E script.

**Out of scope.** `confirm` (Phase 7); refunds (Phase 9, will reuse the same executor); idempotent *event consumers* (inbox, Phase 6; a different problem, see §2.8); circuit breakers around Redis (Phase 11).

---

## 2. System design

### 2.1 The guarantee comes from MySQL; Redis only makes it cheaper

This is the most important idea in the phase, and the reason for the PR split.

```mermaid
flowchart LR
    C["Merchant server<br/>(retries)"] --> GW["api-gateway"]
    GW --> PS["payment-service<br/>IdempotentExecutor"]
    PS -- "1 lease: SET NX PX (fast path, optional)" --> R[("Redis<br/>idem:m:mode:key")]
    PS -- "2 one transaction: business rows + idempotency record" --> DB[("payment_db<br/>PRIMARY KEY (merchant, mode, key)")]
```

- **MySQL is the guarantee.** The idempotency record is inserted **in the same transaction** as the payment. Its primary key is `(merchant_id, livemode, idempotency_key)`. Two transactions can't both commit a record for the same key, so they can't both commit the payment. This holds whatever Redis does: lost writes, failover, flush, outage.
- **Redis is an optimisation.** It answers the common cases without opening a database transaction:
  - concurrent duplicates get a `409` in about 1 ms instead of each holding a database connection while blocked on the same index lock;
  - completed keys are recognised without an insert attempt.

Why not Redis alone? Redis replication is asynchronous. A failover can lose a key written a moment ago, and then two requests could both "acquire" it. **A lock that can be lost is a hint, not a guarantee.**

Why not MySQL alone? It *is* correct alone, and PR 4a ships exactly that. But under a retry storm (50 copies of one request), 49 requests each hold a pooled connection (pool size 10) waiting on one row lock. Other merchants' requests then queue for connections. Redis turns those 49 into instant 409s.

### 2.2 The algorithm

```
fp = SHA-256( method \n path \n canonical_json(request) )
scope = (merchant_id, livemode, key)

A. Redis fast path (PR 4b; skipped if Redis is unavailable)
   v = SET idem:{m}:{mode}:{key} "IN_PROGRESS|fp|token" NX PX 60s
   if not acquired:
      stored = GET
      if stored.fp != fp                   → 422 IDEMPOTENCY_KEY_REUSED
      if stored COMPLETED                  → go to D (replay from MySQL)
      if stored IN_PROGRESS                → peek MySQL (D); if no record → 409 REQUEST_IN_PROGRESS, Retry-After: 1

B. Execute (always)
   BEGIN
     ... business writes (payment, history; outbox from Phase 6) ...
     INSERT idempotency_records (scope, fp, resource, status, response)    ← last statement
   COMMIT
   → Redis: SET "COMPLETED|fp" PX 24h  (best effort)
   → respond, Idempotency-Replayed: false

C. If B fails
   duplicate primary key on idempotency_records → rollback everything, go to D
   anything else (validation, 409 state, 5xx)   → rollback; Redis: delete our lease only if
                                                   it still holds our token; return the error

D. Decide from MySQL
   record = SELECT ... WHERE scope
   none                → (from A) 409 REQUEST_IN_PROGRESS · (from C) impossible, 500
   record.fp != fp     → 422 IDEMPOTENCY_KEY_REUSED
   otherwise           → replay record.response_status + response_body, Idempotency-Replayed: true
```

### 2.3 Why the record is inserted *last* (and has no IN_PROGRESS state)

The blueprint inserts `IN_PROGRESS` first and updates it to `COMPLETED` at the end, **in the same transaction**. Another transaction can never see the `IN_PROGRESS` row (it's uncommitted), so the state is invisible and the update is a wasted write. Every request in Phases 4–9 is **one local transaction** (the saga makes Phase 7 asynchronous after commit), so in MySQL:

> **A record exists ⇔ the work committed ⇔ the response is final.**

"In progress" is only ever visible in Redis, which is where it's useful. The trade-off of inserting last:

| | Insert first, update last (blueprint) | **Insert last (proposed)** |
|---|---|---|
| Writes per request | 2 (insert + update) | **1** |
| Concurrent duplicate on the DB-only path | Blocks at the start, wastes no work | Does the business work, blocks on the final insert, rolls back |
| States in the table | IN_PROGRESS (never visible), COMPLETED | none: existence is the state |

Concurrent duplicates on the DB path only happen when Redis is unavailable, and wasted work there is a rolled-back insert, so simplicity wins.

### 2.4 What is recorded, and what is not

**Rule: a record is written only when the request committed a change.** No change, no record.

| Outcome | Recorded? | Retry with the same key |
|---|---|---|
| `201` create, `200` cancel | Yes, response stored | Replays the same response |
| `400` validation (bad body, unsupported currency, amount over the limit) | No | Re-evaluated. The client can fix the body and retry with the same key (it never ran) |
| `409 INVALID_STATE_TRANSITION` (cancel of an expired payment) | No | Re-evaluated against the current state; same answer, because terminal states don't change |
| `5xx` / timeout / crash before commit | No (rolled back) | Executes again, safely: nothing was committed the first time |
| `422 IDEMPOTENCY_KEY_REUSED`, `409 REQUEST_IN_PROGRESS` | No (they're *about* the key) | Same decision again |

This is **stricter than Stripe**, which (per its docs) also saves a failed result, even a 500, once the endpoint has started executing. We can afford not to: every failure here rolls back completely, so running the request again can't do anything twice. The rule is then the simplest one that's safe: **the only thing a replay ever protects is committed work.**

### 2.5 The fingerprint

Same key + different request is a client bug, and we must not guess which request they meant. The fingerprint detects it:

```
SHA-256( "POST" \n "/v1/payments" \n canonical JSON of the parsed request )
          method and path are written as quoted JSON strings, as shown (§12.2)
```

- **Method and path are included.** Reusing a key from `POST /v1/payments` on `POST /v1/payments/pay_X/cancel` is a 422, not a replay of a payment as if it were a cancel.
- **Canonical JSON of the *parsed* request DTO**, not the raw bytes: properties sorted, no whitespace, `null` and absent treated the same. `{"amount":100,"currency":"INR"}` and `{ "currency" : "INR", "amount" : 100 }` are the same request.
- **Defaults are *not* applied first.** Omitting `capture_method` and sending `"AUTOMATIC"` explicitly count as different. That's conservative: the worst case is a 422 the client can understand, never a wrong replay.
- The body itself is **not stored**, only its hash (it can contain customer references and metadata).

### 2.6 Scope: why `(merchant, mode, key)`

| Choice | Problem it avoids |
|---|---|
| Per **merchant**, not per API key | Key rotation in the middle of a retry loop: the retry arrives with the new API key and must still find the record |
| Per **mode** (test/live) | A developer copies `order-1001` from test traffic into live. Without the mode, the live request would replay a *test* payment |
| Not global | Two merchants both using `order-1001` must not collide, and must not learn that the other used it (no cross-tenant signal) |

`idempotency_key` is stored as `VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin`. MySQL's default collation is **case-insensitive** (`utf8mb4_0900_ai_ci`), which would make `Order-1` and `order-1` the same key, so a different request would get a replay or a 422 it never asked for. Clients treat keys as exact strings, and so must we.

### 2.7 Redis: lease, completion, release, outage

| Redis value | Meaning | TTL |
|---|---|---|
| `IN_PROGRESS\|<fp>\|<token>` | A request owns this key right now. `token` is a random value per attempt | **60 s** lease |
| `COMPLETED\|<fp>` | Committed; the response is in MySQL | **24 h** |

- **Release must be owner-checked.** If request A runs longer than 60 s, its lease expires and B may acquire the key. When A then fails, a plain `DEL` would delete *B's* lease. Release is therefore a Lua compare-and-delete: delete only if the value still holds A's token. (Correctness doesn't depend on this, MySQL does, but it keeps the fast path honest.)
- **Completion is unconditional.** `COMPLETED` is written after the commit, and the commit is the truth, so overwriting any lease is right.
- **The "committed but Redis still says IN_PROGRESS" window.** The blueprint returns 409 until the 60 s lease expires. Proposed: on `IN_PROGRESS`, **peek at MySQL** first; if the record exists, replay. The cost is one primary-key read, only on the rare in-progress path, and the 60 s window disappears.
- **Redis down or slow** (command timeout **200 ms**): skip the fast path and go straight to B. Still exactly once (MySQL), slower under concurrency. Counted in a metric and logged once per minute, not per request. The request is **not** refused.

Contrast with Phase 2, which you'll be asked about: when Redis is down, **API-key verification** falls back to merchant-service, and if that's down too it **fails closed** (503), because there's no other check. **Idempotency falls back to MySQL** and keeps working, because MySQL holds the real guarantee. *Fail open or closed depends on whether a backstop exists.*

### 2.8 Replay returns the original response, not the current state

If `pay_X` was created (`CREATED`) and later cancelled, a retry of the *create* replays `201` with `status: CREATED`. That's the record of what that request did. The current state is one `GET` away. This is how Stripe behaves, and the alternative (re-rendering) would make the same retry give different answers over time, which is exactly what idempotency is meant to prevent.

The response is stored as JSON (about 1.5 KB for a payment) plus the status code. `Location` is rebuilt from `resource_type` and `resource_id`.

### 2.9 Two kinds of idempotency (don't mix them up)

| | **API idempotency (this phase)** | **Consumer idempotency (Phase 6, inbox)** |
|---|---|---|
| Duplicate comes from | A client retrying HTTP | Kafka redelivering an event |
| Key chosen by | The client (`Idempotency-Key`) | Us (`event_id`) |
| Answer to a duplicate | Replay the original response | Do nothing (no response to give) |
| Different payload, same key | 422 | Impossible by construction |

### 2.10 Who calls what (unchanged from Phase 3)

Create and cancel: API keys only. `GET`: API keys and dashboard users, and `GET` never uses idempotency (it changes nothing). The executor runs *after* authentication and the `Idempotency-Key` format check, and *after* Bean Validation of the body. Service-level validation (currency, limits, state) runs inside the transaction, so a rejection there records nothing (§2.4) and releases the lease.

### 2.11 Shared library or not?

The blueprint lists an `idempotency-starter`. Only payment-service exposes money-moving client APIs (payments now, refunds in Phase 9, same service). By the Phase 3 rule, **extract a library when a second consumer appears, not before**. Proposed: build it in payment-service as package `com.paystream.payment.idempotency`, with no dependency on payment classes, so extraction later is a move, not a rewrite.

---

## 3. Technology choices

| Need | Choice | Why |
|---|---|---|
| Authoritative uniqueness | MySQL primary key, same transaction as the business rows | Atomic with the work it protects; survives everything Redis can't |
| Fast lease | Redis `SET key value NX PX` | One atomic command: "create if absent, with expiry". No separate `EXPIRE`, so no lease without a TTL if we crash between commands |
| Owner-checked release | 3-line Lua script (`GET` = token → `DEL`) | Redis runs a script atomically; check-then-delete from Java would race |
| Redis client | Spring Data Redis, Lettuce, command timeout 200 ms | Same stack as the gateway; Lettuce is the Boot default |
| Fingerprint | SHA-256 via `MessageDigest` over Jackson canonical output | Standard; collision risk negligible; no new dependency |
| Purge | `@Scheduled` batched `DELETE … WHERE expires_at < ? LIMIT 1000` | Same pattern as the Phase 3 sweeper; no new infrastructure |

No new services or infrastructure. Redis already runs in Compose for the gateway; payment-service gets its own logical key prefix (`idem:`).

---

## 4. Database design (`V3__idempotency_records.sql`)

```sql
CREATE TABLE idempotency_records (
  merchant_id          BINARY(16)   NOT NULL,
  livemode             BOOLEAN      NOT NULL,
  idempotency_key      VARCHAR(64)  CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  request_method       VARCHAR(10)  NOT NULL,          -- for support/debugging only
  request_path         VARCHAR(255) NOT NULL,          -- ditto; the fingerprint is what's compared
  request_fingerprint  CHAR(64)     CHARACTER SET ascii NOT NULL,   -- SHA-256 hex
  resource_type        VARCHAR(32)  NOT NULL,          -- 'payment' (Phase 9: 'refund')
  resource_id          BINARY(16)   NOT NULL,
  response_status      SMALLINT     NOT NULL,
  response_body        TEXT         CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,  -- not JSON: §12.2
  created_at           DATETIME(6)  NOT NULL,
  expires_at           DATETIME(6)  NOT NULL,          -- created_at + 7 days
  PRIMARY KEY (merchant_id, livemode, idempotency_key),
  KEY idx_idem_expires (expires_at),
  CONSTRAINT chk_idem_status CHECK (response_status BETWEEN 200 AND 299),
  CONSTRAINT chk_idem_fp     CHECK (REGEXP_LIKE(request_fingerprint, '^[0-9a-f]{64}$', 'c')),
  CONSTRAINT chk_idem_key    CHECK (REGEXP_LIKE(idempotency_key, '^[A-Za-z0-9_-]{1,64}$', 'c')),
  CONSTRAINT chk_idem_body   CHECK (JSON_VALID(response_body)),
  CONSTRAINT chk_idem_expiry CHECK (expires_at > created_at)
) ENGINE=InnoDB;
```

Notes:
- **No foreign key to `payments`**: the record will also point at refunds (Phase 9). Both rows are written in one transaction, so there's no orphan to prevent.
- `chk_idem_status` encodes §2.4 in the database: only successes are ever stored.
- **Retention**: 24 h in Redis, 7 days in MySQL (blueprint §7.1). After 7 days the key can be reused and will create a new payment. Size: about 1.5 KB of response JSON plus the row, so roughly 2 KB per mutating request, kept for 7 days. Blueprint §4.3 budgets the transient tables together. This is an estimate, not a measurement.
- **Purge**: hourly, `DELETE FROM idempotency_records WHERE expires_at < ? ORDER BY expires_at LIMIT 1000` in a loop (max 50 batches per run). Short transactions, so no long locks; uses `idx_idem_expires`.

---

## 5. API contract changes

No new endpoints. Behaviour of `POST /v1/payments` and `POST /v1/payments/{id}/cancel`:

| Response | When |
|---|---|
| Original status + body, header **`Idempotency-Replayed: true`** | Same key, same fingerprint, already committed |
| Normal response, header **`Idempotency-Replayed: false`** | First execution |
| **409 `REQUEST_IN_PROGRESS`**, `Retry-After: 1` | Same key currently executing (Redis lease held, no record yet) |
| **422 `IDEMPOTENCY_KEY_REUSED`** | Same key, different method, path or body |
| 400 `IDEMPOTENCY_KEY_MISSING` / `_INVALID` | Unchanged from Phase 3 |

Example 422 (problem+json):

```json
{
  "type": "https://docs.paystream.dev/errors/idempotency-key-reused",
  "title": "Idempotency key reused with a different request",
  "status": 422,
  "code": "IDEMPOTENCY_KEY_REUSED",
  "detail": "This Idempotency-Key was first used with a different request. Use a new key for a new request."
}
```

The detail does not echo the key or describe how the requests differ. The client knows both requests; anything more helps an attacker probe, not the client.

---

## 6. Flows

### 6.1 Retry after a lost response, and a concurrent duplicate (Redis up)

```mermaid
sequenceDiagram
    autonumber
    participant M as Merchant server
    participant P1 as payment-service #1
    participant P2 as payment-service #2
    participant R as Redis
    participant DB as payment_db
    par same key, same body, same instant
        M->>P1: POST /v1/payments (K1, body B)
    and
        M->>P2: POST /v1/payments (K1, body B)
    end
    P1->>R: SET idem:m:test:K1 IN_PROGRESS·fp·t1 NX PX 60s
    R-->>P1: OK (owner)
    P2->>R: SET ... NX
    R-->>P2: nil · GET → IN_PROGRESS, same fp
    P2->>DB: SELECT record (peek)
    DB-->>P2: none
    P2-->>M: 409 REQUEST_IN_PROGRESS · Retry-After 1
    P1->>DB: BEGIN · INSERT payment · INSERT history · INSERT idempotency_record · COMMIT
    P1->>R: SET COMPLETED·fp PX 24h
    P1--xM: 201 pay_X (response lost)
    M->>P2: retry POST (K1, body B)
    P2->>R: SET ... NX → nil · GET → COMPLETED, same fp
    P2->>DB: SELECT record
    P2-->>M: 201 pay_X · Idempotency-Replayed true
```

### 6.2 Redis down: MySQL alone keeps it exactly once

```mermaid
sequenceDiagram
    autonumber
    participant A as Request A
    participant B as Request B (same K1, B)
    participant DB as payment_db
    A->>DB: BEGIN · INSERT payment pA · INSERT record K1
    B->>DB: BEGIN · INSERT payment pB · INSERT record K1
    Note over B,DB: B blocks on A's lock on primary key K1
    A->>DB: COMMIT
    DB-->>B: duplicate key on idempotency_records
    B->>DB: ROLLBACK (pB disappears)
    B->>DB: SELECT record K1 → pA, same fp
    Note over A,B: both clients get 201 pA · one payment exists
```

---

## 7. Code structure

```
services/payment-service/src/main/java/com/paystream/payment/
  idempotency/                         (no imports from payment.*; extractable later)
    IdempotencyScope        record(merchantId, livemode, key)
    IdempotentCall          record(key, method, path, fingerprint)
    RequestFingerprint      SHA-256 over quoted method, quoted path, canonical JSON
    StoredResponse          record(status 2xx only, body, resourceType, resourceId)
    IdempotentResult        record(response, replayed)
    IdempotencyRecordStore  plain SQL via JdbcClient (insert-only; not a JPA entity, §12.2)
    IdempotentExecutor      the algorithm of §2.2, MySQL path (TransactionTemplate inside)
    IdempotencyProperties   paystream.idempotency.retention (7d)
    IdempotencyLeases, RedisIdempotencyLeases, IdempotencyPurgeJob   (PR 4b)
  application/PaymentService   authorizes, then runs create/cancel through the executor
  api/PaymentController        builds the call + fingerprint, renders the stored response,
                               sets Idempotency-Replayed
  resources/db/migration/V3__idempotency_records.sql
```

The transaction boundary moves: `PaymentService.create/cancel` stop being `@Transactional` themselves; the executor opens one transaction around "business work + record insert". The Phase 3 optimistic-lock retry in `cancel` wraps the whole executor call, so a retry re-runs the business work **and** the insert.

---

## 8. Test plan

| Level | Test | Proves |
|---|---|---|
| Unit | `RequestFingerprintTest`: property order and whitespace don't matter; `null` = absent; method, path, any value change → different hash | Fingerprint is canonical and sensitive |
| Unit | `IdempotentExecutorTest` (fake leases + fake store): every branch of §2.2: acquire, reused, in-progress, completed, peek-finds-record, release on failure, duplicate-key → replay | Algorithm, branch by branch |
| IT (MySQL) | `IdempotencyRecordIT`: case-sensitive keys (`Order-1` ≠ `order-1`); scope isolation (merchant, mode); CHECKs; purge deletes only expired rows in batches | Schema does what §4 says |
| IT (HTTP, MySQL) **4a** | Replay returns the same id, body and `Idempotency-Replayed: true`; different body / path → 422 and no new row; validation failure → no record and the same key then works; retry of a successful cancel → 200 replay | Contract |
| IT **4a** | **50 parallel identical creates, no Redis → exactly 1 payment row, 1 record**, every response `201` with the same id | Exit criterion: MySQL alone is enough |
| IT (Redis + MySQL) **4b** | **50 parallel identical creates → exactly 1 payment**; responses only `201` (same id) or `409 REQUEST_IN_PROGRESS` | Exit criterion 1 |
| IT **4b** | **Redis stopped** (container paused) → 50 parallel → exactly 1 payment; requests succeed (no 5xx) | Exit criterion 2 |
| IT **4b** | Crash window: record committed, Redis left `IN_PROGRESS` → retry replays (peek), no 409 | §2.7 optimisation |
| IT **4b** | Lease of request A expired and taken by B; A's release does not delete B's lease | Owner-checked release |
| E2E | `scripts/e2e/phase-04.sh`: create → retry replays same id → different body 422 → 20 concurrent curls → one payment → `docker stop paystream-redis` → retry still replays, a new key still works once → `docker start` | Whole path through the gateway |

The "exactly 1" assertions count rows in MySQL directly, not responses.

---

## 9. Failure scenarios

| Scenario | Behaviour |
|---|---|
| Lost response, client retries | Replay, same id, `Idempotency-Replayed: true` |
| Crash after Redis lease, before commit | Nothing in MySQL. Retry within 60 s: 409 (peek finds nothing); after the lease expires, it executes cleanly |
| Crash after commit, before Redis `COMPLETED` | Retry: Redis says IN_PROGRESS → peek finds the record → replay. No 60 s wait |
| Request slower than the 60 s lease | A duplicate may start; MySQL's primary key makes one of them roll back and replay. Exactly once still holds |
| Redis loses keys (failover, flush, eviction) | Fast path misses; MySQL decides. Exactly once holds |
| Redis down / slow (> 200 ms) | MySQL-only path; concurrent duplicates wait on the row lock instead of getting 409. Metric `paystream_idempotency_redis_unavailable_total` and a rate-limited warning |
| Client reuses a key for a different order | 422, nothing executed |
| Same key in test and live | Independent (scope includes mode) |
| Key reused after 7 days | Treated as new (documented retention) |
| MySQL down | 503 as in Phase 3. Redis lease is released (or expires); nothing half-written |

---

## 10. Learning topics (→ `docs/learning/phase-04-concepts.md`)

What "idempotent" means (and why HTTP POST isn't) · at-most-once vs at-least-once vs "effectively once" · the lost-response problem · leases vs locks, and why a lock that can be lost is only a hint · `SET NX PX` and why one command matters · owner tokens and compare-and-delete (Lua atomicity) · unique constraints as concurrency control · fingerprints and canonical JSON · collations and case sensitivity · fail open vs fail closed depends on the backstop · replay vs re-render · API idempotency vs consumer idempotency.

---

## 11. Decisions (please review)

| # | Decision | Recommendation |
|---|---|---|
| **P4-1** | MySQL primary key in the business transaction is the guarantee; Redis is only a fast path | **Yes** (§2.1). Same as the blueprint |
| **P4-2** | Insert the record **last**, one write, no IN_PROGRESS state in MySQL (blueprint: insert first, update last) | **Yes** (§2.3). The blueprint's IN_PROGRESS row is never visible to anyone |
| **P4-3** | Record only committed successes; validation errors and state conflicts are re-evaluated on retry | **Yes** (§2.4) |
| **P4-4** | Fingerprint = method + path + canonical JSON of the parsed request; defaults not applied | **Yes** (§2.5) |
| **P4-5** | Scope `(merchant, mode, key)`; case-sensitive `ascii_bin` key column (blueprint: `(merchant, key)`) | **Yes** (§2.6) |
| **P4-6** | On Redis `IN_PROGRESS`, peek at MySQL before answering 409 | **Yes** (§2.7). Removes the blueprint's 60 s crash window |
| **P4-7** | Redis unavailable → MySQL-only path, never refuse the request | **Yes** (§2.7). Blueprint F9 |
| **P4-8** | Build inside payment-service (`…payment.idempotency`), not a shared starter yet | **Yes** (§2.11). No second consumer exists |
| **P4-9** | Two PRs: **4a** MySQL-only (already meets "exactly once"), **4b** Redis fast path + purge + E2E | **Yes**. 4a proves the guarantee without Redis, so 4b can only make it faster, never more correct |

---

## 12. Implementation notes (PR 4a: MySQL-only idempotency)

### 12.1 What was built

- **`V3__idempotency_records.sql`**: the table of §4, primary key `(merchant_id, livemode, idempotency_key)` with a case-sensitive `ascii_bin` key column, and five `CHECK`s (2xx status only, fingerprint shape, key shape, body is valid JSON, expiry after creation).
- **`idempotency` package** in payment-service (§7), with no dependency on payment classes.
- **`IdempotentExecutor`**: look up → run the work and insert the record in one transaction → on any failure, look up again and replay the winner if a same-key request committed first. Metric `paystream_idempotency_requests_total{outcome=executed|replayed|lost_race|reused}`.
- **create and cancel** run through it. Authorization (`requireApiKey`) runs **before** the lookup, so a dashboard user who sends an existing key gets 403, never someone else's replay. The Phase 3 optimistic-lock retry in cancel now wraps the whole idempotent execution.
- **Responses**: the controller returns the stored JSON text for the first response and for every replay, with `Idempotency-Replayed: false|true`. `Location` is rebuilt from the stored resource id.
- No Redis yet: the 409 `REQUEST_IN_PROGRESS` path, the purge job and the E2E script are PR 4b.

### 12.2 Changes from the design (and why)

| Change | Why |
|---|---|
| `response_body` is `TEXT` + `CHECK (JSON_VALID(...))`, not `JSON` | Found while testing through the gateway: MySQL's `JSON` type **normalises** stored documents (reorders keys, writes `"id": "…"` with a space). A replay was valid JSON but not byte-identical to the first response, and a naive client parser (our own E2E helper) read the two differently. `TEXT` returns the exact bytes; `JSON_VALID` keeps the guarantee that it's JSON. We never query inside the body, so the `JSON` type bought nothing |
| Fingerprint writes method and path as JSON strings | `method \n path` is ambiguous: `"POST\n/a" + "b"` and `"POST" + "/a\nb"` join to the same text. Our method is always `POST`, but a path variable decodes `%0A`. Quoting escapes newlines, so the field boundaries can't move. Caught by `RequestFingerprintTest.separatorsCannotBeForgedAcrossFields` |
| The executor re-checks the record after **any** failure, not only a duplicate key | Two cancels with the same key: the loser's work fails *before* its insert, with "already CANCELLED" from the state machine (or an optimistic-lock conflict). Without the re-check, the second client gets a 409 for a cancel that succeeded. With it, both get the same 200 |
| Records written with `JdbcClient`, not a JPA entity | Spring Data's `save()` on an entity with an assigned key does `merge`: SELECT, then UPDATE an existing row. This table must never be updated; a failing `INSERT` *is* the guarantee. `JdbcClient` joins the JPA transaction on the same connection |
| The `IdempotencyLeases` interface is not in 4a | Nothing would implement it but a no-op. It arrives with its Redis implementation in 4b |
| Added `chk_idem_key` | Same rule as the header validation, enforced again by the database |

### 12.3 Evidence

| Check | Result |
|---|---|
| `./mvnw clean spotless:check verify` (whole repo) | ✅ **375 tests**, 0 failures (346 before + 15 unit + 14 IT): payment 198 unit + 41 IT |
| **Exit criterion: 50 parallel identical creates → exactly 1 payment, with no Redis** | ✅ `IdempotencyApiIT`: 1 payment row, 1 record, 1 history row; 50 × `201` with one id; exactly 1 `executed` and 49 `replayed` + `lost_race` |
| The lost race, made deterministic | ✅ The test holds an uncommitted record. The request blocks on the primary key (still blocked after 700 ms); after the commit it replays the winner, and its own payment is rolled back (0 rows). 3 of 3 runs green. The parallel test alone hit the race in 4 of 5 runs (0 lost races in one run), which is why this test exists |
| Mutation check | ✅ With the re-check after failure disabled, the race test and both parallel tests fail: the losers get **500**, not a replay. There was still only one payment (the primary key held); the clients just got wrong answers |
| 20 parallel identical cancels | ✅ all `200`, identical bodies, exactly 1 `CANCELLED` history row |
| Contract | ✅ byte-identical replay with the same `Location`; formatting and property order don't matter; different body or endpoint → 422, nothing runs and the key isn't echoed; a rejected request leaves no record and the key then works; a retried cancel replays 200; a replay shows the original `CREATED` after a later cancel; scope per merchant and mode; `Order-1` ≠ `order-1`; a user with an existing key → 403 |
| Real stack (Compose MySQL, all three services, through the gateway) | ✅ V3 applied over the Phase 3 schema; retry → `Idempotency-Replayed: true`, body byte-identical (`cmp`); different body → 422; 20 concurrent curls with one key → 1 record, all `201`; Phase 3 E2E 21/21; Phase 2 E2E 13/13 |
| gitleaks | ✅ no leaks |

No performance figures: nothing was load-tested.

---

## 13. Implementation notes (PR 4b: Redis fast path, purge, E2E)

### 13.1 What was built

- **`IdempotencyLeases` / `RedisIdempotencyLeases`**:
  - acquire with one `SET key value NX PX 60000`;
  - release with a Lua compare-and-delete (only our token, only `IN_PROGRESS`);
  - complete with `SET … PX 24h`;
  - key `idem:{merchantId}:{test|live}:{key}`;
  - every Redis failure (down, or slower than the 200 ms command timeout) becomes "unavailable": metric `paystream_idempotency_redis_unavailable_total{operation}` and at most one warning a minute.
- **`IdempotentExecutor`** gained step A of §2.2:
  - held with another fingerprint → 422;
  - held → peek at MySQL: committed → replay (and repair a stale `IN_PROGRESS` to `COMPLETED`); not committed → **409 `REQUEST_IN_PROGRESS`, `Retry-After: 1`**;
  - Redis says `COMPLETED` but MySQL has no record → MySQL wins and the request runs;
  - success → `COMPLETED`; failure → lease released.
- **`Retry-After`** in the shared error contract: `PaystreamException.retryLater(...)`; the web starter sends whole seconds, rounded up, never `0`.
- **`IdempotencyPurgeJob`**: hourly; deletes expired records in batches of 1000, at most 50 batches per run, via `idx_idem_expires`. Can be switched off (`paystream.idempotency.purge.enabled`).
- **`SchedulingConfig`**: `@EnableScheduling` moved off the expiry sweeper's conditional class (see §13.2).
- **`scripts/e2e/phase-04.sh`** (`make e2e`; Phase 3 moved to `make e2e-03`).

### 13.2 Changes from the design (and why)

| Change | Why |
|---|---|
| An acquired lease still checks MySQL before running (one primary-key `SELECT`) | Redis keeps keys for 24 h, MySQL for 7 days, and Redis can lose keys. Without the check, a retry on day 3 would run the work and only then hit the duplicate key. One indexed read on first execution is cheap; the design's "no DB access on the fast path" applied only to the 409 path, and that still holds |
| `@EnableScheduling` moved to its own unconditional `SchedulingConfig` | It sat on `ExpirySweeperSchedule`, which only exists when the sweeper is enabled. Switching the sweeper off would have silently stopped the purge job too |
| `release` refuses to delete a `COMPLETED` key even if the token matches the end of the value | Defence in depth: only leases are released; completion is final |
| The E2E plants an `IN_PROGRESS` lease to test 409 | Found while running it: in one run a 20-request burst produced **zero** 409s (the first request finished before the rest arrived), so a check that "every 409 carries `Retry-After`" passed without checking anything. The script now plants a lease using the real key layout and the fingerprint Redis recorded, so the gateway's handling of 409 + `Retry-After` is tested every run. The burst still runs and reports its own 201/409 split (2 of 20 were 409 in the final run) |

### 13.3 Evidence

| Check | Result |
|---|---|
| `./mvnw clean spotless:check verify` (whole repo) | ✅ **392 tests**, 0 failures: payment 206 unit + 49 IT, web-starter 13 |
| **Exit criterion 1: 50 parallel identical creates → exactly 1 payment** (Redis up) | ✅ `IdempotencyApiIT`: 1 payment, 1 record; every response is `201` (one id) or `409 REQUEST_IN_PROGRESS` with `Retry-After: 1`; outcome counters add up to 1 executed + 49 others |
| **Exit criterion 2: Redis killed → still correct** | ✅ `IdempotencyRedisIT` **pauses the Redis container** during 50 parallel creates: all `201`, one id, 1 payment, 1 record, ≥ 50 recorded fallbacks, **one** warning in the log; after unpausing, a new create is marked `COMPLETED` in Redis again |
| Each Redis branch, set up deterministically | ✅ in progress → 409 + `Retry-After`; held with a different body → 422; crash after commit (`IN_PROGRESS` left behind) → replay and repair; `COMPLETED` in Redis without a MySQL record → runs; failed request → lease gone, retry runs immediately; release deletes only its own lease; completed key lives 24 h |
| Purge | ✅ batches of 2, at most 2 per run: deletes 4, then 1, then 0; an unexpired record survives |
| Stability | ✅ both idempotency IT classes run 3× more, all green |
| `scripts/e2e/phase-04.sh` (Compose MySQL + Redis, all three services, through the gateway) | ✅ **18/18** (first recorded as "19/19": a miscount, the script has 18 checks; corrected in Phase 5), including `docker stop paystream-redis`: an old retry still replays from MySQL, new payments work once, 20 identical creates → one id, Redis back → normal |
| Phase 3 and Phase 2 E2E on the same stack | ✅ 21/21 and 13/13 |
| Live metrics after the runs | executed 15, replayed 76, lost_race 8, in_progress 3, reused 3; Redis fallbacks 46 (two outages), 1 warning logged |
| gitleaks | ✅ no leaks |

No performance figures: nothing was load-tested. The claim that Redis protects the connection pool under a retry storm is design reasoning (§2.1), not a measurement. Phase 15 measures it.

### 13.4 Known limitations

- **Slow (not down) Redis adds latency.** A first request makes 1 Redis call before MySQL and 1 after (a duplicate makes up to 4 before: `SET`, `GET`, and one retry of both), each allowed 200 ms. A Redis that answers in 190 ms slows every request without ever counting as "unavailable". A circuit breaker that stops trying for a while is Phase 11.
- **The lease is 60 s.** A request slower than that can overlap a duplicate. MySQL still allows only one commit, so the effect is wasted work, not a double payment.
- **After 7 days a key is new again** (documented retention). A client retrying a week-old request creates a new payment.

