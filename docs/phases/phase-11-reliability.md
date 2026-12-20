# Phase 11: Reliability (circuit breakers, bulkheads, load shedding, graceful shutdown)

| | |
|---|---|
| **Status** | Design **approved** (P11-1..12, §11). **11a** (§12), **11b** (§13), **11c** (§14) merged; tagged `phase-11` |
| **Branch** | `phase/11-reliability` (design) |
| **Blueprint sections** | §14.1 (Resilience4j policy matrix), §14.2 (retry-storm prevention), §14.3 (graceful degradation ladder), §13.1 (pool sizing), §19.2 row 11 |
| **Exit criteria (blueprint §19.2)** | **A fault-injection suite (Toxiproxy) passes.** |
| **Planned PRs** | **11a** the acquirer path: circuit breakers, bulkhead for inquiries, a never-sent capture or refund is retried instead of cancelling the payment; Toxiproxy test support · **11b** the edge and the data stores: database outage → 503 + `Retry-After` (not 500), confirms shed when the outbox is stuck, gateway fast-fail per backend, local rate limit when Redis is down · **11c** graceful shutdown (readiness first, outbox lease handed over, consumers and schedulers drained), the fault-injection suite runner, E2E, learning doc |
| **Headline challenges** | (1) **A breaker that "fails fast" can turn a 2-second blip into hundreds of cancelled payments** unless "not sent" stays retryable after the pivot (§2.3). (2) **Bulkheads must sit where the threads are**: in authorization-service the real limit is the Kafka consumer's 4 threads, not a semaphore of 50 (§2.4). (3) **Retries multiply across layers**: the blueprint's in-call retries on `/status` would sit on top of the saga's scheduled inquiries (§2.5). (4) **Today a database outage is a 500 and a Redis outage switches rate limiting off** (§2.6, §2.8). (5) **Shutdown is not "stop the JVM"**: traffic must stop arriving before work stops being accepted (§2.9) |

---

## 1. Business problem

Every earlier phase made the **happy path** and the **crash** correct: idempotency, the outbox, the inbox, sagas with inquiries, leases. Phase 11 is about the space in between, when a dependency is **slow, flaky or briefly gone** but not dead. That is the most common failure in production, and the one that hurts most:

- **The acquirer answers in 8 s instead of 200 ms.** Each authorization holds one of authorization-service's 4 consumer threads for the 2 s read timeout. Commands queue behind them, the saga's 30 s deadlines expire, and inquiries add more load to the slow bank.
- **The acquirer refuses connections for 3 seconds** (a deploy at the bank). Today every automatic capture in those 3 seconds fails as `acquirer_unreachable`. The saga then **cancels the payment and voids the authorization**: a customer who paid loses the order. Every refund in those 3 seconds fails too, and the merchant has to start it again.
- **MySQL stalls for 10 seconds.** Every API request waits 2 s for a connection, then answers **500 `internal_error`**. Clients take that as a bug, not "try again", and some retry at once.
- **Redis is down.** The gateway's rate limiter **fails open**: no limit at all, at the exact moment the system is weakest.
- **A rolling deploy.** The instance being replaced still gets requests from the load balancer while it shuts down. Its outbox relay holds a 10 s lease that nobody can take over until it expires.

Phase 11 makes each of these **degrade predictably**:
- the bank's trouble stays at the bank;
- nobody loses a payment to a blip;
- clients get a 503 with `Retry-After` instead of a 500;
- a deploy drops no request.

The exit criterion asks us to **prove it with injected faults** (Toxiproxy), not to describe it.

### 1.1 What Phase 11 delivers

- **11a:**
  - Resilience4j **circuit breakers** on the acquirer: one for operations, one for inquiries (§2.2).
  - A **bulkhead** that keeps inquiries from taking every consumer thread (§2.4).
  - **Never-sent capture/refund/void are retried** by the payment side instead of cancelling or failing (§2.3).
  - Toxiproxy test support in `paystream-test-support`.
- **11b:**
  - Database unavailability → **503 `SERVICE_UNAVAILABLE` + `Retry-After`** in every service (§2.6).
  - payment-service **sheds confirms** when its outbox is stuck (blueprint §14.3, §2.7).
  - The gateway **fails fast per backend** and keeps a **local rate limit** when Redis is down (§2.8).
- **11c:**
  - **Graceful shutdown**: readiness goes down first, in-flight requests finish, consumers commit, schedulers drain, and the outbox lease is released (§2.9).
  - The **fault-injection suite**: a JUnit tag plus a runner script and a table of faults (§8).
  - E2E with SIGTERM under load, and the learning doc.

