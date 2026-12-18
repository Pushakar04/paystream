# Phase 11: Concepts (reliability: slow, flaky and briefly-gone dependencies)

Every lesson has the same shape, so you can connect the idea to its name:

1. **Paystream example**: something that actually happens in our system.
2. **In simple words**: the idea without jargon.
3. **The concept**: the technical name and how it works.
4. **Where in the code**: the file to open.
5. **"Ohh, so this is that"**: one line to remember it by.
6. **Interview answer**: how to say it in 30 seconds.

Design: [`docs/phases/phase-11-reliability.md`](../phases/phase-11-reliability.md) (decisions P11-1..11 in §11; what was built in §12–§14). Background: blueprint §13.1, §14.1–§14.3, §19.2 row 11.

---

## 1. Timeouts first

**Paystream example.** The bank's `/authorize` takes 40 s instead of 200 ms. Without a timeout, every authorization-service thread waits 40 s, the Kafka consumer stops polling, and the partition is handed to another instance, which also hangs. With a 3 s read timeout, the call ends as UNKNOWN, the saga asks the bank later (inquiry), and the thread is free.

**In simple words.** Decide in advance how long you'll wait on the phone before you hang up and call back.

**The concept.**
- Every network call needs a **connect timeout** and a **read timeout**. Every SQL statement needs a **query timeout** (`spring.jdbc.template.query-timeout: 5s`, 11b).
- Without them, nothing else works: a circuit breaker never sees a failure that never ends, and a bulkhead fills up and stays full.
- A timeout is not a "failure": the request may have reached the bank. That's why our classifier says **UNKNOWN** ("maybe sent"), not FAILED.

**Where in the code.** `AcquirerClient` (timeouts per call type), every service's `application.yml` (`query-timeout`), `ResilienceProperties`.

**"Ohh, so this is that":** the waiter who stops standing at your table after two minutes.

**Interview answer.** "Timeouts come first. Every other resilience tool depends on calls ending. And a timed-out call is 'outcome unknown', not 'failed', so for money it is followed by an inquiry, never by a blind retry."

---

## 2. Circuit breakers: stop calling what is down

**Paystream example.** The bank is down. Each authorization would wait out its connect timeout. After 10 calls in a minute with ≥ 50 % failures, the `acquirer-operations` breaker **opens**. For 30 s, calls fail in microseconds without touching the network. Then 5 **half-open** probes go through. If they succeed, the breaker closes.

**In simple words.** The fuse in your house: it trips so one broken appliance doesn't burn the wiring, and you test it before switching back on.

**The concept.**
- Three states: **CLOSED** (normal, counting), **OPEN** (reject at once), **HALF_OPEN** (let a few through to test).
- Most of the design work is deciding **what counts as a failure**. A decline is a correct answer from a healthy bank: it must never open the breaker. A connect failure, a timeout, a 5xx or a 429 do count. A slow success (≥ 1.5 s) counts too.
- One breaker per dependency *and per kind of call*: status inquiries and money operations have separate breakers, so slow inquiries can't block captures.

**Where in the code.** `AcquirerResilience` (`onResult` classification), `AcquirerResilienceTest`; the gateway's `BackendBreakerFilter` (one per backend route).

**"Ohh, so this is that":** a cache of the answer "it's down", with an expiry.

**Interview answer.** "A breaker turns a slow failure into a fast one, so callers keep their threads and the sick service gets room to recover. The hard part is classification: business outcomes like declines are successes for the breaker. Only transport failures, 5xx, throttling and slowness count."

---

## 3. Failing fast vs failing safe

**Paystream example.** The breaker is open, so a capture is never sent. Before Phase 11, "never sent" after the pivot was treated like "the bank said no", and the payment was **cancelled**. A 30 s bank outage would cancel every capture made in it. Now a never-sent capture is **retried** on a schedule (1, 2, 5, 10, 30, 60 s…), each time with a new request id, until the authorization expires.

**In simple words.** "The shop is closed" isn't the same as "the shop refused to sell to you". Come back later.

**The concept.**
- **Failing fast** (the breaker) protects *our* resources.
- **Failing safe** decides what happens to *the business operation*. For money, a fast failure must lead to a state that can still succeed, not to a terminal cancellation.
- It's safe to retry only because **nothing reached the bank**. For "maybe sent" (timeout, reset) we ask (inquiry) instead.

