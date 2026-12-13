# Phase 1 Concepts — Explained from First Principles

Study notes behind the decisions made in [Phase 1](../phases/phase-01-foundation.md). Each topic goes: **intuition → how it really works → where it matters in Paystream → interview answer**. Self-check questions are at the end.

| # | Topic | Paystream code / config |
|---|---|---|
| 1 | [Clustered indexes and time-ordered keys](#1-how-mysql-stores-rows-random-vs-time-ordered-primary-keys) | `UuidV7`, `PublicIds` |
| 2 | [Open Session in View](#2-open-in-view-why-a-default-setting-can-take-production-down) | `spring.jpa.open-in-view: false` |
| 3 | [Percentiles and histograms](#3-percentiles-why-you-cant-average-p99s) | `percentiles-histogram`, Grafana p99 panel |
| 4 | [Real database vs H2 in tests](#4-why-we-test-against-real-mysql-not-h2) | `MySqlContainerConfig`, Testcontainers |
| 5 | [MDC and thread pools](#5-mdc-and-thread-pools-why-the-finally-cleanup-matters) | `RequestIdFilter` |
| 6 | [Connection-pool sizing](#6-connection-pool-maths-more-connections--more-throughput) | Hikari `maximum-pool-size: 10` |
| 7 | [Redis eviction policies](#7-redis-eviction-policy-what-happens-when-redis-is-full) | `--maxmemory-policy noeviction` |

---

## 1. How MySQL stores rows: random vs time-ordered primary keys

**Intuition.** Picture a class register kept in a binder, **sorted by roll number**, 100 students per page.
- If new students get the *next* roll number (101, 102, …), you always write on the **last page**. When it's full, you start a fresh page. Easy.
- If new students get **random** roll numbers, each new name belongs somewhere in the *middle*. When that page is full, you must tear it in two, move half the names to a new page, and fix the index tabs. That's a **page split**.

**How InnoDB really works.**
- A MySQL (InnoDB) table *is* a **B+tree sorted by primary key**: the "clustered index". Rows live inside **16 KB pages** in key order.
- **Sequential keys** (auto-increment, UUIDv7): every insert goes to the rightmost page. Pages fill up ~94% and stay in memory. Cheap.
- **Random keys** (UUIDv4): every insert lands on a random page. Three costs follow:
  1. That page must be loaded into memory first. Once the table is bigger than RAM, that's a **random disk read per insert**.
  2. Full pages **split**, leaving two half-empty pages. The table ends up 30–50% bigger with the same data.
  3. More pages means less of the table fits in memory, so everything gets slower.
- Bonus: every **secondary index** stores the primary key as its pointer to the row. A wide or random PK makes *every* index bigger.

```mermaid
flowchart LR
    subgraph SEQ["Time-ordered keys (UUIDv7)"]
        A1["page 1<br/>full"] --> A2["page 2<br/>full"] --> A3["page 3<br/>new rows append here"]
    end
    subgraph RND["Random keys (UUIDv4)"]
        B1["page 1<br/>insert lands here"] --> B2["page 2<br/>full: SPLIT"] --> B3["page 3<br/>insert lands here"]
    end
```

**In Paystream.** The `payments` table gets rows constantly, forever. We use **UUIDv7**: the first 48 bits are a timestamp, so new IDs are always larger than old ones and inserts append like auto-increment. Unlike auto-increment, they are generated **in the app, without asking the DB** (no central counter), unique across services and future shards, and don't reveal "we've had 1,234,567 payments". `PublicIdsTest.encodedIdsSortInGenerationOrder` proves the ordering survives encoding.

**Interview answer:** "InnoDB clusters rows by primary key in a B+tree. Random keys insert into random pages, causing page splits, fragmentation and random I/O once the data exceeds the buffer pool. Time-ordered keys append to the right edge. UUIDv7 gives auto-increment's insert pattern plus global uniqueness, which matters if we ever shard. The cost is 16 bytes instead of 8 in every secondary index."

---

## 2. `open-in-view`: why a default setting can take production down

**Background: lazy loading.** If a `Merchant` entity has a `List<ApiKey>` marked lazy, Hibernate doesn't load the keys until you call `merchant.getApiKeys()`. To load them then, it needs an **open session**, which holds a **database connection**.

**What `open-in-view = true` does.** Spring opens that session at the **start of the HTTP request** and closes it at the **end**. So once the request first touches the database, it **holds a DB connection until the response is fully written**. That includes the time spent:
- converting objects to JSON,
- writing the response to a slow mobile client,
- calling another service, such as an acquirer that takes 2 seconds.

**Why it hurts under load.** Our pool has **10 connections**. If 10 requests are each waiting on a 2-second external call while holding a connection, request #11 waits for a free connection, even though the database itself is **idle**. After the 2 s `connection-timeout`, those requests fail. You get an outage with a healthy database.

```mermaid
sequenceDiagram
    participant C as Client
    participant S as Service (OSIV on)
    participant P as Hikari pool
    participant X as Slow dependency
    C->>S: request
    S->>P: borrow connection (first query)
    Note over S,P: connection held from here...
    S->>X: external call (2 s)
    X-->>S: response
    S->>S: JSON serialization (+ hidden lazy-load queries)
    S-->>C: response written
    S->>P: ...returned only now
```

**The second, quieter problem: hidden N+1 queries.** While Jackson serializes a list of 50 merchants, each `getApiKeys()` silently fires another query. That's 1 query for the list plus 50 more. With `open-in-view=false`, this throws a `LazyInitializationException` instead, a **loud failure in development** rather than a silent slowdown in production. You then load exactly what you need inside the service's `@Transactional` method.

**Which Grafana panel shows it.** On the *Service Overview* dashboard, **Hikari connections**: `active` pinned at 10 and **`pending` > 0**, while the database's CPU is low. That pattern means connections are being *held*, not *used*.

**Interview answer:** "OSIV keeps the persistence context, and therefore a connection, open for the whole request, including serialization and slow I/O. Pool exhaustion then happens at a fraction of the database's real capacity, and N+1 lazy loads get hidden. I disable it and define fetch plans in the service layer."

---

## 3. Percentiles: why you can't average p99s

**What p99 means.** Sort all request times; p99 is the value that **99% of requests are faster than**. It describes your *unluckiest 1 in 100* users. Averages hide them: an average of 50 ms can include requests taking 5 seconds.

**Why averaging p99s is wrong.** Two instances of payment-service:
- **Instance A** served 1,000 requests, p99 = **50 ms**.
- **Instance B** just started and served 10 requests, all slow while it warmed up: p99 = **3,000 ms**.

The average of the p99s is (50 + 3,000) / 2 = **1,525 ms**, which says the service is terrible. In reality, of all 1,010 requests, the 10 slow ones are exactly the slowest 1%, so the true p99 is about **50 ms**. Averaging ignores **how many requests each instance served** and the **shape** of each distribution. Percentiles simply don't add up.

**What a histogram does instead.** Each instance just **counts** requests into buckets:
```
requests ≤ 10 ms:  612      requests ≤ 50 ms:  995      requests ≤ 100 ms: 1000 ...
```
**Counts *can* be added.** Prometheus sums the buckets from all instances, which gives the real combined distribution, and then computes p99 from it (`histogram_quantile`). The trade-off: precision is limited to the bucket boundaries.

**In Paystream.** Our latency targets are things like "`POST /payments` p99 < 300 ms" for the **whole service**, not per instance. That's why `application.yml` sets `percentiles-histogram: true` and the Grafana p99 panel uses:
```promql
histogram_quantile(0.99, sum by (le) (rate(http_server_requests_seconds_bucket[5m])))
```
(`le` = "less than or equal", the bucket label. `sum by (le)` adds the buckets across instances *before* computing the quantile.)

**Interview answer:** "Percentiles aren't aggregatable: averaging per-instance p99s ignores request counts and distributions. Histograms publish bucket counts, which are additive, so you sum across instances and then compute the quantile, at bucket-level precision."

---

## 4. Why we test against real MySQL, not H2

**What H2 is.** An in-memory database written in Java. It's fast and needs no Docker. Its "MySQL mode" **imitates** MySQL's SQL syntax, but it is a **different engine** underneath.

**Differences that would actually bite Paystream:**

| Area | MySQL (production) | H2 | Paystream feature affected |
|---|---|---|---|
| **Locking** | InnoDB row and gap locks, real deadlocks, `SELECT … FOR UPDATE SKIP LOCKED` | Different locking and concurrency engine | Outbox relay and saga timeout sweeper rely on `SKIP LOCKED` (Phases 6, 8); concurrent refunds (Phase 9) |
| **Case sensitivity** | Default collation `utf8mb4_0900_ai_ci`: `Alice@x.com` = `alice@x.com`, so a UNIQUE index treats them as duplicates | Case-sensitive by default | Merchant email uniqueness (Phase 2): a test could pass on H2 and fail in production |
| **SQL features** | `JSON` columns, `CHECK` constraints, `DATETIME(6)`, `BINARY(16)` | Partial or different | Payment metadata, `amount_captured <= amount_authorized` checks |
| **Error behaviour** | Duplicate key = error 1062 | Different codes/messages | **Idempotency** works by catching the duplicate-key error (Phase 4) |
| **Migrations** | Our Flyway SQL is written for MySQL | May not run at all | Every service |

**Rule of thumb:** a test only proves things about the system it actually ran against. Paystream's correctness depends on database behaviour: unique constraints, locks, isolation level. So tests must use the real database. The cost is about 10 seconds of container startup, paid once per test run thanks to Spring's test-context caching.

**Interview answer:** "H2 emulates MySQL syntax, not InnoDB behaviour. Our correctness relies on unique-constraint errors, row locks with SKIP LOCKED, READ COMMITTED semantics and case-insensitive collations, so we test against real MySQL with Testcontainers, using the same image and server flags as production."

---

## 5. MDC and thread pools: why the `finally` cleanup matters

**What MDC is.** MDC (Mapped Diagnostic Context) is a small map **attached to the current thread** (a `ThreadLocal`). The logger automatically adds its contents to every log line. That's how every line gets `request_id` without passing it around:
```json
{"message":"Request rejected...","request_id":"req_01M9R4S..."}
```

**The catch: threads are reused.** Tomcat doesn't create a thread per request; it keeps a pool of ~200 threads and **reuses** them. Data left in a thread's MDC is still there for the **next request** that thread handles.

**What goes wrong without cleanup.** For `request_id` alone, the next request happens to overwrite the old value. Real systems put more in the MDC, though. In Phase 2 we'll add `merchant_id` **only when a request is authenticated**:
1. Thread 7 handles Merchant A's request and sets `merchant_id=mer_A`.
2. Later, thread 7 handles an **unauthenticated** request that never sets `merchant_id`.
3. That request's log lines show `merchant_id=mer_A`.

During a payment incident or a security investigation, you'd blame **the wrong merchant**. Wrong logs are worse than no logs.

**Why `finally` specifically.** If the request throws an exception, cleanup code placed after `chain.doFilter()` never runs. `finally` runs on success **and** on exception:
```java
MDC.put(MDC_KEY, requestId);
try {
    chain.doFilter(request, response);
} finally {
    MDC.remove(MDC_KEY);   // runs even if the request blew up
}
```

**Next-level point (Phase 5):** MDC does *not* follow your work to other threads (`@Async`, Kafka listeners, `CompletableFuture`). Passing context across threads needs explicit context propagation.

**Interview answer:** "MDC is thread-local and servlet threads are pooled, so un-cleared values leak into unrelated requests' logs, mislabelling them. Cleanup goes in `finally` so it runs on exceptions too. MDC also doesn't cross thread boundaries without explicit propagation."

---

## 6. Connection-pool maths: more connections ≠ more throughput

**The calculation.**
```
8 services × 6 instances × 10 connections = 480 connections
MySQL max_connections                     = 300
```
**Not safe.** Our pools open all 10 connections **at startup** (`minimum-idle: 10`). After about 30 instances, new instances fail to start with *"Too many connections"*. You'd also have no room left to connect yourself to debug it. (In the portfolio setup all 7 service databases share **one** MySQL server, so they share one limit.)

**The counter-intuitive part.** Even if MySQL allowed 480, it would be **slower**. A database with 4 CPU cores truly runs about 4–8 queries at a time; the rest wait and fight over memory and locks. A widely cited starting formula:
```
useful connections ≈ (DB CPU cores × 2) + disks  →  about 10 for a 4-core database
```

**How to size it properly** (Little's Law, from the blueprint):
```
connections busy on average = queries per second × time each query holds a connection
e.g. 200 queries/s × 5 ms = 1 connection busy on average  →  a pool of 10 is generous
```

**What to change:**
1. Keep the rule `Σ (instances × pool size) ≤ 80% of max_connections`. The other 20% is for admin access, migrations and monitoring.
2. Use **smaller pools** per instance (e.g. 5) when you run many instances.
3. Give critical services (payment, ledger) **their own database server** in production. Then the limit is per service.
4. **Senior insight:** autoscaling the app can *kill the database*. Each new instance adds 10 connections, so the autoscaling limit must respect the connection budget.

**Interview answer:** "480 exceeds 300, so instances fail at startup. Beyond the hard limit, throughput peaks at a small multiple of DB cores, so I size pools with Little's Law, cap total connections at about 80% of max_connections, and coordinate autoscaling limits with the connection budget."

---

## 7. Redis eviction policy: what happens when Redis is full

**The setting.** When Redis reaches `maxmemory` (256 MB in our Compose setup), the **eviction policy** decides what happens next:
- `noeviction` (ours): **new writes fail** with an error. Nothing is deleted.
- `allkeys-lru`: Redis **deletes the least-recently-used keys** to make room, silently.
- `volatile-lru`: like `allkeys-lru`, but only among keys that have a TTL.

**What an idempotency key is.** Redis's memory that "this request already ran" (Phase 4). If it disappears early and the merchant retries, Redis says "never seen it".

**Arguments for `allkeys-lru`:**
- Redis stays writable under memory pressure, with no errors returned to merchants.
- **Our design survives it:** the MySQL unique constraint is the real guard ([blueprint §10.2](../00-system-design-blueprint.md#102-idempotency-algorithm-core-of-phase-4)), so a retry whose key was evicted can't create a second payment. It falls back to the database path, which is just slower.

**Arguments against (why we chose `noeviction`):**
- **It's silent.** You'd never know you'd outgrown Redis; you'd just see more database load and lose your fast path without any alert.
- **Redis holds more than idempotency keys.** LRU might evict **rate-limit counters**, which resets an abusive merchant's limit, or the **in-progress locks** that stop simultaneous duplicate requests, sending more of them to the database.
- **Loud failures can be monitored**: a memory alert at 80% gives time to act. Silent degradation can't be.

**The catch with our choice:** with `noeviction`, our code *must* treat "Redis refused the write" like "Redis is down", meaning fall back to the database path instead of returning a 500. Phase 4 builds and tests exactly that.

**Senior answer:** "Separate the uses. A cache instance (e.g. the API-key cache) gets `allkeys-lru`, because losing an entry costs only a reload. A coordination instance (idempotency, rate limits) gets `noeviction`, with memory alerts and a database fallback, because losing an entry silently changes behaviour."

---

## Self-check

Answer in a sentence or two each, in your own words, without scrolling up.

1. In one sentence: why does a random primary key make inserts slower once the table is large?
2. The Hikari panel shows `active = 10`, `pending = 6`, and the database CPU is at 5%. What's the most likely cause, and which setting did we change to prevent it?
3. Instance A's p99 is 40 ms (5,000 requests); instance B's is 900 ms (20 requests). Is the service's real p99 closer to 40 or 470? Why?
4. Name one Paystream feature that could pass its tests on H2 but break on MySQL.
5. Why must the MDC cleanup be in `finally` and not just after `chain.doFilter()`?
6. 4 services × 3 instances × pool 10, and `max_connections = 150`. Safe by our 80% rule? Show the numbers.
7. If Redis evicted an idempotency key and the merchant retried, would Paystream charge twice? What prevents it?

### Original interview questions (try again after the self-check)

1. Why does InnoDB care whether a primary key is random (UUIDv4) or time-ordered (UUIDv7)? What is a page split?
2. `open-in-view` defaults to `true` in Spring Boot. What problem does it cause under load, and how would you detect it in Grafana?
3. Why do in-JVM percentiles not aggregate across 3 instances, while Prometheus histograms do?
4. Why is H2 a poor substitute for MySQL in integration tests for *this* project? Name two concrete differences.
5. What could go wrong if `RequestIdFilter` didn't clear the MDC in `finally`?
6. Hikari pool 10, 6 instances of each of 8 services, one MySQL with `max_connections=300`. Is that safe? What's the formula, and what would you change?
7. Redis is configured `noeviction`. Argue for and against `allkeys-lru` for an idempotency store.