Out of scope: retry budgets as a library (§2.5 explains why we don't need one), adaptive concurrency limits, and multi-region (blueprint §14.4).

---

## 2. System design

### 2.1 Where the time goes: every remote call today

| Caller → callee | Timeout today | Retry today | Breaker | Bulkhead | On failure today |
|---|---|---|---|---|---|
| authorization → acquirer `/authorize`, `/capture`, `/void`, `/refund` | connect 500 ms, read 2 s | none (P7-9) | **none** | consumer threads (4) | connect fail → FAILED `acquirer_unreachable`; read timeout → UNKNOWN → inquiry |
| authorization → acquirer `/status` | same | none in-call; **the saga schedules inquiries** (backoff) | **none** | same 4 threads | UNKNOWN again → next inquiry |
| gateway → backends (route) | connect 1 s, response 10 s | none | **none** | Netty (non-blocking) | 502/504 |
| gateway → merchant-service key verify | 2 s | none | none | — | 503 `auth_unavailable` for uncached keys; cached keys keep working |
| gateway → Redis (rate limit) | 200 ms | — | — | — | **fail open (no limit)** |
| payment → Redis (idempotency) | 200 ms | — | — | — | DB-only idempotency (Phase 4) ✅ |
| any service → MySQL | Hikari connect 2 s | consumers: retried by the error handler; HTTP: none | — | pool (10) | consumers ✅ retry; **HTTP: 500** |
| relays → Kafka | delivery 5 s | backoff loop | — | — | rows wait; payments still accepted ✅ |
| notification → merchant webhook | 3 s / 10 s | DB schedule | per host limit | 5 per host | ✅ (Phase 10) |

The ✅ rows were designed in earlier phases and only get fault tests now. The bold cells are this phase's work.

### 2.2 Circuit breakers on the acquirer (11a, P11-2, P11-3)

**What a breaker buys us.** When the bank is down, every call costs a connect attempt (≤ 500 ms) or a full read timeout (2 s) before it fails. A breaker notices the failure rate and **stops calling for a while**:
- calls fail in microseconds instead of seconds;
- consumer threads stay free;
- the bank isn't hammered while it recovers.

After the wait it lets a few **probe** calls through (half-open) and closes again if they succeed.

**Two breakers, not one** (P11-2). Blueprint §14.1 shares one breaker between operations and `/status`. But Phase 9c's simulator can switch **only `/status`** off (the status-outage switch), which is a realistic failure: the read API and the money API are often separate services at a bank. With one shared breaker, a broken status endpoint would block authorizations that would have worked.
- `acquirer-operations`: authorize, capture, void, refund.
- `acquirer-status`: inquiries.

**What counts as a failure** (P11-3): a connect failure, a read timeout, a connection reset, and HTTP 5xx/429. A **decline** or a 4xx validation answer is a *successful* call: the bank is working and said no.

| Setting | Value | Why (no load data yet: revisit in Phase 15) |
|---|---|---|
| sliding window | 20 calls (count-based) | blueprint §14.1; small enough to react within seconds at low traffic |
| minimum calls | 10 | don't open on 1 failure out of 2 calls |
| failure rate | 50 % | blueprint |
| slow call | ≥ 1.5 s counts as slow; open at 80 % slow | the read timeout is 2 s: mostly-slow is "about to time out" |
| open for | 30 s | blueprint; shorter than the saga's inquiry backoff total |
| half-open probes | 5 | blueprint |

**What an open breaker answers.** No request is sent, so this is the "never sent" case:
- an operation → `Failed(ACQUIRER_UNREACHABLE)`;
- an inquiry → `Unknown(ACQUIRER_UNREACHABLE)`.

These are the same outcomes as a refused connection, so **no contract or saga change is needed for the breaker itself**. The metric gets a distinct tag (`outcome=short_circuited`) so dashboards can tell them apart.

**In-call retry of a refused connection** (blueprint: "retry only on connect failures, max 2, jittered"). Accepted for **operations only**, at most 1 extra try after 50–150 ms. It's safe because nothing was sent, and it catches a bank instance that is restarting. The retry goes *through* the breaker, so it counts.

### 2.3 Challenge: "never sent" must stay retryable after the pivot (11a, P11-4)

Today:

| Operation | `Failed(ACQUIRER_UNREACHABLE)` means… | …and the saga does |
|---|---|---|
| authorize | the bank never saw it | payment FAILED `acquirer_unreachable`. **Correct**: before the pivot, the merchant retries with a new idempotency key |
| capture | the bank never saw it; the authorization still holds the funds | **AUTOMATIC: cancel + void; MANUAL: back to AUTHORIZED** |
| void | the bank never saw it | retried as `void:n+1` ✅ (P7-6) |
| refund | the bank never saw it | **refund FAILED; the merchant must start a new one** |

**The flaw.** For capture and refund, "never sent" is treated like "the bank refused". A 3-second outage at the bank would:
- cancel every automatic payment that was due to capture in those 3 seconds, so customers lose orders;
- fail every refund in those 3 seconds.

An open breaker makes it worse: it turns a 30 s window into **certain** cancellations, because every call in it fails "never sent" in microseconds.

**Decision (P11-4).** After the pivot, a never-sent operation is **retried by its owner**. The reason is that the next attempt can't double-move money: nothing reached the bank.
- **Capture:** on `CaptureFailed(acquirer_unreachable)` the saga schedules `capture:n+1` with backoff (1 s, 2 s, 5 s, 10 s, 30 s, then every 60 s) until the authorization's expiry window. Only then does it fall back to today's behaviour (AUTOMATIC → cancel + void). A real refusal (`acquirer_rejected_request`) keeps today's behaviour at once.
- **Refund:** on `OperationFailed(acquirer_unreachable)` the refund process retries with the **same schedule**, up to 1 h, then FAILED as today. The refund stays `pending` for the merchant meanwhile.
- **Void:** unchanged (it already retries).
- **Authorize:** unchanged (fails fast; that is what the breaker is for).

How the next attempt is identified: as today for voids (P7-6), a never-sent attempt **moves to a new request id** (`…:capture:2`, `…:refund:<seq>:2`). authorization-service's "one POST per request id" rule (7b) stays untouched. The bank sees one request id per real POST.

This changes payment-service's saga and refund process (code), not the event contracts: `CaptureFailedV1.failure_code` and `OperationFailedV1.failure_code` already carry `acquirer_unreachable`.

> **Refund request ids** are `<payment>:refund:<n>` today (9b), with n = the refund's sequence. A never-sent retry needs a distinct id per POST: `<payment>:refund:<n>.<try>`. The acquirer simulator and reconciliation only treat it as an opaque string, so no contract changes. Two places read the sequence back out of the id, and both learn to stop at the dot, each with a test in 11a:
> - payment-service's `RefundRepository` lookup for a bank reply;
> - reconciliation-service's matcher (the activity file shows the try that went through).
>
> This amends P9-4's "a failed refund is never retried under a new number": the *refund* keeps its number; only the *POST* gets a try suffix, and only when the earlier POST never reached the bank.

### 2.4 Challenge: put the bulkhead where the threads are (11a, P11-5)

Blueprint §14.1 says "semaphore 50 per acquirer" and "10" for `/status`. But authorization-service calls the bank **from its Kafka consumer threads**: `concurrency: 4` per instance. At most 4 calls are ever in flight, so a semaphore of 50 never limits anything.

The real risk is different. Commands and inquiries share the same 4 threads. When `/status` hangs for 2 s per call while the saga sends many inquiries, **all 4 threads end up waiting on inquiries**, and authorizations queue behind them.

**Decision (P11-5).**
- **Inquiry bulkhead = 2** of the 4 consumer threads (a semaphore, no wait). An inquiry that finds the bulkhead full answers `Unknown(ACQUIRER_UNREACHABLE)` at once, and the saga's backoff tries again later. Operations always keep ≥ 2 threads.
  - **Corrected in Phase 14 (P14-11).** "The saga's backoff tries again later" was the flaw: a refused inquiry spent a whole backoff step (2 s → 10 s → 60 s → 5 m) without asking the bank. After a bank outage the inquiries fall due together, the bulkhead refuses most of them, and payments slid to the 5-minute step or STUCK (F12, `docs/phases/phase-14-failure-testing.md`). Now an inquiry answered `acquirer_unreachable` (never sent) is asked again after 5 s ±50 % and spends no step, at most 30 times per inquiry phase.
- **No operations bulkhead**: the consumer concurrency already is one. It's documented as the bulkhead, with a test showing that 4 slow authorizations hold exactly 4 calls.

### 2.5 Challenge: retry at one layer only (P11-6)

Blueprint §14.2 asks for "retries at one layer only" and §14.1 asks for "3 in-call retries with backoff on `/status`". Those two contradict each other here: the saga **already** schedules inquiries (1 s, 2 s, 4 s, 8 s… then STUCK and reconciliation). In-call retries would multiply them: 3 × N inquiries against a bank that is already struggling.

**Decision (P11-6): no in-call retries for inquiries.** Every retry in the system lives in exactly one place:

| What | Who retries | How |
|---|---|---|
| a lost or unknown acquirer answer | payment-service saga / refund process | scheduled inquiries (Phase 7) |
| a never-sent capture/refund/void | payment-service | scheduled re-attempt (P11-4) |
| a refused connection (operations) | authorization-service | 1 in-call retry, 50–150 ms (§2.2) |
| a failed Kafka publish | outbox relay | backoff loop (Phase 6) |
| a failed event handling (DB) | each consumer's error handler | backoff, unlimited (Phase 8) |
| a failed webhook | notification-service | DB schedule (Phase 10) |
| anything at the HTTP edge | **the client** | `Retry-After` (§2.6) |

The gateway never retries. A **retry budget** (§14.2 item 1) protects against clients of a synchronous call that retry blindly. Our in-service retries are already bounded and scheduled, so a budget library would protect nothing extra. It's not built (P11-6), and the reason is documented.

### 2.6 Challenge: a database outage is not a bug (11b, P11-7)

Today a request that can't get a connection within Hikari's 2 s, or whose query fails with a lock-wait timeout, goes to the catch-all handler: **500 `internal_error`**. For a client that means "our bug, don't retry the same thing". It should mean "we are temporarily unable: retry later".

**Decision (P11-7).** In `paystream-web-starter`'s problem handler:
- `CannotGetJdbcConnectionException`, `DataAccessResourceFailureException`, `TransientDataAccessException` (lock-wait timeout, deadlock), `QueryTimeoutException` → **503 `SERVICE_UNAVAILABLE`, `Retry-After: 1`**;
- logged at WARN with a counter `paystream.http.unavailable{cause=db}`.

The money path is still safe to retry:
- every write is in one transaction (nothing partial is committed);
- the idempotency key makes a retried POST return the original result, or redo the request if it never committed.

**A query timeout** (blueprint §14.1: "query timeout 5 s") is added as a JDBC default (`spring.jdbc.template.query-timeout: 5s`; `jakarta.persistence.query.timeout` for JPA in payment-service and merchant-service). A runaway query then frees its connection instead of holding it forever.

### 2.7 Shedding confirms when the outbox is stuck (11b, P11-8)

Blueprint §14.3 says: "Kafka down → writes accepted, lifecycle stalls, the edge sheds confirms after outbox age > 5 min."

Why shed at all? A confirmed payment whose `payment.authorize` command sits in the outbox can't move forward: the customer waits at checkout. After 5 minutes it's kinder to say "try again later" at once than to accept more payments that will all sit there.

**Decision (P11-8).**
- payment-service measures the **age of the oldest unpublished outbox row**. A query every 5 s (on the index the relay already uses), exposed as the gauge `paystream.outbox.oldest_unpublished_age_seconds`.
- When it exceeds `paystream.shedding.outbox-age` (5 min), **confirms** (`POST /v1/payments` with `confirm: true`, `POST …/confirm`, `POST …/capture`, refunds) answer **503 `SERVICE_UNAVAILABLE`, `Retry-After: 30`** *before* doing anything.
- Reads, cancels and creation without confirm still work.
- The shedding lives in payment-service, not the gateway, because payment-service is the one that knows its outbox.

### 2.8 The gateway: fail fast per backend, and keep limiting without Redis (11b, P11-9, P11-10)

**Per-backend breaker** (P11-9). When payment-service is down or overloaded, each request through the gateway costs up to the connect timeout or the 10 s response timeout. A Resilience4j breaker **per route** (payments, merchants, webhooks, ledger…) answers **503 + `Retry-After`** in microseconds while it is open:
- only connect failures, 5xx and timeouts count;
- 4xx doesn't count (it's the client's mistake).

One backend's outage then can't hold connections that another backend's requests need.

**Local rate limit when Redis is down** (P11-10). Failing open was chosen in Phase 2 as "availability over strictness". But "no limit" during an incident means a single client can flood payment-service exactly when it's weakest. Instead, the gateway falls back to an **in-memory token bucket per instance**:
- each instance gets capacity and refill divided by `paystream.gateway.instances` (default 1 locally, set in deployment);
- the counter `paystream.ratelimit.fallback` replaces `fail.open`.

Limits are approximate during the outage (per instance, not global). That's the documented trade-off.

**Key verification** already degrades well: cached keys keep working, and uncached ones answer 503 `auth_unavailable` (Phase 2/6). Phase 11 only adds its fault test.

### 2.9 Graceful shutdown: stop traffic, then stop work (11c, P11-11)

What happens today on SIGTERM:
- `server.shutdown: graceful` lets in-flight HTTP requests finish (20 s per phase) ✅;
- Kafka containers stop after the current record and commit ✅;
- the outbox relay stops its loop ✅;
- but **readiness isn't switched first**, so a load balancer keeps sending requests that hit a closing server;
- and **the relay keeps its lease**, so for up to 10 s (`lease-ttl`) no instance publishes.

> **Correction (11c, §14.1 rows 1–4):** the last bullet was wrong. The relay has released its lease on a graceful stop since Phase 6. Readiness is switched by Spring Boot on every close, but the web server stops accepting in the same moment, which is what the drain delay fixes. Schedulers already finish their running task. The order actually built is in §14.1 row 4.

**Decision (P11-11): an explicit shutdown order**, the same in every service:
1. **Readiness → `REFUSING_TRAFFIC`** (Spring Boot does this when probes are enabled: `management.endpoint.health.probes.enabled: true`). Then wait `paystream.shutdown.drain-delay` (default 5 s locally, 15 s in ECS, longer than the load balancer's health-check interval) **while still serving**, so the load balancer stops sending new requests.
2. **The HTTP server stops accepting** and finishes in-flight requests (graceful, ≤ 20 s).
3. **Schedulers stop** (saga scheduler, refund scheduler, delivery scheduler, recon poller) and wait for running work. notification-service already does this; the others get the same treatment.
4. **Kafka listeners stop**: finish the current record, commit.
5. **The outbox relay stops and releases its lease** (`DELETE … WHERE owner = me`), so another instance takes over at its next lease attempt (≤ 1 s), not after 10 s.
6. Then the connection pools close.

A forced kill at any point is still safe (the earlier phases' chaos tests); graceful shutdown is about **not producing errors** during planned deploys.

### 2.10 What a client sees

| Situation | Answer | Client should |
|---|---|---|
| a backend's breaker open (gateway) | 503 `service_unavailable`, `Retry-After: 5` | retry later, same idempotency key |
| database unavailable | 503, `Retry-After: 1` | retry, same idempotency key |
| outbox stuck > 5 min | 503 on confirms, `Retry-After: 30` | retry later |
| acquirer breaker open | `payment.failed`, `failure_code: acquirer_unreachable` (async) | new payment attempt later |
| capture during a bank blip | nothing visible; captured a few seconds later | — |
| rate limited (Redis down or not) | 429, `Retry-After` | slow down |

---

## 3. Technology choices

| Need | Choice | Why / rejected |
|---|---|---|
| Circuit breaker, bulkhead | **Resilience4j 2.4.0 core modules** (`resilience4j-circuitbreaker`, `-bulkhead`, `-micrometer`), wired by hand in a small `paystream-resilience` setup | Resilience4j 2.4.0 publishes `resilience4j-spring-boot4`, but annotations (`@CircuitBreaker`) hide which outcome counts as a failure. Our outcomes are values, not exceptions (`AcquirerOutcome`), so we need the programmatic `CircuitBreaker.onResult` API anyway. **Spring Framework 7's** `@Retryable`/`@ConcurrencyLimit` have no circuit breaker: rejected. Hystrix is dead |
| Gateway breaker | Resilience4j `resilience4j-reactor` operator in our own `GlobalFilter` | Spring Cloud CircuitBreaker would add another abstraction layer for one filter |
| Fault injection | **Toxiproxy** via `org.testcontainers:testcontainers-toxiproxy` 2.0.5 (image `ghcr.io/shopify/toxiproxy`) | TCP-level faults (latency, bandwidth, reset, timeout, down) between a service under test and a real MySQL/Kafka/Redis/acquirer. Mocks can't reproduce a half-open TCP connection. Chaos Monkey for Spring Boot breaks only the JVM's own beans |
| Load shedding | our code (outbox age) | It's a business rule, not a generic concurrency limit |

---

## 4. Database design

No new tables. One index check: the outbox-age query is `SELECT MIN(created_at) FROM outbox_events WHERE published_at IS NULL`, served by the relay's existing `(published_at, id)` index. 11b verifies this with `EXPLAIN` in a test.

## 5. Contracts

- **API:** no new endpoints. New **503 `SERVICE_UNAVAILABLE`** answers with `Retry-After` on every service (§2.10), documented in the API docs. `ErrorCode.SERVICE_UNAVAILABLE` already exists.
- **Events:** none changed. `acquirer_unreachable` already exists in both failure-code enums.
- **Metrics (new):**
  - `resilience4j_circuitbreaker_state{name}` and `…_calls{kind}`;
  - `paystream.acquirer.calls{outcome=short_circuited}`;
  - `paystream.http.unavailable{cause}`;
  - `paystream.outbox.oldest_unpublished_age_seconds`;
  - `paystream.shedding.rejected{reason}`;
  - `paystream.ratelimit.fallback`;
  - `paystream.saga.capture_retries`;
  - `paystream.refund.retries`.
- **Configuration (new, all with defaults):**
  - `paystream.acquirer.breaker.*`;
  - `paystream.acquirer.inquiry-bulkhead`;
  - `paystream.saga.capture-retry-schedule`;
  - `paystream.refunds.retry-schedule`;
  - `paystream.shedding.outbox-age`;
  - `paystream.gateway.breaker.*`;
  - `paystream.gateway.instances`;
  - `paystream.shutdown.drain-delay`.

---

## 6. Flows

### 6.1 The bank is down for 40 s (F11-b)

```
t0        acquirer stops accepting connections
t0..t1    authorizations: connect refused (≤ 500 ms each, +1 in-call retry) → payment FAILED acquirer_unreachable
t1        10 of the last 20 calls failed → breaker OPEN
t1..t1+30s authorizations: FAILED acquirer_unreachable in < 1 ms (no connection attempted)
          captures: CaptureFailed(acquirer_unreachable) → saga reschedules capture:n+1 (1 s, 2 s, 5 s, 10 s, 30 s…)
          refunds: same, still pending for the merchant
t1+30s    breaker HALF-OPEN → 5 probe calls → still failing → OPEN again
t0+40s    bank back
t1+60s    HALF-OPEN → probes succeed → CLOSED
          rescheduled captures and refunds go through; nobody's payment was cancelled
```

### 6.2 `/status` hangs, authorizations work (F11-c)

```
t0   simulator status outage (9c switch) + Toxiproxy latency 3 s on /status only
     inquiries: 2 threads busy for 2 s each (read timeout) → the 3rd inquiry at once: Unknown (bulkhead full)
     authorizations: use the other 2 threads; still answered at normal speed
     acquirer-status breaker opens after 10 slow calls; acquirer-operations stays CLOSED
```

### 6.3 A deploy (F11-l, F11-m)

```
t0     SIGTERM to payment-service A (B keeps running)
t0     A: readiness DOWN; still serving for drain-delay (load balancer stops routing within its interval)
t0+5s  A: stops accepting; finishes in-flight confirms (≤ 20 s)
       A: saga scheduler and refund scheduler finish the current pass; Kafka listeners commit
       A: relay releases the outbox lease → B takes it at its next attempt (≤ 1 s)
t0+6s  A exits. Requests during the deploy: 0 errors; outbox publishing paused ≤ 1 s
```

---

## 7. Code structure

```
libs/paystream-resilience/            NEW (11a): Breakers (registry from properties, Micrometer binding),
                                      outcome-based recording helpers; no Spring Boot starter magic
libs/paystream-test-support/          + Toxiproxy (container, proxies for MySQL/Kafka/Redis/HTTP, toxics helpers)
services/authorization-service/       acquirer/ResilientAcquirerClient (breakers, inquiry bulkhead, connect retry)
services/payment-service/             saga: capture retry on never-sent; refund: retry on never-sent;
                                      shedding/OutboxAgeMonitor + ShedConfirmsInterceptor
services/reconciliation-service/      matcher accepts <n>.<try> refund request ids
libs/paystream-web-starter/           503 for data-access unavailability, Retry-After; graceful shutdown order
                                      (drain delay); query timeout defaults
libs/paystream-outbox/                relay releases its lease on stop
services/api-gateway/                 BackendBreakerFilter, local token bucket fallback
scripts/fault/phase-11.sh             runs the fault suite (mvn -Pfault) and prints the fault table
scripts/e2e/phase-11.sh               SIGTERM during load, bank outage with breaker, outbox shedding on Compose
```

---

## 8. Test plan: the fault-injection suite (exit criterion)

Each row is an automated test with Toxiproxy between the service under test and a real dependency (Testcontainers). The rows are tagged `@Tag("fault")`. They run in CI with the other ITs, and on their own with `scripts/fault/phase-11.sh`.

| # | Fault (Toxiproxy) | Where | Expected | PR |
|---|---|---|---|---|
| F11-a | acquirer latency 3 s (> read 2 s) | authorization-service → simulator | UNKNOWN, **one** POST per request id, inquiry resolves after latency removed | 11a |
| F11-b | acquirer down (proxy disabled) | same | breaker opens after ≥ 10 calls at 50 %; then FAILED without connecting (proxy sees 0 new connections); half-open probes; closes on recovery | 11a |
| F11-c | `/status` latency 3 s, operations normal | same | ≤ 2 inquiries in flight, others Unknown at once; authorizations' latency unaffected; status breaker opens, operations breaker stays closed | 11a |
| F11-d | acquirer refuses connections during an automatic capture | payment + authorization | capture retried as `capture:2`, payment CAPTURED, **no cancel, no void** | 11a |
| F11-e | same during a refund | payment + authorization + recon matcher | refund retried `…:1.2`, SUCCEEDED; reconciliation matches it | 11a |
| F11-f | MySQL latency 3 s / down | payment-service, merchant-service | 503 + `Retry-After`, never 500; nothing partially committed; works after removal | 11b |
| F11-g | Kafka down 6 min (test: threshold 5 s) | payment-service | payments created; after the threshold confirms 503 `Retry-After: 30`; reads OK; after recovery the outbox drains and confirms are accepted | 11b |
| F11-h | payment-service down / 5xx | gateway | breaker opens; 503 in < 50 ms; merchant routes unaffected; closes on recovery | 11b |
| F11-i | Redis down | gateway | rate limit still enforced (local bucket): the 11th request of a 10-burst gets 429 | 11b |
| F11-j | Redis down | payment-service | idempotency via DB: 20 parallel identical requests → 1 payment (Phase 4 test re-run through Toxiproxy) | 11b |
| F11-k | merchant-service latency 3 s | gateway | cached key: 200; uncached key: 503 `auth_unavailable` within the verify timeout | 11b |
| F11-l | SIGTERM with 20 in-flight slow requests | payment-service (in-process) | all 20 complete 2xx; a new request during the drain is still served; after the drain it is refused; readiness DOWN from the first moment | 11c |
| F11-m | SIGTERM on the outbox leader | two payment-service instances (in-process) | the other instance publishes within ≤ 2 s (not 10 s) | 11c |
| F11-n | MySQL reset-peer mid-transaction | ledger-service consumer | record retried, posted exactly once | 11c |

Plus unit tests:
- breaker classification: which outcome counts as a failure (decline ≠ failure);
- the capture and refund retry schedules (pure);
- the outbox-age shedding rule;
- the local token bucket.

E2E `scripts/e2e/phase-11.sh` (11c), on Compose:
- a 40 s acquirer outage (simulator down) during a stream of payments: no automatic payment cancelled, breaker state visible in metrics;
- SIGTERM of payment-service while a second instance runs and requests flow: 0 errors;
- Kafka stopped beyond a 10 s test threshold: confirms shed, then recover.

---

## 9. Failure scenarios

| # | Scenario | Behaviour after Phase 11 | Test |
|---|---|---|---|
| F11-a | bank slow | UNKNOWN + inquiry (unchanged), slow-call rate can open the breaker | IT |
| F11-b | bank down | breaker: fast FAILED for authorizations, probes, recovery | IT, E2E |
| F11-c | bank's status API down | inquiries limited to 2 threads; authorizations unaffected | IT |
| F11-d/e | blip during capture/refund | retried, not cancelled/failed | IT, E2E |
| F11-f | DB stall | 503 + Retry-After; idempotent retry safe | IT |
| F11-g | Kafka down > 5 min | confirms shed | IT, E2E |
| F11-h | a backend down | gateway breaker per route | IT |
| F11-i/j | Redis down | local rate limit; DB idempotency | IT |
| F11-k | merchant-service slow | cached keys work | IT |
| F11-l/m | deploy | no errors; outbox handover ≤ 2 s | IT, E2E |
| F11-n | DB connection reset mid-transaction | consumer retries, exactly once | IT |
| **Limits** | breaker thresholds chosen by reasoning, not load data (Phase 15 revisits) · local rate limit is per instance during a Redis outage · no adaptive concurrency limits · a stuck *consumer* (not the outbox) isn't shed at the edge: lag alerts are Phase 18 | documented |

---

## 10. Learning topics (→ `docs/learning/phase-11-concepts.md`, with 11c)

Timeouts first (every other tool needs them) · circuit breaker states and what counts as a failure · failing fast vs failing safe (why an open breaker must not become a cancellation) · bulkheads where the threads are · retry amplification and "retry at one layer" · 500 vs 503 and `Retry-After` · load shedding on a leading indicator (outbox age) · fail open vs fail closed (rate limiting) · graceful shutdown order and readiness vs liveness · lease handover · fault injection vs mocks (Toxiproxy at the TCP level).

---

## 11. Decisions (for approval)

| # | Decision | Alternatives considered |
|---|---|---|
| P11-1 | **Resilience4j 2.4.0 core modules, used programmatically** (§3) | `resilience4j-spring-boot4` annotations (hide outcome classification); Spring Framework 7 retry (no breaker) |
| P11-2 | **Two acquirer breakers: operations and status** (§2.2) | one shared breaker (blueprint): a status outage would block authorizations |
| P11-3 | **Failures = connect fail, timeout, reset, 5xx/429; slow ≥ 1.5 s; window 20/min 10, 50 %, open 30 s, 5 probes** (§2.2). An open breaker answers "never sent": operations FAILED `acquirer_unreachable`, inquiries UNKNOWN | breaker on exceptions only (declines would count) |
| P11-4 | **After the pivot, never-sent is retried**: capture until the authorization window, refund up to 1 h, on a schedule, each try with a new request id; refund ids become `<n>.<try>` (§2.3) | keep cancelling/failing (loses payments on a blip); re-POST the same request id (breaks the 7b invariant) |
| P11-5 | **Inquiry bulkhead 2 of 4 consumer threads; consumer concurrency is the operations bulkhead** (§2.4) | blueprint's semaphores 50/10 (never limit anything); a separate inquiry topic + consumer (more infrastructure for the same effect) |
| P11-6 | **Retry at one layer**: no in-call retries for inquiries; 1 in-call retry for refused connections on operations; no retry-budget library (§2.5) | blueprint §14.1's 3 in-call inquiry retries (multiply with the saga's) |
| P11-7 | **Data-access unavailability → 503 + `Retry-After: 1`**; JDBC/JPA query timeout 5 s (§2.6) | keep 500; per-service handlers |
| P11-8 | **payment-service sheds confirms when the oldest unpublished outbox row is > 5 min old** → 503 `Retry-After: 30` (§2.7) | shed at the gateway (doesn't know the outbox); never shed |
| P11-9 | **Gateway breaker per route** → 503 + `Retry-After: 5` (§2.8) | none (wait for timeouts); Spring Cloud CircuitBreaker |
| P11-10 | **Redis down → local token bucket** (capacity ÷ instances) instead of failing open (§2.8) | fail open (today); fail closed (outage of Redis = outage of the API) |
| P11-11 | **Shutdown order**: readiness down + drain delay → HTTP graceful → schedulers → listeners → relay **releases its lease** → pools (§2.9) | rely on SIGTERM defaults (errors during deploys, 10 s publishing gap) |
| P11-12 | **The fault suite = Testcontainers + Toxiproxy ITs tagged `fault`**, in CI, plus a runner script; E2E on Compose for the cross-service flows (§8) | a Compose-only chaos script (not in CI, slower, flakier) |

### 11.1 Corrections to the blueprint (made with 11a)

- §14.1: two acquirer breakers (P11-2); inquiry bulkhead 2 of the consumer threads, not semaphores 50/10 (P11-5); no in-call `/status` retries (P11-6).
- §14.3: "Redis down → local rate limiting" is now real (it failed open since Phase 2). "Acquirer down" row: the code is `acquirer_unreachable` (the blueprint says `ACQUIRER_UNAVAILABLE`), and captures and refunds are retried, not failed.
- `Refund` class comment and the Phase 9 doc's P9-4 note: the try is part of the request number for never-sent retries (P11-4; the `<n>.<try>` form planned in §2.3 could not be used, see §12.1).

---

## 12. Implementation notes (PR 11a: the acquirer path)

### 12.1 As built, and where it differs from the design

| # | Design said | Built | Why |
|---|---|---|---|
| 1 | A new `libs/paystream-resilience` (§7) | **No new lib.** `AcquirerResilience` + `ResilienceProperties` live in authorization-service; the parent pom imports the Resilience4j 2.4.0 BOM | Only one service uses breakers in 11a. A one-class shared library is the kind of extra module the brief warns against. The gateway (11b) needs the reactive operator anyway, so it gets its own small class |
| 2 | Refund retries as `<payment>:refund:<n>.<try>` (§2.3) | **`n = (try − 1) × 1000 + sequence`**: `refund:1`, then `refund:1001`, `refund:2001`. Column `refunds.request_try` (V9). **At most 999 refunds per payment** (409 `REFUND_NOT_ALLOWED` for the 1000th) | Every service checks request ids against `<payment>:<operation>:<digits>` (`AcquirerRequestIds`, since P7-2): a dot would have been a contract change in 5 services. With the try inside the number, the id keeps its shape, and every try still leads back to its refund (`n % 1000`). The cost is the 999 cap |
| 3 | A change in reconciliation's matcher (§2.3) | **None needed**: it matches by the whole request id and only reads the operation word. Proved by `MatcherTest.aRefundSentAgainMatchesByTheTryThatWentThrough` | Follows from #2 |
| 4 | F11-d/e as cross-service fault tests (§8) | payment-service ITs where the test plays authorization-service (`SagaSchedulerIT`, `RefundProcessingIT`), plus the unit tables. The cross-service run (bank down while captures and refunds flow) moves to the 11c E2E | They need payment-service, authorization-service, the simulator and Toxiproxy in one test. Compose (11c) is the place for that |
| 5 | Toxiproxy "down" = connection refused | Through Docker's port mapping, a disabled proxy **accepts and then drops** the connection: the client sees a reset after connecting, so the outcome is UNKNOWN ("maybe sent"), never FAILED. The breaker counts it all the same. "Refused" (nothing listening) is covered against a closed local port (`AcquirerResilienceTest`) | That is what the network really does; the classifier must not guess "never sent" when a connection was made |
| 6 | — | **Every authorization-service IT goes through the proxy** (`AbstractAuthorizationIT.ACQUIRER`); each test starts with the proxy healed, the status outage off and the breakers reset | A second Spring context pointed at the proxy would join the same consumer group and steal partitions from the first. With one proxy, there is one context |
| 7 | — | A never-received capture is retried while `authorized_at + authorization-validity` is ahead; a refund for `refund-retry-for` (1 h) after it was created. Schedule `never-sent-backoff: 1s, 2s, 5s, 10s, 30s, 60s` (the last repeats), shared by both | The design's numbers, now in `paystream.saga.*` |
| 8 | — | **Only `acquirer_unreachable` is retried.** `not_processed` (an inquiry's answer after a timeout) is not, as before | After a timeout the request *was* sent; "not found" from the bank may still be processed later, and a new try could then refund or capture twice. Tested: `notProcessedFromAnInquiryIsNotTriedAgain` / `…NotSentAgain` |
| 9 | — | `SagaSchedulerIT`'s "broken saga" used SEND in step CAPTURE, which is now a valid retry. It now uses SEND in step AUTHORIZE (an authorize is never resent, P7-3) | It only kept failing because the capture amount was null: a test passing for the wrong reason |

### 12.2 What happens now, in one picture

```
authorization-service (one consumer thread per command, 4 threads)
  operation ──▶ [acquirer-operations breaker] ──▶ HTTP ──▶ bank
                  open? → FAILED acquirer_unreachable, nothing sent
                  refused? → one more try after 50–150 ms
  inquiry ───▶ [bulkhead 2] ──▶ [acquirer-status breaker] ──▶ HTTP /status
                  full or open? → UNKNOWN acquirer_unreachable (the saga asks again later)

payment-service
  capture/refund FAILED acquirer_unreachable
     → same status for the merchant (CAPTURE_PENDING / refund pending)
     → next try with a new request id after 1 s, 2 s, 5 s, 10 s, 30 s, 60 s…
     → until the authorization expires (capture) or 1 h (refund): then failed, as before
```

### 12.3 Configuration added

- authorization-service `paystream.acquirer.resilience.*`:
  - `operations` and `status` breakers: window 20, minimum 10, failure 50 %, slow ≥ 1.5 s at 80 %, open 30 s, 5 probes;
  - `inquiry-bulkhead: 2`;
  - `connect-retries: 1`.
  - The ITs use window 10, minimum 5, open 2 s and 2 probes.
- payment-service:
  - `paystream.saga.never-sent-backoff: 1s, 2s, 5s, 10s, 30s, 60s`;
  - `paystream.saga.refund-retry-for: 1h`.
- Metrics:
  - `resilience4j_circuitbreaker_*{name=acquirer-operations|acquirer-status}`;
  - `resilience4j_bulkhead_*{name=acquirer-inquiries}`;
  - `paystream.acquirer.calls{outcome=short_circuited|bulkhead_full|…}`;
  - `paystream.acquirer.connect_retries`;
  - `paystream.saga.capture_retries`;
  - `paystream.refunds.retries`.

### 12.4 Tests

| Fault suite row | Test | Kind |
|---|---|---|
| F11-a bank slower than the read timeout | `AcquirerFaultIT.aSlowBankIsUnknownAndIsNeverPostedTwice` | Toxiproxy latency 1.5 s, real simulator |
| F11-b bank down → breaker → probes → closed | `AcquirerFaultIT.aBankThatIsDownOpensTheBreakerThenProbesCloseItWhenItIsBack` (the short-circuited authorization reaches the bank **0** times, in < 1 s) | Toxiproxy down/heal |
| F11-c status API broken, payments fine | `AcquirerFaultIT.aBrokenStatusApiOpensOnlyTheStatusBreaker` | simulator status outage |
| F11-c bulkhead | `AcquirerResilienceTest.theInquiryBulkheadKeepsThreadsForOperations` (2 hang, the 3rd answers in < 100 ms, an authorization still goes through) | real sockets |
| F11-d capture never received | `SagaSchedulerIT.aCaptureTheBankNeverReceivedIsSentAgainAsCaptureTwo`, `PaymentSagaTest.NeverReceivedCapture` (6) | IT (MySQL), unit |
| F11-e refund never received | `RefundProcessingIT.aRefundTheBankNeverReceivedIsSentAgainAsANewTry`, `RefundProcessTest` (+7), `MatcherTest` (+1) | IT (MySQL), unit |
| P11-3 what counts | `AcquirerResilienceTest`: declines and 4xx never open it; 429, 5xx, slow do; open → probes → closed; a failed probe reopens; connect retry for operations only, never after an open breaker | real sockets |

`AcquirerFaultIT` is tagged `fault`. 11c's runner script will run the tagged tests on their own.

**Evidence (11a):**
- **Full build:** 1,529 tests (+30), all green.
- **Fault ITs:** `AcquirerFaultIT` 3/3, in about 36 s.
- **Mutation checks: 10 of 10 caught.**

| Mutation | Caught by |
|---|---|
| UNKNOWN not counted as a failure | `aBrokenStatusApiDoesNotStopAuthorizations`, `aFailedProbeOpensItAgain` |
| 429 not counted | `isFailureTable` |
| no inquiry bulkhead | `theInquiryBulkheadKeepsThreadsForOperations` |
| one shared breaker | `aBrokenStatusApiDoesNotStopAuthorizations` |
| connect retry after an open breaker | `anOpenBreakerIsNotRetried` |
| `not_processed` retried too | `aTechnicalFailureIsAFailureInPaystreamWords` |
| capture retried past the authorization's expiry | `whenTheAuthorizationWouldExpireItIsCancelledAsBefore` |
| a try's id not leading back to its refund | `everyTrysRequestIdLeadsBackToItsRefund` |
| an earlier try's reply applied | `anEarlierTrysReplyIsStaleUnlessItSaysMoneyMoved` |
| refund retried forever | `afterRefundRetryForItFailsAsBefore` |

**Sandbox note** (nothing committed): this build environment can't download from ghcr's blob host, so the Toxiproxy image was rebuilt locally from the official v2.12.0 release binary, under the same name and tag. CI and laptops pull `ghcr.io/shopify/toxiproxy:2.12.0` normally.

## 13. Implementation notes (PR 11b: the edge and the data stores)

### 13.1 As built, and where it differs from the design

| # | Design said | Built | Why |
|---|---|---|---|
| 1 | Map `CannotGetJdbcConnectionException`, `DataAccessResourceFailureException`, `TransientDataAccessException`, `QueryTimeoutException` (§2.6) | `ProblemDetailsExceptionHandler` walks the **cause chain and each superclass** and matches by **class name**: Spring's `TransientDataAccessException`, `DataAccessResourceFailureException`, `RecoverableDataAccessException`, `CannotCreateTransactionException`, and the JDBC `SQLTransientException`, `SQLRecoverableException` | Names, not types: the starter has no Spring JDBC dependency. The design's list is covered (`CannotGetJdbcConnectionException` *is a* `DataAccessResourceFailureException`, `QueryTimeoutException` *is a* `TransientDataAccessException`). Two more turned up in the fault test: JPA wraps a pool timeout in `CannotCreateTransactionException`, and a connection dropped mid-query is `RecoverableDataAccessException` |
| 2 | — | **Optimistic-lock and deadlock failures also become 503** (both are `TransientDataAccessException`) when they reach the handler | Both mean "try again", which is what 503 + `Retry-After: 1` says. The places that handle them deliberately (saga, refunds, `withOneRetryOnConflict`) still do so first |
| 3 | Gauge `paystream.outbox.oldest_unpublished_age_seconds`; query `MIN(created_at)` (§2.7, §4) | Gauge **`paystream.shedding.outbox.age`** (seconds, per instance) and **`paystream.shedding.active`** (0/1). Query `… WHERE published_at IS NULL ORDER BY id LIMIT 1` | `MIN(created_at)` reads every pending row, and a backlog is exactly when there are many; `ORDER BY id LIMIT 1` reads one index entry. **`FORCE INDEX (idx_outbox_pending)`**: in CI, MySQL chose to walk the primary key instead. It does that when its statistics say most rows are pending; just after a backlog drains, that plan reads every retained published row to reach the few pending ones. `LoadShedderIT` checks the plan (`idx_outbox_pending`, no filesort). The relay's own two pending queries in `paystream-outbox` (Phase 6) had the same exposure, reproduced at 2,048 rows (primary-key walk for the fetch, full scan for the stats); fixed the same way in a follow-up PR, right after 11b The outbox library's own age gauge exists but only the relay leader computes it: every instance must decide for itself |
| 4 | Counter `paystream.shedding.rejected{reason}` | `paystream.shedding.rejected{operation=confirm\|capture\|refund}` | There is only one reason; the operation is the useful tag |
| 5 | A `ShedConfirmsInterceptor` (§7) | `LoadShedder.requireAccepting(op)`, called **first thing inside the idempotent work** of create-with-confirm, confirm, capture and refund | Inside the idempotent work: a replay of a request that already succeeded still gets its stored answer, and a refused request leaves no idempotency record (asserted). In the service layer, not a web interceptor: business logic stays out of controllers |
| 6 | Gateway breaker via `resilience4j-reactor` (§3) | `BackendBreakerFilter` uses the **core** API (`tryAcquirePermission`, `onSuccess`, `onError`) around `chain.filter()` | A 500 from a backend is not an error signal in Reactor (the response simply has that status), so the operator alone can't see it. One dependency less |
| 7 | "Only connect failures, 5xx and timeouts count" (§2.8) | **500, 502, 504**, connect failures and timeouts count. **A backend's own 503 does not** | payment-service now answers 503 on purpose: for confirms while the outbox is stuck (reads still work) and when its database is down (fast, with its own `Retry-After`). Counting those would open the whole payments route and cut off the reads that still work |
| 8 | F11-f in payment-service **and merchant-service** (§8) | `PaymentFaultIT` only | The mapping lives in the shared web starter (tested there) and the timeouts are configuration; merchant-service runs the same code. A second container set would test nothing new |
| 9 | — | `AbstractPaymentIT` was split: `AbstractPaymentHttpIT` (HTTP, helpers) + `AbstractPaymentIT` (the usual containers) | The usual containers are wired with `@ServiceConnection`, which can't be pointed at a proxy. `PaymentFaultIT` brings its own MySQL, Redis and Kafka |
| 10 | — | Shedding is **off in the `it` profile** (`paystream.shedding.enabled: false`) | The relay is off there, so pending rows never drain; a long test run would cross 5 min and start refusing confirms in unrelated tests |

### 13.2 What a client sees now

```
                     before 11b                         after 11b
DB pool exhausted    500 INTERNAL_ERROR                 503 SERVICE_UNAVAILABLE, Retry-After: 1
query > 5 s          thread waits (no limit)            statement cancelled → 503, Retry-After: 1
Kafka down > 5 min   202, payment waits for the outage  confirm/capture/refund: 503, Retry-After: 30
                                                        create, read, cancel: as before
payment-service down every request waits ≤ 1 s/10 s     ≥ 50 % of the last 20 fail: 503 at once, Retry-After: 5
Redis down           no rate limit                      rate limit in memory (1/instances each)
```

### 13.3 Configuration added

- All JDBC services: `spring.jdbc.template.query-timeout: 5s` (reconciliation **30s**: its batch queries read a day of rows). payment-service and merchant-service also `jakarta.persistence.query.timeout: 5000`.
- payment-service `paystream.shedding.*`: `enabled` (true), `outbox-age: 5m`, `check-interval: 5s`, `retry-after: 30s`.
- api-gateway `paystream.gateway.breaker.*`: window 20, minimum 10, failure 50 %, `open-for: 5s` (also the `Retry-After`), 3 trial calls. `paystream.gateway.instances` (`GATEWAY_INSTANCES`, default 1).
- Metrics:
  - `paystream.http.unavailable{cause=db}` (every servlet service);
  - `paystream.shedding.outbox.age`, `paystream.shedding.active`, `paystream.shedding.rejected{operation}`;
  - `resilience4j_circuitbreaker_*{name=gateway-<route>}`;
  - `paystream.ratelimit.fallback{policy}` (replaces `paystream.ratelimit.fail.open`).

### 13.4 Tests

| Fault suite row | Test | Kind |
|---|---|---|
| F11-f database down | `PaymentFaultIT.databaseDownIs503AndTheSameKeyWorksAfterRecovery`: create and read answer 503 `Retry-After: 1` in < 10 s; after healing the same key creates exactly one payment | Toxiproxy down |
| F11-f database slow | `PaymentFaultIT.slowDatabaseIs503AndNothingIsPartiallyCommitted`: 6 s latency, past the 5 s query timeout → 503; afterwards one payment and one idempotency record | Toxiproxy latency |
| F11-g Kafka down | `PaymentFaultIT.kafkaDownShedsConfirmsUntilTheOutboxDrains`: create works; past the (test) 3 s threshold confirm and create-with-confirm get 503 `Retry-After: 30`; read works; no idempotency record for the refusal; after unpausing the backlog drains and the same confirm key gets 202 | Kafka container paused |
| F11-h backend down | `GatewayFaultIT.aDownBackendOpensItsOwnBreakerOnly`: 5 failures open the payments breaker; the next request is 503 in < 500 ms without a backend call; the dashboard route still answers; after healing, trial calls close it | Toxiproxy down |
| F11-i Redis down (gateway) | `GatewayFaultIT.redisDownStillLimits`: 10 logins pass, the 11th is 429; 11 fallback decisions counted | Toxiproxy down |
| F11-j Redis down (payments) | `PaymentFaultIT.redisDownStillMakesExactlyOnePayment`: 20 identical requests at once → all 201, one id, one payment, one record | Toxiproxy down |
| F11-k merchant-service slow | `GatewayFaultIT.slowMerchantServiceCachedKeysWorkNewKeysFailFast`: cached key 200; new key 503 after 1.9–2.9 s (the 2 s verify timeout) | Toxiproxy latency 3 s |
| P11-7 mapping | `PaystreamWebAutoConfigurationTest` (+2: 503 without internals, one WARN line, the counter; a non-transient SQL error stays 500), `TemporaryCauseTest` (5) | unit, MockMvc |
| P11-8 rules | `LoadShedderTest` (8): unknown → accept; exactly at the threshold → accept; past it → 503 + counter; drains → accept; failed check keeps the last answer; disabled never queries; `LoadShedderIT` (query plan) | unit, IT |
| P11-9, P11-10 rules | `BackendBreakerFilterTest` (2: which statuses count), `LocalTokenBucketsTest` (5: burst, refill, cap, 1/instances share, separate buckets) | unit |

The new fault ITs are tagged `fault`, like `AcquirerFaultIT`.

**Evidence (11b):**
- **Full build:** 1,559 tests (+30), all green.
- **Fault ITs:** `PaymentFaultIT` 4/4 (about 50 s), `GatewayFaultIT` 3/3 (about 6 s).
- **Mutation checks: 10 of 10 caught.**

| Mutation | Caught by |
|---|---|
| no transient-failure match (back to 500) | `databaseUnavailableIs503WithRetryAfterAndNoInternals` |
| only the exact class checked, not its superclasses | `databaseUnavailableIs503WithRetryAfterAndNoInternals`, `TemporaryCauseTest` |
| no `Retry-After` on the database 503 | `databaseUnavailableIs503WithRetryAfterAndNoInternals` |
| shedding at exactly the threshold | `exactlyAtTheThresholdStillAccepts` |
| a failed outbox check forgets the last answer | `aFailedCheckKeepsTheLastAnswer` |
| confirm not shed | `PaymentFaultIT.kafkaDownShedsConfirmsUntilTheOutboxDrains` |
| a backend's 503 counts against the breaker | `clientErrorsAndDeliberate503sDoNot` |
| Redis down fails open again | `GatewayFaultIT.redisDownStillLimits` |
| the fallback ignores `instances` | `eachInstanceGetsItsShare` |
| an open breaker still calls the backend | `GatewayFaultIT.aDownBackendOpensItsOwnBreakerOnly` |


## 14. Implementation notes (PR 11c: shutdown, F11-n, fault runner, E2E)

### 14.1 As built, and where it differs from the design

| # | Design said | Built | Why |
|---|---|---|---|
| 1 | "The relay keeps its lease, so for up to 10 s no instance publishes" (§2.9); step 5 "releases its lease" as new work | **Nothing to build: the relay has released its lease on a graceful stop since Phase 6** (`OutboxRuntime.stop()` → `LeaseKeeper.release()` → `owner = NULL` where we are still the owner). `OutboxRuntimeIT.oneLeaderRelaysAndTheOtherTakesOverWhenItStops` already asserted a takeover within 1 s against a 2 s TTL; it is now tagged `fault` and counts as **F11-m** | §2.9 was written from memory of the design, not from the code. **Corrected here** rather than adding a second release path |
| 2 | Readiness → `REFUSING_TRAFFIC` "when probes are enabled", then a drain delay (§2.9 step 1) | Spring Boot 4.2 publishes `REFUSING_TRAFFIC` at the **start of every context close** (probes or not; checked in `ServletWebServerApplicationContext.doClose`), and then immediately stops the lifecycle beans, including the web server's graceful shutdown, which refuses new connections at once. **`ShutdownDrain`** (web-starter; a copy in the reactive gateway) is a `SmartLifecycle` in the highest phase that waits `paystream.shutdown.drain-delay` on its own thread before the web server's phase may start | Without it, readiness and "connection refused" happen in the same millisecond: the load balancer, which checks every few seconds, keeps sending requests to a closed port |
| 3 | Schedulers: "notification-service already does this; the others get the same treatment" (step 3) | **No change.** Spring Framework 7's `ThreadPoolTaskScheduler` is itself a lifecycle bean: on close it stops triggering and **waits for a running `@Scheduled` task** before beans are destroyed | Checked with a throwaway probe (not committed): a 2 s task started before `close()` finished before its dependency's `@PreDestroy`, both with and without `spring.task.scheduling.shutdown.await-termination`. Adding the property would only document something that already happens |
| 4 | Order: HTTP → schedulers → listeners → relay → pools | Lifecycle phases, highest first: **`MAX_VALUE`**: drain wait ∥ relay stop + lease release ∥ schedulers finish their current run → **`MAX_VALUE − 100`**: Kafka listeners finish the current record and commit → **`MAX_VALUE − 1024`**: web server stops accepting, finishes in-flight requests → bean destruction (pools) | Releasing the lease **at the start** of the drain is better than at the end: B takes over while A still accepts requests, and B publishes A's new rows (one outbox table). Schedulers that stop early only mean the other instance runs the next sweep |
| 5 | F11-l in payment-service, in-process (§8) | **`ShutdownDrainIT` in the web starter**, on its minimal test app (20 requests of 3.5 s in flight, drain 1.5 s) | The order lives in the starter that every servlet service uses; MySQL and Kafka add nothing to what is tested. The E2E runs it against the real payment-service |
| 6 | — | `paystream.shutdown.drain-delay: 0s` in every `it` profile | Spring test contexts are closed at JVM exit; 5 s each would add minutes to the build for no load balancer |
| 7 | F11-n: "consumer retries" (§8), planned as adding `RecoverableDataAccessException` to each consumer's retry list | A shared classifier, **`TemporaryFailures`** (paystream-common), used by **all five consumers** through `DefaultErrorHandler.setBackOffFunction` and by `ProblemDetailsExceptionHandler` (which lost its private copy; `TemporaryCauseTest` moved to `TemporaryFailuresTest`) | The fault test showed the planned fix was not enough: see §14.2. One classifier for both sides means a "try again" database failure is retried by consumers and answered 503 at the edge, never one without the other |
| 8 | E2E: "SIGTERM while a second instance runs: 0 errors" | Part 3 checks the drain window: readiness 503 at once, every request through the gateway during the drain 201, B holds the lease ≤ 2 s after SIGTERM, all events published | Locally the gateway has one payment-service URL, so there is no load balancer to move traffic to B. The switch-over itself is a Phase 17 (cloud deployment) check |

### 14.2 F11-n: what the fault test found

The test came first: `LedgerFaultIT` puts the ledger's MySQL behind Toxiproxy, adds 150 ms latency so the transaction is in flight, publishes a `payment.captured`, then **resets the connection** (`reset_peer`) and heals it.

```
t0       consumer reads payment.captured, opens a transaction, AccountStore.find(...)
t0+0.7s  reset_peer: the TCP connection is cut mid-statement
         → RecoverableDataAccessException "Communications link failure"     (temporary: retry)
         Spring rolls back on the same, dead connection
         → SQLException "Connection is closed" (HikariCP 7.1, no SQLState)
         → TransactionSystemException "JDBC rollback failed"  ← this is what is thrown;
           the original is kept only as getApplicationException()
         error handler: not on the retry list → DEAD-LETTERED (a valid capture, never booked)
```

What each attempt showed:
1. Before any change: `dlt = 1`. The dead-letter headers named `ListenerExecutionFailedException` ← `TransactionSystemException: JDBC rollback failed` ← `SQLException: Connection is closed`.
2. Adding `RecoverableDataAccessException` to the retry list: still `dlt = 1`. That exception never reaches the handler.
3. Adding SQLState class `08` (connection exception): still `dlt = 1`. Hikari's "Connection is closed" carries no SQLState (checked in the 7.1.0 jar).
4. Judging a `TransactionSystemException` by the exception it replaced (`getApplicationException()`, read by reflection so paystream-common needs no Spring dependency): **retried, booked once, `dlt = 0`**. The test also asserts Hikari's "marked as broken" log line, so the run that passes is the run that hit the reset.

The same masking reached the HTTP side: a failed rollback after a transient error answered **500**; it now answers **503 + `Retry-After: 1`** (`TemporaryFailuresTest.aFailedRollbackIsJudgedByTheFailureItReplaced`).

**Rule kept by the classifier:** a failed rollback is judged by the failure it replaced. If there was none, or it was not temporary, the record is still dead-lettered: a bad record stays a bad record.

### 14.3 Configuration added

- Every service: `paystream.shutdown.drain-delay` (`SHUTDOWN_DRAIN_DELAY`, default **5s**; **0s** in the `it` profiles). In AWS it must be longer than the load balancer's health-check interval × its unhealthy threshold (Phase 17).
- The existing `spring.lifecycle.timeout-per-shutdown-phase: 20s` bounds each phase, the drain included.
- Scripts:
  - `scripts/fault/phase-11.sh`: runs every `@Tag("fault")` test and nothing else (`-Dgroups=fault`; Docker only, no Compose);
  - `scripts/e2e/phase-11.sh`: bank down 40 s, Kafka down past a 10 s threshold, SIGTERM with a second instance.

### 14.4 Tests

| Fault suite row | Test | Kind |
|---|---|---|
| F11-l deploy, HTTP | `ShutdownDrainIT`: 20 slow requests in flight at SIGTERM; readiness `REFUSING_TRAFFIC` within 300 ms; a new connection during the drain is served 200; after it a new connection is refused; all 20 complete 200 | in-process, real Tomcat |
| F11-m deploy, outbox | `OutboxRuntimeIT.oneLeaderRelaysAndTheOtherTakesOverWhenItStops` (Phase 6, now tagged `fault`): the standby is leader ≤ 1 s after the leader's graceful stop, TTL 2 s; no event lost or published twice | MySQL + Kafka |
| F11-n DB reset | `LedgerFaultIT`: reset mid-transaction → retried, one journal entry, nothing dead-lettered, the reset really happened ("marked as broken") | Toxiproxy `reset_peer` |
| P11-11 drain rules | `ShutdownDrainTest` (4): highest phase; the callback comes after the delay and the caller isn't blocked; 0 = no pause; a negative delay fails at startup | unit |
| F11-n classification | `TemporaryFailuresTest` (9); an `ErrorHandlerTest` in each of the five consumers: a bad record is dead-lettered once, database trouble including the rollback-failed shape is retried without limit | unit |

The fault runner covers the rows that need a broken dependency: F11-a..c (`AcquirerFaultIT`), F11-f, g, j (`PaymentFaultIT`), F11-h, i, k (`GatewayFaultIT`), F11-l, m, n. F11-d/e (a blip during capture or refund) are the never-sent retries of 11a, tested in the ordinary ITs (`SagaSchedulerIT`, `RefundProcessingIT`), and in part 1 of the E2E.

**Evidence (11c):**
- **Full build:** 1,576 tests (+17), all green.
- **Fault suite** (`scripts/fault/phase-11.sh`): 13 tests in 6 classes, all green: `AcquirerFaultIT` 3, `PaymentFaultIT` 4, `GatewayFaultIT` 3, `LedgerFaultIT` 1, `ShutdownDrainIT` 1, `OutboxRuntimeIT` 1.
- **E2E** `scripts/e2e/phase-11.sh` on Compose (Linux): **30 / 30 checks pass**: bank down 44 s → 5 captures retried, none cancelled, breaker closed → open → closed; Kafka down → shedding, 503 `Retry-After: 30`, the same confirm key 202 after the drain; SIGTERM to A → readiness 503 after 22 ms, B holds the lease after 1.0 s, 21 requests during the drain all 201, A exits after 6 s.
- **The first run on Windows (Git Bash) found two script bugs**, fixed in a follow-up PR:
  - in part 2, the first probe confirm came before the threshold and was rightly accepted, so the later confirm was 409; the script now waits for `paystream_shedding_active`;
  - `kill -TERM` from Git Bash hard-kills a native `java.exe` (no shutdown hook), so part 3 tested `kill -9`. The actuator's shutdown endpoint is not a way round it: the security starter refuses it to anonymous callers (401), as it should. On Windows part 3 is now **skipped with a message**; `ShutdownDrainIT` and `OutboxRuntimeIT` cover it there in the build.
- **Mutation checks: 8 of 8 caught.**

| Mutation | Caught by |
|---|---|
| a failed rollback is not unmasked | `TemporaryFailuresTest.aFailedRollbackIsJudgedByTheFailureItReplaced` |
| SQLState class 08 ignored | `TemporaryFailuresTest.driverConnectionErrorsCountByTheirSqlState` |
| the ledger consumer retries everything (a bad record blocks the partition) | ledger `ErrorHandlerTest.badEventsGoToTheDeadLetterTopicOnTheirSamePartition` |
| the saga consumer retries nothing (F11-n again) | payment `ErrorHandlerTest.databaseTroubleIsRetriedEvenWhenTheRollbackFailsToo` |
| the drain reports done at once | `ShutdownDrainTest.theCallbackComesOnlyAfterTheDelayAndDoesNotBlockTheCaller` |
| the drain stops last instead of first | `ShutdownDrainIT` |
| `drain-delay` ignored | `ShutdownDrainIT` |
| the relay keeps its lease on stop | `OutboxRuntimeIT.oneLeaderRelaysAndTheOtherTakesOverWhenItStops` |