**Where in the code.** `PaymentSaga` (never-sent capture retry), `RefundProcessor`, `paystream.saga.never-sent-backoff`.

**"Ohh, so this is that":** the breaker answers quickly; the saga decides that quick answer means "later", not "no".

**Interview answer.** "Fail fast at the transport, fail safe in the business flow. An open breaker means 'not sent', which is retryable after the pivot. Turning it into a cancellation would make every short outage destroy real payments."

---

## 4. Bulkheads: one slow thing can't take everyone's threads

**Paystream example.** Inquiries to the bank's status endpoint go slow. They are limited to a few concurrent calls by their own bulkhead, so authorizations and captures still get threads and connections.

**In simple words.** A ship's watertight compartments: one floods, the ship floats.

**The concept.**
- A **bulkhead** caps how much of a shared resource (threads, connections, permits) one kind of work may use.
- It comes in two kinds: **semaphore** (a counter) or **thread pool** (separate threads).
- Size it from the **pool budget** (blueprint §13.1): the sum of all bulkheads must fit in what the process and the database can give.

**Where in the code.** `AcquirerResilience` (inquiry bulkhead), notification-service's per-host limit (Phase 10) is the same idea.

**"Ohh, so this is that":** a reserved lane on the highway.

**Interview answer.** "Bulkheads isolate failure domains inside one process by capping concurrency per dependency, so a slow dependency exhausts only its own share."

---

## 5. Retry amplification: retry at one layer

**Paystream example.** A client retries 3 times, the gateway 3 times, payment-service 3 times, authorization-service 3 times. One click becomes 81 calls to a bank that is already struggling. In Paystream, only the layer that owns the operation retries: the saga, with backoff. The gateway never retries a POST. authorization-service retries only the TCP connect (nothing was sent), and never after an open breaker.

**In simple words.** If everyone in a queue shouts "next!" three times, the clerk hears it 81 times.

**The concept.**
- Retries **multiply** across layers.
- Rules: retry at **one** layer, with **exponential backoff and jitter**, only **idempotent** or **never-sent** operations, and never into an open breaker.
- Signal "try later" upward with `503 + Retry-After` instead of retrying downward.

**Where in the code.** `AcquirerResilience` (connect retry only), saga schedules, gateway route config (no retry).

**"Ohh, so this is that":** the "retry storm" in post-mortems.

**Interview answer.** "Retries multiply across layers, so we pick one owner: the saga, with backoff. Lower layers fail fast and say 'try later' with a 503 and Retry-After instead of retrying themselves."

---

## 6. 500 vs 503, and `Retry-After`

**Paystream example.** MySQL restarts for 20 s. Before 11b, every request got `500 internal_error`, and the merchant's SDK gave up ("our bug"). Now the handler sees a temporary database failure anywhere in the cause chain and answers `503 service_unavailable` with `Retry-After: 1`. The SDK waits and retries with the same `Idempotency-Key`.

**In simple words.** "I broke it" (500) and "come back in a second" (503) ask for different reactions.

**The concept.**
- **5xx semantics**: 500 means a bug, don't retry blindly. 503 means temporarily unavailable, retry later. `Retry-After` says when.
- Classification must look through **wrapping**. Spring wraps the driver's exception, sometimes twice, and a failed rollback can even **replace** it (see §11).

**Where in the code.** `ProblemDetailsExceptionHandler`, `TemporaryFailures` (paystream-common).

**"Ohh, so this is that":** the "back in 5 minutes" sign on a shop door.

**Interview answer.** "We answer 503 with Retry-After for transient dependency failures and keep 500 for bugs. Clients retry safely because every mutating call is idempotent."

---

## 7. Load shedding on a leading indicator

**Paystream example.** Kafka is down. Payments can still be created: the outbox stores their events. But a confirm starts a saga that can't move until Kafka is back. When the oldest unpublished outbox event is older than 5 min, payment-service refuses confirms, captures and refunds with `503, Retry-After: 30`. Reads and creates still work. When the outbox drains, confirms are accepted again.

**In simple words.** A restaurant whose kitchen is backed up stops taking new orders, but still serves drinks and shows the menu.

**The concept.**
- **Load shedding**: refuse some work early, cheaply and honestly, instead of accepting work you can't finish.
- Shed on a **leading indicator** (outbox age: work is piling up) rather than a lagging one (errors: work is already failing).
- Shed the operations that **depend** on the broken part, and keep the rest up (graceful degradation).

**Where in the code.** `LoadShedder`, `SheddingProperties`, `PaymentFaultIT.kafkaDownShedsConfirmsUntilTheOutboxDrains`.

**"Ohh, so this is that":** a "kitchen closed" sign driven by the ticket rail, not by angry customers.

**Interview answer.** "We shed confirms when the outbox's oldest event passes a threshold, because that predicts sagas can't progress. Creates and reads stay up, and clients get 503 with Retry-After instead of payments stuck in limbo."

---

## 8. Fail open vs fail closed

**Paystream example.** Redis, which holds the gateway's rate-limit counters, goes down. **Fail closed** (refuse everyone) would turn a cache outage into a full outage. **Fail open with no limit** would let one merchant flood us. We fall back to a **local** token bucket per gateway instance, with the limit divided by the number of instances.

**In simple words.** If the ticket machine breaks, the guard counts people by hand: rougher, but still counting.

**The concept.**
- When a protective dependency fails, choose explicitly what the protection does.
- For **security** checks (auth), **fail closed**. For **capacity** protections (rate limits), **fail open, but degraded**.

**Where in the code.** `LocalTokenBuckets`, `RateLimitFilter`, counter `paystream.ratelimit.fallback`.

**"Ohh, so this is that":** a decision you make per dependency, before the outage, not during it.

**Interview answer.** "Authentication fails closed. Rate limiting fails over to per-instance local buckets, so a Redis outage neither takes us down nor removes all protection."

---

## 9. Graceful shutdown: readiness first, then stop

**Paystream example.** A deploy sends SIGTERM to payment-service A at t0. Spring Boot marks **readiness DOWN** at once, but the web server would stop accepting new connections in the same moment. The load balancer only notices readiness at its next health check, a few seconds later, so the requests it still sends would be refused. Our `ShutdownDrain` keeps serving for `drain-delay` (5 s locally, longer than the health-check interval in AWS). Then the server stops accepting, finishes the in-flight requests, schedulers finish their current run, listeners commit, and the outbox relay hands over its lease.

**In simple words.** Put up the "closed" sign, keep serving whoever comes in during the next few minutes, then lock the door, and only after the last customer has left.

**The concept.**
- **Liveness**: "am I broken? restart me". **Readiness**: "can I take traffic now?" During shutdown we are alive but **not ready**.
- The race to fix is between **readiness going down** and **the load balancer noticing**. A drain delay covers it.
- The order is set by **Spring lifecycle phases**: higher phases stop first. `ShutdownDrain` uses `Integer.MAX_VALUE`, and the web server's graceful stop is `MAX_VALUE − 1024`.
- `ShutdownDrain` waits on its own thread, so other beans in its phase (the relay) stop at the same time.

**Where in the code.** `ShutdownDrain` (web-starter and gateway), `paystream.shutdown.drain-delay`, `ShutdownDrainIT` (F11-l).

**"Ohh, so this is that":** `server.shutdown: graceful` finishes old requests; the drain protects the new ones.

**Interview answer.** "On SIGTERM we flip readiness, keep serving for longer than one health-check interval so the load balancer moves traffic away, then stop accepting and finish in-flight requests. Background workers finish their current run, and leases are released rather than left to expire."

---

## 10. Lease handover

**Paystream example.** A holds the outbox relay lease (TTL 10 s). If A is killed with `kill -9`, B waits up to 10 s before it may publish: safety first. On a **graceful** stop, A releases the lease (`owner = NULL`), so B takes it at its next attempt, within about 1 s.

**In simple words.** Handing over the keys when you leave, instead of making the next person wait for the lock to time out.

**The concept.**
- A lease's **TTL** is for crashes. **Explicit release** is for planned stops.
- Release only if you're still the owner (`WHERE owner = me`), and keep the **fencing token**, so a late writer is refused.

**Where in the code.** `RelayLease.release`, `LeaseKeeper.release`, `OutboxRuntime.stop`; `OutboxRuntimeIT.oneLeaderRelaysAndTheOtherTakesOverWhenItStops` (F11-m).

**"Ohh, so this is that":** checking out of a hotel instead of letting the key card expire.

**Interview answer.** "The TTL bounds the gap after a crash. A graceful shutdown releases the lease explicitly, so planned deploys don't pause publishing for a whole TTL."

---

## 11. Temporary vs permanent failures in consumers, and the exception that hides another

**Paystream example (F11-n, found by a fault test).** The ledger consumer is booking a capture when MySQL's connection is reset. The statement fails with "Communications link failure", which is temporary. Spring then tries to **roll back** on the same dead connection. That fails too ("Connection is closed", from HikariCP, with no SQLState), and Spring throws `TransactionSystemException: JDBC rollback failed`, which **replaces** the original error. Our error handler only saw "rollback failed", treated it as a bad record, and sent a valid capture to the dead-letter topic. A real money record would have gone missing from the ledger. Now `TemporaryFailures` also looks at the exception the failed rollback replaced, so the record is retried and booked exactly once.

**In simple words.** The fire alarm went off, and while running out you tripped. The incident report says "tripped" and not "fire", so nobody fixes the fire.

**The concept.**
- Consumers must separate **temporary** failures (retry, without limit) from **permanent** ones (a bad record: dead-letter it).
- Getting this wrong in one direction blocks the partition forever. In the other, it **loses valid data**.
- Classify on the **whole cause chain** and on **standard codes** (SQLState class `08` = connection exception), not on the top exception's type.
- And watch for **masking**: a cleanup step (rollback, close) failing during error handling can replace the real error. Spring keeps the original as `getApplicationException()`.
- The same classifier serves the HTTP side, where it decides 503 vs 500.

**Where in the code.** `TemporaryFailures`, `TemporaryFailuresTest`, `setBackOffFunction` in each consumer's error handler, `ErrorHandlerTest`s, `LedgerFaultIT`.

**"Ohh, so this is that":** a dead-letter topic is for poison messages, not for "the database blinked".

**Interview answer.** "Our consumers retry transient database failures without limit and dead-letter only genuinely bad records. A fault test showed that a connection reset mid-transaction surfaced as a rollback failure that hid the transient cause, so valid events were dead-lettered. The classifier now walks the cause chain, SQLState class 08, and the exception a failed rollback replaced."

---

## 12. Fault injection at the network level

**Paystream example.** To test "the bank is slow", we don't mock `AcquirerClient`. We put **Toxiproxy** between the service and the real simulator (or MySQL) and add 2 s of latency, close the port, or reset connections in the middle of a transaction. The service's real HTTP client, connection pool and driver see a real network fault.

**In simple words.** Instead of pretending the road is blocked, you actually put cones on it, and watch the real car.

**The concept.**
- Mocks test what **you think** a failure looks like. Fault injection tests what it **really** looks like: the exception type, the wrapping, the pool's reaction.
- F11-n is the proof: no mock would have produced "rollback failed with no SQLState".
- Faults: latency, bandwidth, timeout, connection refused, **reset peer**, paused container.

**Where in the code.** `FaultProxy` (paystream-test-support), `@Tag("fault")` tests, `scripts/fault/phase-11.sh`.

**"Ohh, so this is that":** a chaos test, small enough to run on every build.

**Interview answer.** "We inject faults at the TCP level with Toxiproxy in Testcontainers-based tests, so real clients, pools and drivers react to real failures. That found a bug that mocks couldn't have shown."

---

## Self-check questions

1. A capture call timed out after 3 s. Why is that UNKNOWN and not FAILED, and what does the saga do next? What would go wrong if it simply re-sent the capture?
2. Why must a card decline never open the breaker? What would happen to everyone else's payments if it did?
3. The breaker is open for 30 s. Walk through what happens to a capture asked for at t = 5 s, with times, until the bank is back.
4. A client, the gateway and payment-service each retry 3 times. How many calls reach the bank for one click? Which of those layers retries in Paystream, and why that one?
5. Why does the outbox's *age* make a better shedding signal than the error rate? Which operations are shed, and which are not, and why?
6. Redis is down. Why doesn't the gateway refuse every request, and why doesn't it stop rate-limiting entirely?
7. Draw the shutdown timeline from SIGTERM to exit for payment-service A. What goes wrong if `drain-delay` is 0? What if it is shorter than the load balancer's health-check interval?
8. Why does the outbox lease have a TTL *and* an explicit release? Which one protects against `kill -9`?
9. Explain F11-n: which exception did the error handler see, which one was hidden, and why did that send a valid event to the dead-letter topic?
10. Why did a Toxiproxy test find F11-n when a unit test with a mocked repository would not have?
