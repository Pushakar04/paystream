# Paystream — System Design Blueprint

| | |
|---|---|
| **Document** | System Design Blueprint (HLD + initial LLD) |
| **Status** | APPROVED (2026-12-13): all §21 recommendations accepted |
| **Version** | 1.0 |
| **Changes since 0.1** | Spring Boot 4.2 instead of 3 (ADR-0013); free-tier AWS deployment (§17.5, §18.2a); least-privilege DB users (ADR-0014) |
| **Scope** | Requirements, capacity, architecture, data, events, reliability, security, deployment, roadmap |
| **Non-goal of this doc** | Code. No code is written until this blueprint is approved. |

> **Honesty rule for this document.** Every capacity number here is a **theoretical estimate** from stated assumptions. None of it is a benchmark result. Measured numbers will go in `docs/benchmarks/` and will be labelled *local*, *cloud* or *simulated*.

---

## Table of Contents

1. [Refined Problem Statement](#1-refined-problem-statement)
2. [Requirements](#2-requirements)
3. [Traffic & Workload Assumptions](#3-traffic--workload-assumptions)
4. [Capacity Estimation](#4-capacity-estimation)
5. [High-Level Architecture](#5-high-level-architecture)
6. [Service Responsibilities](#6-service-responsibility-breakdown)
7. [API Contracts (initial)](#7-api-contracts-initial)
8. [Database Architecture & Schema](#8-database-architecture--initial-schema)
9. [Kafka Topic & Event Design](#9-kafka-topic--event-design)
10. [Redis Architecture](#10-redis-architecture)
11. [Payment Lifecycle & Saga](#11-payment-lifecycle--saga-workflow)
12. [Critical Sequence Diagrams](#12-critical-sequence-diagrams)
13. [Scalability Strategy](#13-scalability-strategy)
14. [Failure-Handling Strategy](#14-failure-handling-strategy)
15. [Security Architecture](#15-security-architecture)
16. [Observability](#16-observability)
17. [Cloud Deployment Architecture](#17-cloud-deployment-architecture)
18. [Cost-Conscious Infrastructure](#18-cost-conscious-infrastructure-recommendations)
19. [Implementation Roadmap](#19-implementation-roadmap)
20. [Architecture Decisions & Trade-offs](#20-key-architecture-decisions--trade-offs)
21. [Open Decisions for Review](#21-unresolved-decisions--review-required)
22. [Mentor Challenges](#22-mentor-challenges--interview-questions-for-you)

---

## 1. Refined Problem Statement

Paystream is a **payment gateway**. It sits between **merchants** (businesses that sell things) and **acquirers/banks** (institutions that move money). A merchant's backend calls Paystream's API to collect money from a **payer** (end customer). Paystream:

1. authenticates the merchant,
2. records the payment intent,
3. obtains authorization from an acquirer (here a **simulated acquirer**),
4. captures, cancels or refunds funds,
5. records every money movement in an **immutable double-entry ledger**,
6. notifies the merchant asynchronously through **signed webhooks**, and
7. **reconciles** its records against the acquirer's settlement reports.

**The hard problem is correctness, not raw throughput.** A payment platform must never:

- charge a payer twice for one intent (idempotency),
- lose a payment it has acknowledged (durability),
- let money appear or vanish in its books (ledger invariants),
- leave a payment in an unexplained state (state machine + reconciliation),

and it must keep these guarantees **while networks time out, processes crash, and brokers go down**.

### Clarifying "users" (an assumption challenge)

The brief says *1 million registered users* and *100,000+ concurrent users*. In a payment gateway **humans do not call the API directly**: merchant servers do. So this document separates:

| Term | Meaning in Paystream |
|---|---|
| **Registered payers** | End customers known across all merchants (1M target) |
| **Merchants** | Businesses with API keys (assumed 20,000 at the 1M-payer tier) |
| **Dashboard users** | Merchant employees who log into the dashboard (≈2 per merchant) |
| **Concurrent users** | Payers in an active checkout session at the same instant |
| **API requests** | HTTP calls from merchant backends / dashboards to Paystream |
| **Payment transactions** | Payment *attempts* that reach the authorization step |

Treating "1M users" as "1M requests per second" is a common mistake, and so is treating it as "trivial load". §4 does the arithmetic.

---

## 2. Requirements

### 2.1 Functional Requirements

| ID | Requirement | Notes |
|---|---|---|
| FR-1 | Merchant registration, login (dashboard) | Email + password, JWT sessions, roles |
| FR-2 | API key authentication | Test/live keys, hashed at rest, rotation with grace period |
| FR-3 | Create payment (payment intent) | Amount in minor units, currency, tokenized instrument, merchant reference |
| FR-4 | Confirm → authorize; capture (auto or manual, full or partial ≤ authorized) | One capture per payment in v1 |
| FR-5 | Cancel (void) an uncaptured payment | Releases the authorization hold |
| FR-6 | Full and partial refunds | Σ refunds ≤ captured amount, each refund idempotent |
| FR-7 | Payment status, transaction history (filter, cursor pagination) | History served from read model |
| FR-8 | Double-entry ledger | Immutable postings, balances per account |
| FR-9 | Merchant reporting | Daily volumes, success rates, refunds, fees |
| FR-10 | Webhook endpoint registration + signed delivery | Retries, delivery log, manual redelivery |
| FR-11 | Reconciliation | Daily settlement-file matching, resolution of UNKNOWN outcomes |
| FR-12 | Admin/ops APIs | Stuck sagas, DLQ replay, outbox stats, manual resolution with audit |

**Out of scope (v1, explicitly):** real card networks, real PAN/CVV handling, 3-D Secure, FX conversion, merchant payouts to real bank accounts, disputes/chargebacks (designed for, not built), a rich front-end UI (Swagger UI + Grafana serve as the demo surface; see Open Decision D-12).

### 2.2 Non-Functional Requirements

| Category | Target (production design) | Portfolio reality |
|---|---|---|
| **Availability** | 99.95% for payment write APIs (≈22 min/month downtime) | Single-AZ VM: ~99.5% realistic. Stated plainly in the README |
| **Latency (server-side, excludes internet RTT)** | `POST /payments` p99 < 300 ms; `GET /payments/{id}` p99 < 100 ms; confirm → `202` p99 < 300 ms | Measured with k6 in Phase 15 |
| **Time to terminal state** | p95 < 3 s from confirm to AUTHORIZED/DECLINED (simulator latency 100–800 ms) | Measured |
| **Webhook latency** | First delivery attempt p95 < 5 s after the state change | Measured |
| **Durability** | RPO = 0 for acknowledged payments within a region (sync/semi-sync replica); cross-region RPO ≤ 5 min | Portfolio: daily snapshots + binlog; RPO ≈ minutes |
| **Recovery** | RTO ≤ 15 min (region-internal failover) | Portfolio: manual restore runbook |
| **Consistency** | Strong (ACID) inside an aggregate (payment, ledger entry). Eventual across services: ledger lag p99 < 5 s, read-model lag p99 < 10 s | Measured as consumer lag |
| **Correctness** | 0 duplicate captures, 0 unbalanced journal entries, 0 lost acknowledged payments | Verified by invariant checks + chaos tests |
| **Scalability** | Every stateless service scales horizontally; no in-memory session affinity | Demonstrated by scaling replicas under k6 |
| **Security** | No PAN/CVV storage, TLS everywhere public, hashed API keys, signed webhooks, audit trail | See §15 |
| **Observability** | Every request traceable across HTTP **and Kafka** hops; RED metrics per endpoint; structured JSON logs with trace IDs | See §16 |

### 2.3 Consistency Requirements (per data type)

| Data | Required consistency | Mechanism |
|---|---|---|
| Payment state | Linearizable per payment | Single-row optimistic lock (`version`) + state machine guard |
| Idempotency decision | Linearizable per (merchant, key) | DB unique constraint (authoritative) + Redis fast path |
| Ledger entry | Atomic, balanced | One DB transaction per journal entry; Σdebit = Σcredit check |
| Merchant balance | Strong at write, eventual for display | Balance rows updated in the posting transaction |
| Reports / history | Eventual (seconds) | CQRS read model from events |
| Webhooks | At-least-once, unordered | Event IDs for consumer dedupe; ordering not promised |

### 2.4 Failure Scenarios the Design Must Survive

| # | Failure | Required behaviour |
|---|---|---|
| F1 | Merchant retries the same request (network timeout on their side) | Same response, no second payment |
| F2 | Two identical requests arrive simultaneously on different instances | Exactly one executes; other gets `409` or the replayed result |
| F3 | Service crashes after DB commit, before event publish | Event still published (outbox) |
| F4 | Kafka unavailable for minutes | APIs that only write the DB keep working; events queue in outbox; processing resumes |
| F5 | Acquirer times out; outcome unknown | Never blindly re-authorize with a new ID; mark UNKNOWN; resolve via status inquiry/reconciliation |
| F6 | Consumer receives a duplicate or out-of-order event | Idempotent no-op; illegal transitions rejected and logged |
| F7 | Ledger posting fails after capture | Retry until it succeeds (do **not** compensate a real capture); DLQ + alert |
| F8 | Merchant webhook endpoint down for hours | Exponential backoff up to 72 h, then DEAD + manual redelivery |
| F9 | Redis down | Idempotency degrades to DB-only (slower, still correct); rate limiter fails open with local limits |
| F10 | MySQL primary failover | Brief write unavailability (≤ 60–120 s on Multi-AZ); clients retry with the same idempotency key |
| F11 | Poison message | Moves to DLT after bounded retries; does not block the partition forever |
| F12 | Retry storm against a degraded acquirer | Circuit breaker opens; retries have jitter and budgets |

### 2.5 Explicit Design Assumptions

1. Single currency per payment; no FX. Amounts are `BIGINT` **minor units** (paise, cents). **Never floating point.**
2. Payment instruments are **simulated tokens** (e.g. `tok_success`, `tok_decline_insufficient_funds`, `tok_timeout_then_success`) produced by a simulated vault. The simulator's behaviour is driven by these tokens, which makes failure tests deterministic.
3. The acquirer supports **idempotent requests keyed by our `acquirer_request_id`** and a **status inquiry** endpoint. Real acquirers mostly do. Where one doesn't, we rely on reconciliation alone.
4. The acquirer produces a **daily settlement file** (simulated, written to S3/local disk).
5. Payments are **asynchronous after confirm** (`202 Accepted`). This matches Indian rails (UPI, netbanking redirects), where the result arrives later. See Open Decision D-2.
6. Primary deployment region: **AWS ap-south-1 (Mumbai)**.

---

## 3. Traffic & Workload Assumptions

| Symbol | Assumption | Value | Rationale |
|---|---|---|---|
| R | Registered payers | 1,000,000 | Brief |
| M | Merchants | 20,000 | ≈ 50 payers per merchant on average (long-tail distribution) |
| d | Daily active ratio | 10% | Typical for a transactional (non-social) product |
| p | Payment attempts per DAU per day | 2 | Includes retries after declines |
| s | Authorization success rate | 85% | Industry-typical for cards/UPI blends |
| h | Share of daily traffic in the peak hour | 12% | Evening peak in India (~8–10 pm) |
| b | Flash-sale burst multiplier over peak hour | 10× | Festival sale / ticket drop |
| a | Merchant API calls per attempt | 6.5 | create 1 + confirm 1 + capture 0.3 (manual-capture merchants) + status polls 4 + refunds 0.05 + misc 0.15 |
| w | Webhooks per attempt | 2 | e.g. `payment.authorized` + `payment.captured` |
| D | Dashboard requests/day | 240,000 | 40k dashboard users × 20% daily × 30 requests |
| e | Kafka messages per attempt | 10 | ~5 domain events + 2 commands + 2 replies + 1 ledger event |

---

## 4. Capacity Estimation

### 4.1 The 1M-payer tier, step by step

**Daily active users**
```
DAU = R × d = 1,000,000 × 0.10 = 100,000
```

**Payment attempts**
```
attempts/day   = DAU × p              = 100,000 × 2      = 200,000
successful/day = attempts × s         = 200,000 × 0.85   = 170,000
avg TPS        = 200,000 / 86,400                         ≈ 2.3 payments/s
peak-hour TPS  = 200,000 × 0.12 / 3,600                   ≈ 6.7 payments/s   (≈ 2.9× avg)
burst TPS      = 6.7 × 10                                 ≈ 67 payments/s
```

**API requests**
```
merchant API/day = 200,000 × 6.5        = 1,300,000
total API/day    = 1,300,000 + 240,000  = 1,540,000
avg RPS          = 1,540,000 / 86,400   ≈ 18 RPS
peak-hour RPS    = 18 × 2.9             ≈ 52 RPS
burst RPS        = 52 × 10              ≈ 520 RPS
```

**Read:write ratio (at the API)**
```
writes/attempt = create 1 + confirm 1 + capture 0.3 + refund 0.05 = 2.35
reads/day      = 200,000 × 4 polls + 240,000 dashboard = 1,040,000
writes/day     = 200,000 × 2.35                         =   470,000
read:write     ≈ 2.2 : 1
```
> **Insight.** A payment platform is **write-heavy** compared with typical web apps (often 100:1). Internally every API write fans out into roughly 25 row writes: history, outbox, saga, inbox, ledger and webhook rows. **Caching cannot save us; write-path efficiency can.** The primary MySQL is the first real bottleneck, not the JVM.

### 4.2 The "100,000 concurrent users" scenario (Little's Law)

Concurrent **users** ≠ concurrent **requests**. Little's Law: `L = λ × W`.

```
Assume: 100,000 payers in active checkout sessions simultaneously (flash sale),
        each session causes 1 Paystream API call every 20 s (via the merchant backend)
        each payer makes 1 payment attempt within a 10-minute window

API arrival rate     λ = 100,000 / 20 s          = 5,000 RPS
In-flight requests   L = 5,000 × 0.1 s (latency) = 500 concurrent requests
Payment rate           = 100,000 / 600 s         ≈ 167 payments/s
```

So "100k concurrent users" means about **5,000 RPS and about 170 payments/s** sustained for minutes. That is our **stretch design target**. We will not claim it until k6 shows it (Phase 15). Note that 100k concurrent out of 1M registered (10% online at once) is only plausible during a flash sale.

**Design targets**

| Target | API RPS | Payments/s | Status |
|---|---|---|---|
| T1: 1M payers, normal peak | ~50 | ~7 | Theoretical |
| T2: 1M payers, flash sale | ~520 | ~67 | Theoretical |
| T3: 100k concurrent (stretch) | ~5,000 | ~170 | Theoretical, **to be benchmarked** |

### 4.3 Storage growth

Bytes per **payment attempt**, including roughly 1.5–2× for InnoDB secondary indexes:

| Table | Rows / attempt | Bytes |
|---|---|---|
| payments | 1 | 1.2 KB |
| payment_status_history | ~4 | 0.9 KB |
| authorization_attempts | ~2 | 0.9 KB |
| saga_instances | 1 | 0.75 KB |
| journal_entries + ledger_lines (85% succeed) | 1 + 3 | 0.85 KB |
| webhook events + deliveries | 2 + 2 | 2.6 KB |
| read model | 1 | 1.0 KB |
| **Durable total** | | **≈ 8 KB** |
| outbox, idempotency, inbox (transient, purged after 7 days) | ~25 | ≈ 9 KB |

```
durable/day  = 200,000 × 8 KB          ≈ 1.6 GB/day  ≈ 584 GB/year
transient    = 200,000 × 9 KB × 7 days ≈ 12.6 GB (steady state)
```
**Implication:** keep 90–180 days hot in MySQL (≈150–300 GB), archive older payment and webhook data to S3 (Parquet), and keep the **ledger** for the full regulatory retention period (multi-year; an RBI/legal retention period would be confirmed for a real deployment).

### 4.4 Kafka volume

```
messages/day   = 200,000 × 10          = 2,000,000
bytes/day      = 2,000,000 × ~1 KB     ≈ 2 GB  (×3 replication = 6 GB/day)
7-day retention                          ≈ 42 GB cluster disk
burst msg/s    = 67 × 10               ≈ 670 msg/s
stretch msg/s  = 167 × 10              ≈ 1,700 msg/s
```
That is a small fraction of what a 3-broker cluster can do. **Kafka throughput is not our constraint. Consumer processing (DB writes per message) is.**

**Partition sizing**
```
partitions ≥ max( target_msg_rate / producer_rate_per_partition,
                  target_msg_rate / consumer_rate_per_partition )

consumer_rate_per_partition ≈ 1 / (5 ms DB txn per message) ≈ 200 msg/s (single-threaded)
payment-events at stretch    ≈ 5 events × 167/s ≈ 850 msg/s → ≥ 5 partitions
× 2–3 growth headroom        → 12 partitions
```
We choose **12**: divisible by 1, 2, 3, 4, 6 and 12 consumer instances, so load splits evenly. At the 10M tier use 48. **Adding partitions later remaps keys to partitions** and breaks per-key ordering during the transition, so we over-provision up front.

### 4.5 Redis memory

| Use | Keys | Bytes/key | Memory |
|---|---|---|---|
| Idempotency (24 h TTL, no response body; body lives in MySQL) | 470,000 | ~400 B | ~190 MB |
| Rate-limit buckets | 40,000 | ~150 B | ~6 MB |
| API-key cache | 40,000 | ~500 B | ~20 MB |
| Refresh-token denylist / sessions | 40,000 | ~300 B | ~12 MB |
| **Total (× 1.5 fragmentation)** | | | **≈ 350 MB** |

A single 1.4–3 GB node with one replica is ample at the 1M tier.

### 4.6 Network bandwidth

```
stretch: 5,000 RPS × (1 KB request + 2 KB response) = 15 MB/s ≈ 120 Mbps at the edge
internal amplification (Kafka RF=3, DB replication, service hops) ≈ ×3 → ~360 Mbps
```
This is well within a single ALB and normal instance networking.

### 4.7 Database write load (the real bottleneck)

```
row writes per attempt  ≈ 25
stretch                 = 167 × 25 ≈ 4,200 row writes/s, ≈ 1,000–1,500 commits/s
```
A well-tuned MySQL 8 on a 4–8 vCPU instance with gp3/io2 storage and group commit should sustain this, but **commit latency (fsync) is what we must measure first** in Phase 15. Mitigations, in order: batch outbox publishing, smaller transactions, split service schemas onto separate instances, then (only if needed) shard.

### 4.8 Multi-scale model

Same formulas, d = 10%, p = 2:

| Registered | DAU | Attempts/day | Avg TPS | Peak-hr TPS | Burst TPS | Burst API RPS | Durable storage/yr |
|---|---|---|---|---|---|---|---|
| 10k | 1k | 2k | 0.02 | 0.07 | 0.7 | ~5 | ~6 GB |
| 100k | 10k | 20k | 0.23 | 0.7 | 7 | ~52 | ~58 GB |
| **1M** | **100k** | **200k** | **2.3** | **6.7** | **67** | **~520** | **~584 GB** |
| 10M | 1M | 2M | 23 | 67 | 670 | ~5,200 | ~5.8 TB |

**How the architecture changes at each scale**

| Scale | What is sufficient | First bottleneck | Change required |
|---|---|---|---|
| **10k** | One VM; honestly, a modular monolith would do | None, really | Backups and monitoring |
| **100k** | One VM, Docker Compose, single MySQL | Ops toil, single point of failure | Automated backups, alerts |
| **1M** | 2+ replicas per service across 2 AZs; managed MySQL Multi-AZ; Redis primary+replica; 3-broker Kafka; read replica for reporting | MySQL primary failover time; webhook I/O | Separate webhook worker pool (bulkhead); read replica / CQRS store |
| **10M** | Physically separate DB per service; payment DB on a larger instance; 48 partitions; autoscaling on consumer lag | Payment DB commit throughput; hot merchants; storage size | Time partitioning + archival; Debezium CDC outbox; sharding plan by `merchant_id`; multi-region DR |
| **100M+** | Cell-based architecture: N independent stacks, merchants pinned to cells | Blast radius, global coordination | Cell router, per-cell DBs, global ledger aggregation |

> **Architect's honesty note.** At 1M registered payers our *average* load (2.3 TPS) fits on a laptop. The distributed design is justified by **fault isolation** (a slow merchant webhook must not slow payments), **independent scaling** of I/O-bound and CPU-bound work, **burst tolerance**, and **learning goals**. It is **not** justified by average throughput. Expect to be asked about this in interviews, and say it before they do.

---

## 5. High-Level Architecture

### 5.1 Architecture diagram

Solid arrows are **synchronous HTTP**. Dashed arrows are **asynchronous Kafka**.

```mermaid
flowchart LR
    subgraph CLIENTS["Clients"]
        MB["Merchant backend<br/>API key"]
        MDASH["Merchant dashboard<br/>JWT"]
        OPS["Ops / admin<br/>JWT + ADMIN role"]
    end

    subgraph EDGE["Edge"]
        LB["ALB / Nginx<br/>TLS termination"]
        GW["api-gateway<br/>Spring Cloud Gateway<br/>authN, rate limit, routing"]
    end

    subgraph CORE["Core services"]
        MER["merchant-service<br/>merchants, users, API keys"]
        PAY["payment-service<br/>payments, refunds,<br/>idempotency, saga orchestrator"]
        AUTHZ["authorization-service<br/>acquirer adapter,<br/>resilience, UNKNOWN tracking"]
        LED["ledger-service<br/>double-entry postings,<br/>balances"]
        NOTI["notification-service<br/>webhook endpoints,<br/>signed delivery, retries"]
        REC["reconciliation-service<br/>settlement matching,<br/>UNKNOWN resolution"]
        REP["reporting-service<br/>CQRS read models"]
    end

    subgraph DATA["Data infrastructure"]
        K[("Kafka<br/>3 brokers, KRaft")]
        RD[("Redis<br/>idempotency, rate limit,<br/>key cache")]
        DBM[("merchant_db")]
        DBP[("payment_db")]
        DBA[("authorization_db")]
        DBL[("ledger_db")]
        DBN[("notification_db")]
        DBR[("recon_db")]
        DBQ[("reporting_db")]
    end

    subgraph EXT["External, simulated"]
        ACQ["acquirer-simulator"]
        SF[("settlement files<br/>S3")]
        WH["merchant webhook<br/>endpoints"]
    end

    MB --> LB
    MDASH --> LB
    OPS --> LB
    LB --> GW
    GW --> MER
    GW --> PAY
    GW --> NOTI
    GW --> REP
    GW --> LED
    GW --> REC
    GW --- RD
    PAY --- RD

    MER --- DBM
    PAY --- DBP
    AUTHZ --- DBA
    LED --- DBL
    NOTI --- DBN
    REC --- DBR
    REP --- DBQ

    AUTHZ -->|"REST, 2 s timeout,<br/>circuit breaker"| ACQ
    REC -->|"status inquiry"| ACQ
    ACQ -.->|"daily file"| SF
    SF -.-> REC
    NOTI -->|"HTTPS POST,<br/>HMAC signed"| WH

    PAY -.->|"commands + payment events"| K
    K -.->|"commands"| AUTHZ
    AUTHZ -.->|"replies"| K
    K -.->|"replies, ledger events"| PAY
    K -.->|"payment events"| LED
    LED -.->|"ledger events"| K
    K -.->|"payment events"| NOTI
    K -.->|"all domain events"| REP
    K -.->|"payment + authz events"| REC
    REC -.->|"resolution events"| K
    MER -.->|"merchant events"| K
    K -.->|"key revoked"| GW
```

### 5.2 Architectural style, in one paragraph

**Database-per-service microservices** with **orchestrated sagas** for the payment lifecycle, the **transactional outbox** for every state change that other services need to know about, **idempotent consumers** (inbox table) everywhere, and a **CQRS read side** for history and reporting. Synchronous calls exist only where a caller cannot proceed without the answer: edge → service, and service → external acquirer. Service-to-service business communication is asynchronous through Kafka, so one service's outage stalls progress but **loses nothing**.

### 5.3 Why these service boundaries (and not more)

| Boundary | Reason it is separate | Could it be merged? |
|---|---|---|
| merchant ↔ payment | Different change rates, data sensitivity (credentials vs money) and scaling | Yes in a monolith; separating them teaches auth propagation |
| payment ↔ authorization | Authorization does slow external I/O to banks and needs bulkheads, circuit breakers and per-acquirer routing. Isolating it keeps acquirer slowness from exhausting payment-service threads | Could be a module in payment-service. Kept separate for fault isolation |
| ledger | Financial system of record. Strictest invariants, different retention, a separate team in real companies | **Must not** be merged into payment tables |
| notification | Pure outbound I/O to untrusted endpoints that can be slow for hours; scales with merchant count, not TPS | Never share thread pools with payments |
| reconciliation | Batch workload, file processing, different schedule | Could be a scheduled job in authorization-service (D-1) |
| reporting | Read-heavy aggregates that must not load the write DB | Could start as a read replica (D-1) |

We deliberately **do not** add: a service mesh, a separate "user service", a separate "fraud service", GraphQL, or event sourcing. Each would add moving parts without a requirement that needs it.

---

## 6. Service Responsibility Breakdown

| Service | Owns (source of truth) | Exposes (sync) | Publishes | Consumes | Key patterns |
|---|---|---|---|---|---|
| **api-gateway** | Nothing persistent | Routes `/v1/**`, `/admin/**` | — | `merchant.events` (key revocation) | API-key verification, JWT validation, Redis token-bucket rate limiting, request-ID/trace injection, header sanitization |
| **merchant-service** | merchants, merchant_users, api_keys, audit_log | Signup, login, refresh, keys CRUD/rotate, `/internal/api-keys/verify` | MerchantRegistered, MerchantSuspended, ApiKeyCreated/Revoked | — | Argon2id/BCrypt passwords, HMAC-SHA256 key hashing, outbox |
| **payment-service** | payments, refunds, status history, idempotency_records, saga_instances | Payment & refund APIs | Payment/refund domain events; authorization commands | authorization replies, ledger events, recon resolutions | Idempotency, state machine, saga orchestrator, outbox, inbox, optimistic locking |
| **authorization-service** | authorization_attempts, acquirer routing config | Internal admin only | Authorization replies | Authorization commands | Anti-corruption layer, Resilience4j (timeout, CB, bulkhead, retry), UNKNOWN outcomes, status inquiry |
| **ledger-service** | accounts, journal_entries, ledger_lines, account_balances | Balances, entries (read) | LedgerEntryPosted, LedgerPostingFailed | PaymentCaptured, RefundSucceeded, settlement events | Double-entry, immutability, idempotent posting, invariant checker |
| **notification-service** | webhook_endpoints, webhook_events, webhook_deliveries | Endpoint CRUD, delivery log, redeliver | — (metrics only) | Payment/refund events | HMAC signing, DB-scheduled retries with exponential backoff + jitter, per-endpoint circuit breaking |
| **reconciliation-service** | recon_runs, settlement_records, discrepancies, local projection of attempts | Run/inspect recon (admin) | ReconciliationResolved (outcome for UNKNOWN), DiscrepancyDetected | Payment + authorization events | Three-way match (Paystream ↔ ledger ↔ acquirer), idempotent file ingestion |
| **reporting-service** | payment_read_model, merchant_stats_15m, event_log (archive + inbox) | History search, summaries | — | Payment and ledger events (Phase 12, P12-10) | CQRS projection, exactly-once apply via the archive, rebuild from the archive (Phase 12, P12-2) |
| **acquirer-simulator** *(external)* | Its own fake bank state | `/authorize`, `/capture`, `/void`, `/refund`, `/status/{requestId}` | Settlement files | — | Configurable latency, decline, timeout, "processed but timed out", 5xx, chaos modes |

**Shared libraries (not services):** `event-contracts` (event schemas + envelope), `outbox-starter` (outbox table + relay), `inbox-starter` (idempotent consumer), `idempotency-starter`, `observability-starter`, `test-support` (Testcontainers base classes). Shared code is limited to **technical** concerns. **No shared domain entities** across services, because that becomes a distributed monolith.

### 6.1 Internal layering per service (hexagonal / ports and adapters)

```mermaid
flowchart TB
    subgraph SVC["payment-service"]
        direction TB
        API["api: controllers, DTOs, validation,<br/>exception → problem+json"]
        APP["application: use cases,<br/>transaction boundaries, saga orchestrator"]
        DOM["domain: Payment aggregate, state machine,<br/>Money value object, domain events"]
        PORTS["ports: PaymentRepository, EventPublisher,<br/>IdempotencyStore, Clock"]
        INFRA["infrastructure: JPA adapters, outbox,<br/>Kafka listeners, Redis adapter"]
    end
    API --> APP
    APP --> DOM
    APP --> PORTS
    INFRA -.implements.-> PORTS
```
Controllers contain **no business logic**. The domain layer has **no Spring/JPA imports** where practical (JPA mapping can live in separate entity classes, or use annotations pragmatically. See D-9), so state-machine rules are unit-testable in milliseconds.

---

## 7. API Contracts (initial)

Full OpenAPI 3.1 specs are produced per phase. This section fixes the **conventions** and the **endpoint inventory**.

### 7.1 Conventions

| Concern | Convention |
|---|---|
| Base path / versioning | `/v1/...` URI versioning; additive changes only within a version |
| Auth (merchant server) | `Authorization: Bearer ps_live_<prefix>_<secret>` (or `ps_test_...`) |
| Auth (dashboard) | `Authorization: Bearer <JWT>` (15 min access token, rotating refresh token) |
| Idempotency | `Idempotency-Key` header, **required** on all mutating payment/refund endpoints; 1–64 chars `[A-Za-z0-9_-]`; scoped per merchant; retained 24 h in Redis and 7 days in MySQL |
| Money | `{"amount": 125000, "currency": "INR"}`, meaning ₹1,250.00 in minor units. ISO-4217 allow-list. Max amount per merchant configurable |
| IDs | Prefixed opaque IDs: `pay_`, `re_`, `mer_`, `evt_`, `whe_`, `key_` + base32-encoded UUIDv7 |
| Timestamps | RFC 3339 UTC: `2026-12-13T10:15:30.123Z` |
| Pagination | Cursor based: `?limit=50&starting_after=pay_...`; no offset pagination on large tables |
| Errors | RFC 9457 `application/problem+json` with a stable machine `code` |
| Tracing | `X-Request-Id` echoed; W3C `traceparent` accepted/propagated |
| Rate limit headers | `RateLimit-Limit`, `RateLimit-Remaining`, `Retry-After` on 429 |

### 7.2 Endpoint inventory

**Merchant & auth (merchant-service)**

| Method | Path | Auth | Purpose |
|---|---|---|---|
| POST | `/v1/merchants` | public (rate-limited by IP) | Register merchant + owner user |
| POST | `/v1/auth/login` | public | Returns access + refresh tokens |
| POST | `/v1/auth/refresh` | refresh token | Rotate refresh token (reuse detection) |
| POST | `/v1/auth/logout` | JWT | Revoke refresh token family |
| GET | `/v1/merchants/me` | JWT / API key | Merchant profile |
| POST | `/v1/api-keys` | JWT (OWNER, ADMIN) | Create key; **secret returned once** |
| GET | `/v1/api-keys` | JWT | List keys (prefix, mode, last used, never the secret) |
| POST | `/v1/api-keys/{id}/rotate` | JWT (OWNER, ADMIN) | New key; old key valid for a grace period (default 24 h) |
| DELETE | `/v1/api-keys/{id}` | JWT (OWNER, ADMIN) | Revoke immediately |

**Payments & refunds (payment-service)**

| Method | Path | Idempotency | Purpose |
|---|---|---|---|
| POST | `/v1/payments` | required | Create payment (status `CREATED`); `confirm: true` creates + confirms |
| POST | `/v1/payments/{id}/confirm` | required | Start authorization → `202`, status `AUTHORIZATION_PENDING` |
| POST | `/v1/payments/{id}/capture` | required | Capture (full or partial ≤ authorized) for `capture_method=MANUAL` |
| POST | `/v1/payments/{id}/cancel` | required | Void before capture |
| GET | `/v1/payments/{id}` | — | Current status (from primary DB, **not** cache) |
| GET | `/v1/payments` | — | History (from reporting read model) |
| POST | `/v1/payments/{id}/refunds` | required | Full/partial refund |
| GET | `/v1/refunds/{id}` | — | Refund status |

**Webhooks (notification-service)**

| Method | Path | Purpose |
|---|---|---|
| POST / GET / PATCH / DELETE | `/v1/webhook-endpoints[/{id}]` | Manage endpoints and subscribed event types |
| POST | `/v1/webhook-endpoints/{id}/rotate-secret` | New signing secret; both signatures sent during overlap |
| GET | `/v1/events/{id}/deliveries` | Delivery attempts for an event |
| POST | `/v1/webhook-deliveries/{id}/redeliver` | Manual redelivery |

**Ledger, reports**

| Method | Path | Purpose |
|---|---|---|
| GET | `/v1/balances` | Merchant payable balance per currency (ledger-service) |
| GET | `/v1/reports/summary?from&to&granularity=day&timezone` | Volumes, success rate, refunds, fees (reporting-service) |

**Admin (`/admin/v1`, ADMIN role, private network only, every call audited)**

| Method | Path | Purpose |
|---|---|---|
| GET | `/admin/v1/sagas?status=STUCK` | Inspect stuck sagas |
| POST | `/admin/v1/payments/{id}/resolve` | Manual resolution of UNKNOWN (with reason, four-eyes in prod) |
| GET | `/admin/v1/outbox/stats` | Unpublished count, oldest age |
| POST | `/admin/v1/dlq/{topic}/replay` | Replay DLT messages (filtered, rate-limited) |
| POST | `/admin/v1/reconciliation/runs` | Trigger a recon run for a business date |
| GET | `/admin/v1/reconciliation/discrepancies` | Open discrepancies |
| GET | `/admin/v1/ledger/invariants` | Run/inspect Σdebit = Σcredit checks |

### 7.3 Example: create payment

```http
POST /v1/payments HTTP/1.1
Authorization: Bearer ps_test_8f3k2m_Zx...redacted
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
  "metadata": { "channel": "web" },
  "confirm": false
}
```
```http
HTTP/1.1 201 Created
Idempotency-Replayed: false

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
  "payment_method": { "type": "card", "token": "tok_success", "last4": "4242", "brand": "visa" },
  "merchant_reference": "order-78123",
  "created_at": "2026-12-13T10:15:30.123Z",
  "expires_at": "2026-12-13T10:45:30.123Z",
  "livemode": false
}
```

**Validation rules (create):** `amount` integer 1 ≤ x ≤ merchant max (default 10,000,000 minor units); `currency` in allow-list and enabled for merchant; `payment_method.token` matches `^tok_[a-z0-9_]{1,60}$`; `merchant_reference` ≤ 64 chars; `metadata` ≤ 20 keys, keys ≤ 40 chars, values ≤ 500 chars; total body ≤ 16 KB; unknown fields rejected.

### 7.4 Error model

```json
{
  "type": "https://docs.paystream.dev/errors/idempotency-key-reused",
  "title": "Idempotency key reused with a different request",
  "status": 422,
  "code": "IDEMPOTENCY_KEY_REUSED",
  "detail": "Key 'order-78123-attempt-1' was first used with a different request body.",
  "request_id": "req_01JF3Z...",
  "trace_id": "4bf92f3577b34da6a3ce929d0e0e4736"
}
```

| HTTP | `code` | When |
|---|---|---|
| 400 | `VALIDATION_FAILED` (with `errors[]`) | Bean Validation failure |
| 400 | `IDEMPOTENCY_KEY_MISSING` / `IDEMPOTENCY_KEY_INVALID` | Header absent/malformed |
| 401 | `AUTHENTICATION_FAILED` | Bad/revoked/expired key or token (no detail on which) |
| 403 | `FORBIDDEN` / `MODE_MISMATCH` | Role lacks permission; test key on live object |
| 404 | `RESOURCE_NOT_FOUND` | Also returned for other merchants' objects (no existence leak) |
| 409 | `REQUEST_IN_PROGRESS` | Same idempotency key currently executing (`Retry-After: 1`) |
| 409 | `INVALID_STATE_TRANSITION` | e.g. capture a DECLINED payment |
| 409 | `CONCURRENT_MODIFICATION` | Optimistic-lock conflict after internal retries |
| 422 | `IDEMPOTENCY_KEY_REUSED` | Same key, different fingerprint |
| 409 | `CAPTURE_NOT_ALLOWED` | Capture of an `AUTOMATIC` payment (Phase 7 §5.1) |
| 422 | `AMOUNT_EXCEEDS_CAPTURABLE` / `REFUND_EXCEEDS_AVAILABLE` | Business rule |
| 422 | `PAYMENT_EXPIRED` | Confirm after `expires_at` |
| 413 | `PAYLOAD_TOO_LARGE` | Body over 1 MB, refused at the gateway (Phase 13 §2.10) |
| 429 | `RATE_LIMITED` | Token bucket exhausted |
| 431 | `REQUEST_HEADERS_TOO_LARGE` | Request headers over 16 KB, refused at the gateway (Phase 13 §2.10) |
| 500 | `INTERNAL_ERROR` | Unexpected; never leaks stack traces |
| 503 | `SERVICE_UNAVAILABLE` | Dependency down / load shedding (`Retry-After`) |

Payment **declines are not HTTP errors**. They are a successful API call whose resource ends in `DECLINED`, with `failure_code` such as `INSUFFICIENT_FUNDS`, `DO_NOT_HONOR`, `EXPIRED_CARD` or `ACQUIRER_UNAVAILABLE`.

---

## 8. Database Architecture & Initial Schema

### 8.1 Physical layout

- **Logical database per service** (separate schema + separate DB user with least-privilege grants). At portfolio scale these live on **one MySQL 8 instance** to save cost. In production, each critical one (payment, ledger) gets its own instance. Services **never** read another service's schema.
- Engine InnoDB, `utf8mb4`, `transaction_isolation = READ-COMMITTED` (explained below), `innodb_flush_log_at_trx_commit = 1`, `sync_binlog = 1` (durability: no committed transaction lost on crash), `binlog_format = ROW` (needed for CDC/replicas).
- **Primary keys:** `BINARY(16)` **UUIDv7** (time-ordered, so inserts append to the clustered index like auto-increment, but IDs are globally unique, so sharding/merging later needs no re-keying). Outbox uses `BIGINT AUTO_INCREMENT` for strict insertion order. (Decision D-5.)
- **Money:** `BIGINT` minor units + `CHAR(3)` currency. Never `DECIMAL` arithmetic in Java doubles; Java side uses a `Money` value object over `long`.
- **Optimistic locking** (`version INT`) on mutable aggregates; **pessimistic** `SELECT ... FOR UPDATE` only in the ledger balance update, with a deterministic lock order.

**Why READ COMMITTED instead of MySQL's default REPEATABLE READ?** RR uses gap/next-key locks on range scans, which causes surprise deadlocks in queue-like tables (outbox, deliveries). Our correctness comes from unique constraints, optimistic version checks and explicit `FOR UPDATE`, not from snapshot repeatability. This is a deliberate decision to defend in interviews.

### 8.2 ER diagram — payment_db

```mermaid
erDiagram
    PAYMENTS ||--o{ PAYMENT_STATUS_HISTORY : "records"
    PAYMENTS ||--o{ REFUNDS : "has"
    PAYMENTS ||--o| SAGA_INSTANCES : "driven by"
    IDEMPOTENCY_RECORDS }o--|| PAYMENTS : "resolves to"

    PAYMENTS {
        binary16 id PK
        binary16 merchant_id
        varchar merchant_reference
        bigint amount
        char3 currency
        varchar status
        varchar capture_method
        bigint amount_authorized
        bigint amount_captured
        bigint amount_refunded
        varchar payment_method_token
        varchar payment_method_type
        varchar card_last4
        varchar failure_code
        varchar acquirer_reference
        json metadata
        boolean livemode
        datetime6 expires_at
        datetime6 authorized_at
        datetime6 captured_at
        datetime6 created_at
        datetime6 updated_at
        int version
    }
    PAYMENT_STATUS_HISTORY {
        bigint id PK
        binary16 payment_id FK
        varchar from_status
        varchar to_status
        varchar reason
        varchar actor
        binary16 causation_event_id
        datetime6 created_at
    }
    REFUNDS {
        binary16 id PK
        binary16 payment_id FK
        binary16 merchant_id
        bigint amount
        char3 currency
        varchar status
        varchar reason
        varchar acquirer_reference
        varchar failure_code
        datetime6 created_at
        datetime6 updated_at
        int version
    }
    SAGA_INSTANCES {
        binary16 id PK
        binary16 payment_id FK
        varchar saga_type
        varchar current_step
        varchar status
        int step_attempt
        datetime6 step_deadline_at
        json context
        datetime6 created_at
        datetime6 updated_at
        int version
    }
    IDEMPOTENCY_RECORDS {
        binary16 merchant_id PK
        varchar idempotency_key PK
        char64 request_fingerprint
        varchar status
        varchar resource_type
        binary16 resource_id
        smallint response_status
        json response_body
        datetime6 created_at
        datetime6 expires_at
    }
```

Shared technical tables present in **every** service DB that publishes/consumes:

```sql
CREATE TABLE outbox_events (
  id              BIGINT       NOT NULL AUTO_INCREMENT,
  event_id        BINARY(16)   NOT NULL,
  aggregate_type  VARCHAR(40)  NOT NULL,
  aggregate_id    BINARY(16)   NOT NULL,
  event_type      VARCHAR(80)  NOT NULL,
  topic           VARCHAR(120) NOT NULL,
  partition_key   VARCHAR(64)  NOT NULL,
  payload         JSON         NOT NULL,
  headers         JSON         NOT NULL,          -- traceparent, correlation id, etc.
  created_at      DATETIME(6)  NOT NULL,
  published_at    DATETIME(6)  NULL,
  publish_attempts INT         NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_outbox_event_id (event_id),
  KEY idx_outbox_unpublished (published_at, id)
) ENGINE=InnoDB;

CREATE TABLE processed_events (            -- "inbox" for idempotent consumers
  consumer_group  VARCHAR(80)  NOT NULL,
  event_id        BINARY(16)   NOT NULL,
  processed_at    DATETIME(6)  NOT NULL,
  PRIMARY KEY (consumer_group, event_id)
) ENGINE=InnoDB;
```
> **Phase 6 refinement (P6-2, P6-9):** the implemented `outbox_events` stores `payload MEDIUMBLOB` (the codec's exact bytes, not `JSON`), drops `headers` until tracing exists, and adds `event_version`, `aggregate_version`, `last_error` and an `outbox_relay_lease` table. Canonical DDL: `libs/paystream-outbox/src/main/resources/paystream-outbox/mysql/outbox.sql`.

Key payment_db DDL (indexes are the important part):

```sql
CREATE TABLE payments (
  id                    BINARY(16)   NOT NULL,
  merchant_id           BINARY(16)   NOT NULL,
  merchant_reference    VARCHAR(64)  NULL,
  amount                BIGINT       NOT NULL,
  currency              CHAR(3)      NOT NULL,
  status                VARCHAR(32)  NOT NULL,
  capture_method        VARCHAR(16)  NOT NULL,
  amount_authorized     BIGINT       NOT NULL DEFAULT 0,
  amount_captured       BIGINT       NOT NULL DEFAULT 0,
  amount_refunded       BIGINT       NOT NULL DEFAULT 0,
  payment_method_token  VARCHAR(64)  NOT NULL,
  payment_method_type   VARCHAR(16)  NOT NULL,
  card_last4            CHAR(4)      NULL,
  failure_code          VARCHAR(48)  NULL,
  failure_message       VARCHAR(255) NULL,
  acquirer_reference    VARCHAR(64)  NULL,
  metadata              JSON         NULL,
  livemode              BOOLEAN      NOT NULL,
  expires_at            DATETIME(6)  NOT NULL,
  authorized_at         DATETIME(6)  NULL,
  captured_at           DATETIME(6)  NULL,
  created_at            DATETIME(6)  NOT NULL,
  updated_at            DATETIME(6)  NOT NULL,
  version               INT          NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  KEY idx_pay_merchant_created (merchant_id, created_at),
  KEY idx_pay_merchant_ref (merchant_id, merchant_reference),
  KEY idx_pay_status_updated (status, updated_at),       -- sweepers: stuck/expired payments
  CONSTRAINT chk_pay_amount   CHECK (amount > 0),
  CONSTRAINT chk_pay_captured CHECK (amount_captured <= amount_authorized),
  CONSTRAINT chk_pay_refunded CHECK (amount_refunded <= amount_captured)
) ENGINE=InnoDB;
```
> The `CHECK` constraints (enforced since MySQL 8.0.16) are a **second line of defence**. The domain model enforces the rules first, and the database refuses an impossible state even if a bug slips through.

### 8.3 ER diagram — ledger_db

```mermaid
erDiagram
    ACCOUNTS ||--o{ LEDGER_LINES : "posted to"
    JOURNAL_ENTRIES ||--|{ LEDGER_LINES : "contains (2+)"
    ACCOUNTS ||--|| ACCOUNT_BALANCES : "materialized"

    ACCOUNTS {
        binary16 id PK
        varchar code UK
        varchar owner_type
        binary16 owner_id
        varchar account_type
        char3 currency
        varchar normal_balance
        datetime6 created_at
    }
    JOURNAL_ENTRIES {
        binary16 id PK
        varchar entry_type
        varchar reference_type
        binary16 reference_id
        varchar idempotency_key UK
        binary16 source_event_id
        varchar description
        datetime6 effective_at
        datetime6 created_at
    }
    LEDGER_LINES {
        bigint id PK
        binary16 journal_entry_id FK
        binary16 account_id FK
        varchar direction
        bigint amount
        char3 currency
        datetime6 created_at
    }
    ACCOUNT_BALANCES {
        binary16 account_id PK
        bigint balance
        bigint version
        datetime6 updated_at
    }
```

**Ledger rules**
1. A journal entry has ≥ 2 lines; for each currency **Σ DEBIT = Σ CREDIT**. Validated in the domain before insert and re-verified by a scheduled invariant job (`SUM` grouped by entry, alert if any ≠ 0).
2. `amount > 0` always; direction carries the sign.
3. **Immutable:** the ledger DB user has `GRANT SELECT, INSERT` on `journal_entries`/`ledger_lines`, with **no UPDATE/DELETE**. Mistakes are fixed with **reversal entries**.
4. **Idempotent posting:** `idempotency_key` is deterministic (e.g. `capture:{payment_id}`, `refund:{refund_id}`). A redelivered event hits the unique key and becomes a no-op.
5. Authorization creates **no ledger entry**. It is a hold at the issuer, not a money movement in our books. Money enters our books at **capture**.

**Chart of accounts and postings** (₹1,000 payment, 2% fee):

| Event | Debit | Credit |
|---|---|---|
| Capture ₹1,000 | Acquirer Receivable (asset) ₹1,000 | Merchant Payable (liability) ₹980; Fee Revenue ₹20 |
| Refund ₹400 (fee not returned) | Merchant Payable ₹400 | Acquirer Receivable ₹400 |
| Acquirer settles ₹600 net | Bank Cash (asset) ₹600 | Acquirer Receivable ₹600 |
| Payout to merchant ₹580 | Merchant Payable ₹580 | Bank Cash ₹580 |

**Hot-account problem:** `Acquirer Receivable` and `Fee Revenue` are touched by *every* capture. Locking one balance row per posting serializes all payments through a single row lock. Mitigations: (a) don't maintain running balances for system accounts and compute them from lines (with periodic snapshots); (b) split a hot account into N sub-accounts (`ACQ_RECV#0..15`), choose by `hash(payment_id) % N`, and sum for reporting. We start with (a). This is a favourite interview question.

### 8.4 Other service schemas (summary; full DDL in each phase)

| DB | Tables | Notable constraints / indexes |
|---|---|---|
| merchant_db | `merchants`, `merchant_users`, `api_keys`, `refresh_tokens`, `audit_log`, outbox | `api_keys.key_prefix` UNIQUE; `key_hash CHAR(64)` (HMAC-SHA256 + pepper); `merchant_users (merchant_id, email)` UNIQUE; refresh tokens stored hashed with `family_id` for reuse detection |
| authorization_db | `authorization_attempts`, outbox, inbox | `acquirer_request_id` UNIQUE (our idempotency key **towards** the acquirer); `(status, created_at)` index to find UNKNOWN/PENDING |
| notification_db | `webhook_endpoints`, `webhook_events`, `webhook_deliveries`, inbox | `webhook_deliveries (event_id, endpoint_id)` UNIQUE; `(status, next_attempt_at)` index for the retry scheduler; secrets AES-GCM encrypted |
| recon_db | `recon_runs`, `settlement_records`, `attempt_projection`, `discrepancies`, outbox, inbox | `recon_runs.file_sha256` UNIQUE (the same file is never ingested twice); `settlement_records.acquirer_request_id` index |
| reporting_db | `payment_read_model`, `merchant_stats_15m` (15-minute UTC buckets, days per time zone at query time: Phase 12, P12-3), `event_log` (archive + inbox, append-only) | `(merchant_id, livemode, created_at DESC, payment_id DESC)` for cursor pagination; `(merchant_id, livemode, status, created_at DESC, payment_id DESC)`; status guarded by `aggregate_version` |

---

## 9. Kafka Topic & Event Design

### 9.1 Topics

| Topic | Key | Partitions (portfolio / 10M) | Producer | Consumers (group) | Retention |
|---|---|---|---|---|---|
| `paystream.payment.events.v1` | `payment_id` | 12 / 48 | payment-service | ledger, notification, reporting, reconciliation | 7 d |
| `paystream.authorization.commands.v1` | `payment_id` | 12 / 48 | payment-service (orchestrator) | authorization-service | 3 d |
| `paystream.authorization.replies.v1` | `payment_id` | 12 / 48 | authorization-service | payment-service, reconciliation | 7 d |
| `paystream.ledger.events.v1` | `payment_id` | 6 / 24 | ledger-service | payment-service (saga completion), reporting | 7 d |
| `paystream.reconciliation.events.v1` | `payment_id` | 3 / 12 | reconciliation-service | payment-service | 7 d |
| `paystream.merchant.events.v1` | `merchant_id` | 3 / 12 | merchant-service | api-gateway | 7 d (delete, **not** compacted: Phase 5 §2.7) |
| `<topic>.<group>.retry-{n}` | same | same as source | Spring Kafka retry | same group | 1 d |
| `<topic>.<group>.dlt` | same | same as source | Spring Kafka | ops tooling | 30 d |

**Why refund events go on the payment topic, keyed by `payment_id`.** Kafka only orders messages **within one partition**. The ledger must see `PaymentCaptured` before `RefundSucceeded` for the same payment. If refunds lived on a separate topic, nothing would order them relative to captures. Rule: **events of one aggregate that need relative order share a topic and a key.**

**Broker configuration (production):** RF = 3, `min.insync.replicas = 2`, `unclean.leader.election.enable = false`. Producers: `acks=all`, `enable.idempotence=true` (no duplicates from producer retries within a session), `max.in.flight.requests.per.connection ≤ 5` (ordering preserved with idempotence). Consumers: `enable.auto.commit=false`; commit offsets **after** the DB transaction commits.

### 9.2 Event envelope (every message)

```json
{
  "event_id": "evt_01JF3Z9A6M2K7V9T1B6X5N0C3R",
  "event_type": "payment.captured",
  "event_version": 1,
  "aggregate_type": "payment",
  "aggregate_id": "pay_01JF3Z8Q4M2K7V9T1B6X5N0C3R",
  "aggregate_version": 5,
  "merchant_id": "mer_01JF2A1B2C3D4E5F6G7H8J9K0M",
  "occurred_at": "2026-12-13T10:15:31.402Z",
  "producer": "payment-service",
  "correlation_id": "req_01JF3Z...",
  "causation_id": "evt_01JF3Z99ZZ0K7V9T1B6X5N0C3R",
  "livemode": false,
  "data": {
    "payment_id": "pay_01JF3Z8Q4M2K7V9T1B6X5N0C3R",
    "amount_captured": 125000,
    "currency": "INR",
    "fee": 2500,
    "acquirer_reference": "ACQ-88123991",
    "captured_at": "2026-12-13T10:15:31.398Z"
  }
}
```
- IDs are **public IDs** (`evt_`, `pay_`, `mer_`, `key_`), the same strings merchants and logs use (Phase 5, P5-4). `occurred_at` always has exactly 3 fractional digits, UTC. Full contract: `libs/paystream-event-contracts`.
- `event_id`: the consumer dedupe key (inbox table).
- `aggregate_version`: a monotonically increasing per-payment sequence. Consumers that keep state (reporting, recon) **ignore events with a version ≤ the one they have already applied**. This handles out-of-order delivery across retries and replays.
- `correlation_id` / `causation_id`: reconstruct the full causal chain of a saga.
- W3C `traceparent` travels as a **Kafka header** (copied from the outbox `headers` column), so a trace continues across the async hop.

### 9.3 Event catalogue (v1)

| Topic | Event types |
|---|---|
| payment.events | `payment.created`, `payment.authorization_pending`, `payment.authorized`, `payment.declined`, `payment.outcome_unknown`, `payment.captured`, `payment.capture_failed`, `payment.cancelled`, `payment.expired`, `refund.created`, `refund.succeeded`, `refund.failed`, `refund.outcome_unknown` |
| authorization.commands | `AuthorizePayment`, `CapturePayment`, `VoidAuthorization`, `RefundPayment`, `InquireStatus` |
| authorization.replies | `AuthorizationApproved`, `AuthorizationDeclined`, `AuthorizationOutcomeUnknown`, `CaptureSucceeded`, `CaptureFailed`, `VoidSucceeded`, `RefundSucceeded`, `RefundFailed`, `OperationOutcomeUnknown` |
| ledger.events | `ledger.entry_posted`, `ledger.posting_failed` |
| reconciliation.events | `reconciliation.outcome_resolved`, `reconciliation.discrepancy_detected` |
| merchant.events | `merchant.registered`, `merchant.suspended`, `api_key.created`, `api_key.revoked` |

Commands carry a `command_id`. The authorization-service derives `acquirer_request_id = hash(payment_id, operation, attempt_no)` deterministically, so **a redelivered command maps to the same acquirer request** and the acquirer deduplicates it.

### 9.4 Delivery semantics: what we actually guarantee

| Stage | Guarantee | Why |
|---|---|---|
| DB state change → outbox row | **Atomic** | Same local transaction |
| Outbox → Kafka | **At-least-once** | Relay may crash after send, before marking `published_at` → republish |
| Kafka → consumer | **At-least-once** | Consumer may crash after processing, before offset commit |
| Consumer side effect | **Effectively-once** | Inbox insert + business write in **one DB transaction**; duplicate `event_id` → PK violation → skip |

**Kafka "exactly-once semantics" (transactions) only covers Kafka→Kafka pipelines.** Our side effects land in MySQL and in merchants' HTTP endpoints, which sit outside the Kafka transaction. Idempotent consumers are therefore mandatory. Expect this as an interview question.

### 9.5 Retry, DLQ and ordering

| Consumer | Order-sensitive? | Retry style | After retries are exhausted |
|---|---|---|---|
| payment-service (saga replies) | Yes, per payment | **Blocking** retry in place: 3 tries, 200 ms → 1 s → 5 s backoff | DLT + saga marked `STUCK` + alert |
| ledger-service | Yes (capture before refund) | **Blocking** retry with backoff; precondition failures (refund before capture) are retryable | DLT + alert (P1: money not booked) |
| notification-service | No | **Non-blocking** retry topics (`retry-0..2`) then DB-scheduled long backoff | DLT |
| reporting-service | No (version-guarded upserts) | Non-blocking retry topics | DLT; rebuild by replay if needed |

**Trade-off:** non-blocking retry topics keep a partition flowing, but message N+1 can then overtake message N for the same key. That is fine for webhooks and version-guarded projections, and **not** fine for the ledger. Blocking retries keep order but a poison message stalls its partition, which is why retries are bounded and a DLT exists.

**Replay & recovery:** DLT messages keep original headers plus `x-exception-*` headers. The admin replay endpoint republishes selected DLT records to the original topic. Because every consumer is idempotent, **replay is always safe**. Projections (reporting) can be fully rebuilt by resetting the consumer-group offset to the earliest offset into an empty table, **but only while every event is younger than the topics' 7-day retention**. reporting-service therefore archives every event it applies (`event_log`) and rebuilds from its own archive (Phase 12, P12-2): replay into shadow tables, compare, swap, with consumers held by a lock row only for the tail (12c, phase-12 §14).

**Consumer lag monitoring:** `kafka_consumergroup_lag` (via kafka-exporter) per group/partition; alerts when lag exceeds 30 s of throughput for 5 min. Lag is also the **autoscaling signal** for consumers (KEDA on Kubernetes, or a CloudWatch custom metric on ECS).

---

## 10. Redis Architecture

### 10.1 What Redis is (and is not) here

Redis is a **fast, shared, ephemeral coordination layer**. It is **never the system of record for money**. Everything Redis does is either reconstructible or has a database backstop.

| Use | Key pattern | Structure | TTL | If Redis is down |
|---|---|---|---|---|
| Idempotency lock + fast replay | `idem:{merchantId}:{key}` | Hash: state, fingerprint, resource id, http status | 60 s while IN_PROGRESS, 24 h when COMPLETED | Fall back to the DB-only path (unique constraint); higher latency, still correct |
| Rate limiting | `rl:{merchantId}:{route}` | Token bucket via Lua (2 fields) | ~2× refill window | Fail **open** to an in-process (Caffeine) per-instance limiter |
| API-key cache | `apikey:{prefix}` | Hash: merchant id, key hash, scopes, status | 5 min + explicit invalidation on `api_key.revoked` | Local Caffeine cache (30 s) → merchant-service `/internal/api-keys/verify` |
| Refresh-token denylist | `rt:deny:{jti}` | String | Token lifetime | Deny refresh (fail **closed**) |
| Distributed scheduler lock | `lock:{jobName}` | String (SET NX PX) | Job lease | Jobs fall back to DB `SKIP LOCKED` claiming |

**Deliberately not cached:** payment status. `GET /payments/{id}` is a primary-key lookup costing about 1 ms, and a stale cache would tell a merchant "pending" after it succeeded, which leads to double-shipping or double-charging behaviour on their side. **Cache what is read-heavy and tolerates staleness. Payment state is neither.**

### 10.2 Idempotency algorithm (core of Phase 4)

```
fingerprint = SHA-256(method + path + canonical_json(body))   -- merchant-scoped key

1. r = SET idem:{m}:{k} {state:IN_PROGRESS, fp} NX PX 60000
2. if r == OK:                                   -- we own the key
       BEGIN TX
         INSERT idempotency_records (m, k, fp, IN_PROGRESS)   -- authoritative guard
         ... business writes (payment row, history, outbox) ...
         UPDATE idempotency_records SET status=COMPLETED, response=...
       COMMIT
       on DuplicateKey(idempotency_records): → goto 4 (Redis lost the key; DB won the race)
       SET idem:{m}:{k} {COMPLETED, fp, resource_id, status} PX 86400000
       return response
3. else (key exists in Redis):
       if stored.fp != fp           → 422 IDEMPOTENCY_KEY_REUSED
       if stored.state==IN_PROGRESS → 409 REQUEST_IN_PROGRESS, Retry-After: 1
       if stored.state==COMPLETED   → load response from DB record, return with Idempotency-Replayed: true
4. DB fallback: SELECT record → same three-way decision as step 3
```

**Why both Redis and MySQL?** Redis replication is asynchronous. A failover can lose a just-written key, and two requests could then both "acquire" it. The DB unique constraint on `(merchant_id, idempotency_key)`, **inside the same transaction as the payment insert**, makes double execution impossible no matter what Redis does. Redis absorbs the common case (retries, concurrent duplicates) cheaply and keeps the DB from being the lock manager for every request.

**Crash windows**

| Crash point | Effect | Recovery |
|---|---|---|
| After Redis SET, before DB commit | Redis says IN_PROGRESS, DB has nothing | 60 s lease expires; client retry re-executes cleanly |
| After DB commit, before Redis update | Redis IN_PROGRESS, DB COMPLETED | Retry gets 409 until the lease expires (≤ 60 s), then step 4 replays from the DB. (Optimization: on 409, peek at the DB record) |
| Redis wiped entirely | No fast path | DB unique constraint still guarantees a single execution |

### 10.3 HA and scaling

- **Portfolio:** single Redis 7 container with AOF `everysec`.
- **Production:** ElastiCache (Redis OSS / Valkey) primary + replica across AZs with automatic failover. Cluster mode only when one shard's memory or ops/s is exceeded (far beyond the 1M tier: ~350 MB, a few thousand ops/s).
- **Cluster-mode consideration:** multi-key Lua scripts need all keys in one hash slot, so we use hash tags, e.g. `rl:{merchant123}:payments`.
- **Hot keys:** a giant merchant's rate-limit key can saturate one shard. Mitigations: per-instance local token pre-fetch (lease 50 tokens at a time), or shard the bucket into N sub-keys.

---

## 11. Payment Lifecycle & Saga Workflow

### 11.1 Payment state machine

```mermaid
stateDiagram-v2
    [*] --> CREATED
    CREATED --> AUTHORIZATION_PENDING : confirm
    CREATED --> CANCELLED : cancel
    CREATED --> EXPIRED : not confirmed in 30 min

    AUTHORIZATION_PENDING --> AUTHORIZED : approved
    AUTHORIZATION_PENDING --> DECLINED : declined
    AUTHORIZATION_PENDING --> OUTCOME_UNKNOWN : timeout / 5xx after send
    AUTHORIZATION_PENDING --> FAILED : rejected before send (CB open, validation)

    OUTCOME_UNKNOWN --> AUTHORIZED : inquiry or recon says approved
    OUTCOME_UNKNOWN --> DECLINED : inquiry or recon says declined / not found

    AUTHORIZED --> CAPTURE_PENDING : capture (auto or manual)
    AUTHORIZED --> CANCELLED : void
    AUTHORIZED --> EXPIRED : not captured in 7 days, auto-void

    CAPTURE_PENDING --> CAPTURED : capture succeeded
    CAPTURE_PENDING --> AUTHORIZED : capture failed definitively (retryable by merchant)
    CAPTURE_PENDING --> CAPTURE_UNKNOWN : timeout
    CAPTURE_UNKNOWN --> CAPTURED : resolved
    CAPTURE_UNKNOWN --> AUTHORIZED : resolved as not captured

    CAPTURED --> PARTIALLY_REFUNDED : refund less than captured
    CAPTURED --> REFUNDED : full refund
    PARTIALLY_REFUNDED --> PARTIALLY_REFUNDED : another partial refund
    PARTIALLY_REFUNDED --> REFUNDED : remainder refunded

    DECLINED --> [*]
    FAILED --> [*]
    CANCELLED --> [*]
    EXPIRED --> [*]
    REFUNDED --> [*]
```

The transition table lives in **one class** (`PaymentStateMachine`) as an explicit `Map<State, Set<State>>`. Every transition: checks legality → mutates the aggregate → appends `payment_status_history` → appends an outbox event → bumps `version`, all in one transaction. An illegal transition from a stale or duplicate event is **logged and acknowledged**, never thrown into a retry loop.

**Refund state machine** (separate aggregate): `PENDING → PROCESSING → SUCCEEDED | FAILED | OUTCOME_UNKNOWN → (resolved) SUCCEEDED | FAILED`. Creating a refund **reserves** the amount: `payments.amount_refunded + pending refunds ≤ amount_captured` is checked under the payment's optimistic lock, so two concurrent partial refunds cannot over-refund.

### 11.2 Saga: orchestration, owned by payment-service

```mermaid
flowchart TD
    S([confirm]) --> A["Step 1: AUTHORIZE<br/>cmd → authorization-service"]
    A -->|approved| C{"capture_method<br/>AUTOMATIC?"}
    A -->|declined| D([DECLINED: saga COMPLETED])
    A -->|unknown| U["OUTCOME_UNKNOWN<br/>InquireStatus with backoff,<br/>then reconciliation"]
    U -->|approved| C
    U -->|declined / not found| D
    C -->|yes| CAP["Step 2: CAPTURE<br/>cmd → authorization-service"]
    C -->|no| W(["AUTHORIZED: wait for merchant<br/>capture or 7-day expiry"])
    W --> CAP
    CAP -->|succeeded| L["Step 3: LEDGER<br/>ledger consumes payment.captured"]
    CAP -->|failed definitively| COMP["Compensation: VOID<br/>cmd VoidAuthorization"]
    COMP --> X([CANCELLED / capture_failed])
    L -->|ledger.entry_posted| N([Saga COMPLETED<br/>webhooks fan out independently])
    L -->|deadline exceeded| STUCK(["STUCK: alert, retry posting,<br/>never reverse a real capture"])
```

**Saga persistence:** `saga_instances(current_step, status, step_attempt, step_deadline_at, context)`. Each reply is handled in one transaction: inbox insert → load saga + payment (optimistic lock) → validate that the reply matches `current_step` and the `command_id` → transition → write the next command to the outbox.

**Pivot transaction concept.** Capture is the saga's **pivot**. Before it, failures are compensated (void the authorization). After it, money has really moved, so later steps (ledger, notification) are **retriable steps that must eventually succeed**. You never "un-capture" because your own ledger hiccupped. Confusing compensation with retry is a classic design error.

**Timeouts & recovery:** a `SagaTimeoutSweeper` runs every 5 s and claims sagas with `step_deadline_at < now()` via `SELECT ... FOR UPDATE SKIP LOCKED LIMIT 100`, so multiple instances never double-claim. It then:
1. re-sends the same command (same `command_id`, so the acquirer dedupes) with exponential backoff, up to N attempts;
2. for AUTHORIZE/CAPTURE, then switches to `InquireStatus`;
3. after the inquiry budget is spent, sets `OUTCOME_UNKNOWN`/`STUCK` and hands off to reconciliation plus an alert.

**Duplicate & out-of-order replies:** inbox dedupe by `event_id`; replies whose `command_id` ≠ the saga's current command are stale and get acknowledged and ignored; terminal states absorb late replies. A late `AuthorizationApproved` after we marked `DECLINED` (because the inquiry said "not found") is a **real discrepancy**: it raises a reconciliation item and triggers an automatic void, so the payer's hold is released.

### 11.3 Why orchestration, not choreography

With choreography (each service reacting to others' events), the payment lifecycle would be implicit and spread across four services, and timeouts would have no single owner. The payment lifecycle has a natural owner (the payment aggregate) and needs explicit timeouts and compensation, so **orchestration** fits. Fan-out side effects that don't affect the payment's outcome (webhooks, reporting) stay **choreographed**: they subscribe to events.

---

## 12. Critical Sequence Diagrams

Six critical flows are drawn here. All ten scenarios from the brief get full diagrams plus a "what/who/data/events/detection/recovery/no-duplicates" analysis in `docs/flows/` during Phases 6–11. The remaining four are summarized in §12.7.

### 12.1 Successful payment (auto-capture)

```mermaid
sequenceDiagram
    autonumber
    participant M as Merchant backend
    participant GW as api-gateway
    participant P as payment-service
    participant R as Redis
    participant PDB as payment_db
    participant K as Kafka
    participant A as authorization-service
    participant X as Acquirer
    participant L as ledger-service
    participant N as notification-service

    M->>GW: POST /v1/payments (Idempotency-Key, confirm=true)
    GW->>GW: verify API key (Redis cache), rate limit
    GW->>P: forward with X-Merchant-Id, traceparent
    P->>R: SET idem key NX PX 60000
    R-->>P: OK
    P->>PDB: TX insert idempotency_record, payment AUTHORIZATION_PENDING, saga AUTHORIZE, outbox AuthorizePayment + payment.created
    P->>R: mark idem COMPLETED
    P-->>M: 202 status AUTHORIZATION_PENDING
    Note over P,K: outbox relay polls and publishes, then sets published_at
    K->>A: AuthorizePayment (key payment_id)
    A->>A: TX inbox + attempt PENDING with acquirer_request_id
    A->>X: POST /authorize (Idempotency acquirer_request_id, timeout 2s)
    X-->>A: APPROVED auth_code
    A->>A: TX attempt SUCCEEDED + outbox AuthorizationApproved
    K->>P: AuthorizationApproved
    P->>PDB: TX AUTHORIZED, saga CAPTURE, outbox payment.authorized + CapturePayment
    K->>A: CapturePayment
    A->>X: POST /capture
    X-->>A: CAPTURED
    A->>A: TX + outbox CaptureSucceeded
    K->>P: CaptureSucceeded
    P->>PDB: TX CAPTURED, saga LEDGER, outbox payment.captured
    par ledger
        K->>L: payment.captured
        L->>L: TX inbox + journal entry (Dr AcqRecv, Cr MerchPayable, Cr Fee) + outbox
        L-->>K: ledger.entry_posted
        K->>P: ledger.entry_posted, saga COMPLETED
    and webhooks
        K->>N: payment.captured
        N->>N: TX inbox + webhook_event + delivery PENDING
        N->>M: POST webhook (Paystream-Signature)
        M-->>N: 200
    end
```

### 12.2 Duplicate / concurrent identical requests

```mermaid
sequenceDiagram
    autonumber
    participant M as Merchant
    participant P1 as payment-service #1
    participant P2 as payment-service #2
    participant R as Redis
    participant DB as payment_db

    par same key, same body, ~same instant
        M->>P1: POST /v1/payments (Key K1, body B)
    and
        M->>P2: POST /v1/payments (Key K1, body B)
    end
    P1->>R: SET idem:m:K1 NX
    R-->>P1: OK (owner)
    P2->>R: SET idem:m:K1 NX
    R-->>P2: nil (exists, IN_PROGRESS, fp matches)
    P2-->>M: 409 REQUEST_IN_PROGRESS, Retry-After 1
    P1->>DB: TX insert idempotency_record + payment + outbox
    P1->>R: COMPLETED + resource id
    P1-->>M: 201 pay_X
    M->>P2: retry POST (Key K1, body B)
    P2->>R: GET idem:m:K1
    R-->>P2: COMPLETED, pay_X
    P2->>DB: load stored response
    P2-->>M: 201 pay_X with Idempotency-Replayed true
    M->>P1: POST (Key K1, DIFFERENT body)
    P1-->>M: 422 IDEMPOTENCY_KEY_REUSED
```

### 12.3 Crash after DB commit, plus Kafka unavailable (the outbox's reason to exist)

```mermaid
sequenceDiagram
    autonumber
    participant P as payment-service
    participant DB as payment_db
    participant OR as Outbox relay
    participant K as Kafka

    P->>DB: TX payment CAPTURED + outbox payment.captured (atomic)
    DB-->>P: commit OK
    Note over P: process crashes here. With direct publish the event would be lost forever
    Note over OR: relay on a surviving instance (or after restart)
    OR->>DB: SELECT unpublished ORDER BY id LIMIT 200 (no lock, leader only, Phase 6 P6-1/P6-3)
    OR->>K: send batch (acks=all, idempotent producer)
    K--xOR: broker unavailable
    Note over OR: backoff with jitter, rows stay unpublished, metric outbox_oldest_age_seconds grows, alert at 60s
    OR->>K: retry send
    K-->>OR: ack
    OR->>DB: UPDATE published_at = now()
    Note over OR,K: crash between ack and UPDATE causes a republish, so consumers dedupe by event_id
```
APIs that only need DB writes (create, confirm) **keep accepting traffic while Kafka is down**. Payments stall in `AUTHORIZATION_PENDING` (degraded, not broken). If outbox lag exceeds a threshold (e.g. 5 min), the gateway **sheds new confirms** with `503` rather than accept work it cannot progress. That is backpressure at the edge.

### 12.4 Acquirer timeout → unknown outcome → resolution

```mermaid
sequenceDiagram
    autonumber
    participant K as Kafka
    participant A as authorization-service
    participant X as Acquirer
    participant P as payment-service
    participant RC as reconciliation-service

    K->>A: AuthorizePayment (cmd c1)
    A->>A: attempt PENDING, acquirer_request_id = rq1
    A->>X: POST /authorize rq1 (timeout 2s)
    Note over X: acquirer approves but the response is lost or slow
    X--xA: timeout
    A->>A: attempt UNKNOWN (NOT declined, NOT retried with a new id)
    A-->>K: AuthorizationOutcomeUnknown
    K->>P: OutcomeUnknown, payment OUTCOME_UNKNOWN, saga INQUIRE, webhook payment.outcome_unknown
    loop backoff 2s, 10s, 60s, 5m
        P-->>K: InquireStatus rq1
        K->>A: InquireStatus
        A->>X: GET /status/rq1
        alt acquirer answers
            X-->>A: APPROVED
            A-->>K: AuthorizationApproved (via inquiry)
            K->>P: continue saga to CAPTURE
        else still unreachable
            X--xA: timeout or CB open
        end
    end
    Note over P,RC: inquiry budget exhausted, payment stays OUTCOME_UNKNOWN, alert raised
    RC->>RC: next settlement file contains rq1 APPROVED
    RC-->>K: reconciliation.outcome_resolved APPROVED
    K->>P: resolve to AUTHORIZED, then capture or auto-void per policy
```
**Never** retry an authorization after a timeout with a **new** request ID. That is how real systems double-charge. Retries reuse `rq1`, and a status inquiry precedes any new attempt.

### 12.5 Refund (partial)

```mermaid
sequenceDiagram
    autonumber
    participant M as Merchant
    participant P as payment-service
    participant DB as payment_db
    participant K as Kafka
    participant A as authorization-service
    participant X as Acquirer
    participant L as ledger-service

    M->>P: POST /v1/payments/pay_X/refunds amount 40000 (Idempotency-Key)
    P->>DB: TX load payment (version v) and check captured - refunded - pending >= 40000
    P->>DB: insert refund PENDING, update payment pending_refund (version v+1), outbox RefundPayment + refund.created
    Note over P,DB: concurrent refund loses the optimistic lock and re-validates, so no over-refund
    P-->>M: 202 refund re_Y PENDING
    K->>A: RefundPayment
    A->>X: POST /refund (rq = hash(refund_id))
    X-->>A: REFUNDED
    A-->>K: RefundSucceeded
    K->>P: TX refund SUCCEEDED, payment PARTIALLY_REFUNDED, outbox refund.succeeded
    K->>L: refund.succeeded, then journal Dr MerchantPayable / Cr AcquirerReceivable, key refund:re_Y
```

### 12.6 Webhook delivery failure and retry

```mermaid
sequenceDiagram
    autonumber
    participant K as Kafka
    participant N as notification-service
    participant NDB as notification_db
    participant S as Retry scheduler
    participant M as Merchant endpoint

    K->>N: payment.captured (event evt_1)
    N->>NDB: TX inbox + webhook_event + delivery(evt_1, endpoint) PENDING, next_attempt now
    S->>NDB: claim due deliveries FOR UPDATE SKIP LOCKED
    S->>M: POST body, Paystream-Signature t=...,v1=..., Paystream-Event-Id evt_1 (timeout 10s)
    M-->>S: 503
    S->>NDB: attempt 1 failed, next = now + table[n] ± 10% jitter
    Note over S,M: retry table 30s, 2m, 10m, 30m, 1h, 3h, 6h, 12h, 24h, 24h (11 attempts, about 71h)
    S->>M: POST (attempt 2, same event id, fresh timestamp and signature)
    M-->>S: 200
    S->>NDB: SUCCEEDED
    Note over M: merchant dedupes by Paystream-Event-Id and rejects timestamps older than 5 min
```
*(Corrected in Phase 10, P10-6: the first version listed 30s, 1m, 2m, 5m, 15m, 1h, 3h, 6h, 12h, 24h as "about 72 h", which sums to 46 h, next to a 30s × 2^n formula that gives different values.)* After the final attempt the delivery is `DEAD` (the DB status is the DLQ for webhooks) and is visible in the delivery log with manual redelivery. An endpoint failing continuously for 72 h is **auto-disabled**, with an email/notice in a real system. Per-endpoint circuit breaking keeps one dead endpoint from consuming the worker pool (bulkhead per endpoint host).

### 12.7 Remaining scenarios (summarized; full diagrams in Phase 6–11 docs)

| Scenario | What happens | Detection | Recovery | No-duplicate guarantee |
|---|---|---|---|---|
| **Authorization declined** | Acquirer returns DECLINED → `AuthorizationDeclined` → payment `DECLINED` with `failure_code`; webhook `payment.declined`; no ledger entry | Normal flow | n/a (terminal) | Terminal state absorbs duplicates |
| **Ledger posting failure** | `payment.captured` consumer fails (DB down / bug) → blocking retries → DLT; saga `STUCK` at LEDGER after deadline | DLT size alert, saga STUCK alert, invariant: captured payments without a journal entry (recon) | Fix, then replay DLT; posting is idempotent by `capture:{payment_id}` | Unique `idempotency_key` on journal_entries |
| **Kafka unavailable** | See §12.3: outbox buffers, APIs degrade, sweeper does not compensate missing replies while the relay is backlogged | Outbox age, producer errors, broker health | Relay drains on recovery | Inbox dedupe at every consumer |
| **Reconciliation of uncertain transactions** | Daily file ingestion (checksum-deduped) → match by `acquirer_request_id` → resolve UNKNOWN, flag mismatches | Discrepancy count > 0 alert | Auto-resolve UNKNOWN; amount/status mismatches go to a manual queue; corrections via reversal entries | Resolution event is idempotent; payment transitions guarded by the state machine |

---

## 13. Scalability Strategy

### 13.1 Application layer

| Technique | Paystream implementation |
|---|---|
| Stateless services | No HTTP session; auth state in JWT/API key + Redis; any instance serves any request |
| Horizontal scaling | Replicas behind ALB (HTTP services); Kafka consumer instances ≤ partition count |
| Load balancing | ALB round-robin / least-outstanding-requests; gateway → services via service discovery (Compose DNS / ECS Service Connect / K8s Services) |
| Auto-scaling signals | HTTP services: CPU 60% + p95 latency. **Consumers: consumer lag**, not CPU (an I/O-bound webhook worker can be idle on CPU and still way behind) |
| Connection management | HikariCP pool **small and fixed** (≈10 per instance). Total `instances × pool ≤ max_connections × 0.8`. Rule of thumb: `connections ≈ (db_cores × 2) + effective_spindles`. More connections than DB cores adds contention, not throughput |
| Threads | Java 21 **virtual threads** for blocking I/O (acquirer calls, webhook POSTs), **bounded by semaphores/bulkheads**. Virtual threads remove thread cost, not downstream limits |

### 13.2 Database layer

| Concern | Strategy |
|---|---|
| Indexing | Every query path has a matching composite index (§8). `EXPLAIN ANALYZE` checked in Phase 12/15; slow query log at 100 ms |
| Query optimization | No `SELECT *` on wide rows in hot paths; keyset (cursor) pagination; no N+1 (JPA fetch plans checked by Hibernate statistics in tests) |
| Read replicas | Reporting/dashboard reads, **never** for read-after-write paths (`GET /payments/{id}` stays on the primary: replica lag would show stale status) |
| Write scaling, step 1 | Separate physical instance per service DB (payment and ledger first) |
| Write scaling, step 2 | Vertical scaling + io2 storage + group commit tuning; batch outbox deletes |
| Partitioning | MySQL RANGE partitioning by month on `payment_status_history`, `webhook_deliveries`, `outbox_events` (drop a partition instead of `DELETE` → no purge lag) |
| Sharding (10M+, only if measured) | Shard key **`merchant_id`** (all of a merchant's payments together, so merchant queries stay single-shard). Directory-based mapping (`merchant → shard`) rather than pure hash modulo, so big merchants can be moved. Vitess or app-level routing. Ledger shards by account owner, and system accounts become sub-accounts (§8.3) |
| Hotspots | One huge merchant = hot shard → dedicated shard for top merchants. Hot rows (system accounts) → sub-accounts. Hot index tail → UUIDv7 is fine, since one tail page per index is handled by InnoDB |
| Archival | Nightly job exports > 180-day payments/webhooks to S3 Parquet (queryable via Athena), then drops partitions. Ledger kept online longer, archived per regulation |

### 13.3 Kafka layer

| Concern | Strategy |
|---|---|
| Partition count | §4.4: 12 now, 48 at 10M; over-provisioned because adding partitions breaks key affinity |
| Consumer parallelism | Instances × `concurrency` ≤ partitions. Within a partition, ordering forces serial processing. For more throughput per partition, use a key-ordered parallel consumer (e.g. Confluent Parallel Consumer), only if measured |
| Rebalancing | Cooperative sticky assignor (`CooperativeStickyAssignor`) to avoid stop-the-world rebalances; static membership (`group.instance.id`) to avoid rebalances on rolling restarts |
| Throughput bottleneck | Almost always the consumer's DB transaction. Batch listener + multi-row inserts for projections; keep the per-message transaction small for saga/ledger |
| Backpressure | Kafka *is* the buffer: producers don't block on slow consumers. Consumers use `max.poll.records` sized to process within `max.poll.interval.ms`. Edge sheds load if lag/outbox age exceeds the SLO |

### 13.4 Redis layer

Cache-aside for API keys with event-driven invalidation (`api_key.revoked` → `DEL`) **plus** a short TTL as a safety net (in case an invalidation event is missed). Persistence AOF everysec (portfolio) / replica + snapshots (prod). Cluster only past single-node limits. Hot keys handled via local token leasing (§10.3).

### 13.5 API layer

| Mechanism | Design |
|---|---|
| Rate limiting | Token bucket per merchant per route class at the gateway (Redis Lua). Defaults: 100 req/s sustained, burst 200 for payment writes; separate, higher limit for reads |
| Quotas | Daily request/amount quotas per merchant plan (stored in merchant-service, enforced at gateway) |
| Burst handling | Token-bucket burst capacity + Kafka buffering behind `202` responses |
| Abusive clients | Per-IP limits on public endpoints (signup/login), login lockout with exponential delay, body size limits, request timeouts, fail2ban-style blocking at Nginx/WAF (AWS WAF in prod) |
| Load shedding | Priority: shed `GET /payments` list and reports before payment writes. `503 + Retry-After` instead of queueing until timeout |

### 13.6 What becomes the bottleneck, and when

| Order | Bottleneck | Symptom | Fix |
|---|---|---|---|
| 1 | MySQL commit latency on payment_db | p99 write latency rises, Hikari wait time > 0 | Smaller transactions, batch outbox, faster disk, separate instance |
| 2 | Outbox relay throughput | `outbox_oldest_age` grows | Batch sends, multiple relay threads partitioned by `id % N`, or Debezium CDC |
| 3 | Webhook I/O to slow endpoints | Notification lag grows | Separate worker pool per endpoint host, more workers, shorter timeouts |
| 4 | Hot ledger rows | Lock waits on `account_balances` | No running balance for system accounts, sub-accounts |
| 5 | Single huge merchant | One partition/shard hot | Rate limit, dedicated capacity, directory sharding |
| 6 | Gateway CPU (TLS, JSON) | CPU-bound gateway | Scale gateway horizontally; TLS at ALB |

---

## 14. Failure-Handling Strategy

### 14.1 Resilience4j policy matrix

| Call | Timeout | Retry | Circuit breaker | Bulkhead | Fallback |
|---|---|---|---|---|---|
| authorization → acquirer `/authorize`, `/capture`, `/void`, `/refund` | 2 s | **No blind retry** on timeout (→ UNKNOWN). Retry only on *connect* failures (request provably not sent), max 1, jittered 50–150 ms (Phase 11, P11-6) | `acquirer-operations`: 50% failure or 80% slow (≥ 1.5 s) / 20 calls window (min 10), open 30 s, half-open 5 probes | The consumer's 4 threads are the bulkhead (Phase 11, P11-5) | Reply `FAILED: acquirer_unreachable` if CB open **before** send; after the pivot payment-service retries it (P11-4) |
| acquirer `/status` | 2 s | **None in the call**: the saga's scheduled inquiries are the retry (Phase 11, P11-6) | `acquirer-status`, its own (Phase 11, P11-2), same rules | 2 of the 4 consumer threads (Phase 11, P11-5) | Keep UNKNOWN, reschedule |
| gateway → merchant-service key verify | 300 ms | 1 | Yes | 20 | Cached key data (Caffeine) |
| notification → merchant webhook | 10 s (connect 3 s) | DB-scheduled (§12.6) | Per endpoint host | Per-host semaphore 5 | Reschedule |
| any service → MySQL | Hikari `connectionTimeout` 1 s, query timeout 5 s | No (the caller retries the whole use case on transient deadlock, max 3) | — | Pool size is the bulkhead | `503` |

### 14.2 Retry-storm prevention

1. **Retry budgets:** retries ≤ 10% of requests per client (token bucket for retries).
2. **Exponential backoff + full jitter** everywhere (`sleep = random(0, base × 2^n)`).
3. Retry at **one layer only**: the gateway doesn't retry what services retry.
4. Circuit breakers fail fast so callers stop queueing.
5. Clients are told `Retry-After`.

### 14.3 Graceful degradation ladder

| Condition | Degraded behaviour |
|---|---|
| Redis down | Idempotency via DB only; local rate limiting; key verification via service + local cache |
| Kafka down | Writes accepted, lifecycle stalls, edge sheds confirms after outbox age > 5 min |
| Acquirer down | CB open → fast `FAILED: acquirer_unreachable` for authorizations; merchants can retry later with a new key. Captures and refunds are tried again by payment-service with a new request id, not failed (Phase 11, P11-4) |
| Reporting down | History endpoint `503`; payments unaffected |
| Notification down | Events wait in Kafka (7-day retention); nothing lost |
| Ledger down | Captures continue; ledger lag grows; P1 alert if lag > 15 min |

### 14.4 Disaster recovery

| Tier | Portfolio | Production design |
|---|---|---|
| DB backups | Nightly `mysqldump`/snapshot to S3 + binlog retention; **restore drill documented and actually performed once** | RDS automated backups + PITR (35 d), Multi-AZ, cross-region snapshot copy / read replica |
| Kafka | Single VM: data on EBS snapshot; events are reproducible from outbox history within the window | MSK multi-AZ RF=3; MirrorMaker 2 to DR region |
| Region loss | Out of scope (documented) | Warm standby in a second region; RPO ≤ 5 min, RTO ≤ 1 h; DNS failover. Active-active for payments is rarely worth the ledger-consistency cost, so state why |

---

## 15. Security Architecture

### 15.1 Trust boundaries

```mermaid
flowchart LR
    subgraph INTERNET["Untrusted: internet"]
        C["Merchant servers<br/>dashboards"]
        WHE["Merchant webhook endpoints"]
    end
    subgraph DMZ["Public subnet"]
        ALB["ALB + WAF<br/>TLS 1.2+ (ACM cert)"]
    end
    subgraph APP["Private subnet: app"]
        GW["api-gateway<br/>authN, rate limit"]
        SVCS["services<br/>trust X-Merchant-Id only from gateway"]
    end
    subgraph DATA["Private subnet: data"]
        DB[("MySQL<br/>encrypted at rest")]
        RED[("Redis<br/>AUTH + TLS")]
        KAF[("Kafka<br/>SASL/TLS in prod")]
    end
    subgraph SEC["Secrets"]
        SM["Secrets Manager / SSM<br/>KMS-encrypted"]
    end
    C -->|HTTPS| ALB --> GW --> SVCS
    SVCS --> DB
    SVCS --> RED
    SVCS --> KAF
    SVCS -.->|startup| SM
    SVCS -->|"HTTPS, signed, SSRF-guarded"| WHE
```

### 15.2 Controls

| Control | Design |
|---|---|
| **Merchant authentication** | API keys `ps_{mode}_{prefix}_{secret}` with a 256-bit random secret. Stored as `HMAC-SHA256(pepper, secret)`, pepper in Secrets Manager. Lookup by prefix, **constant-time** compare. *Why not BCrypt for API keys?* High-entropy secrets can't be brute-forced, and BCrypt (~100 ms by design) on every API call would cost us more than an attacker. BCrypt/Argon2id **is** used for human passwords (low entropy) |
| **Key rotation** | Rotate → new key ACTIVE, old key `ROTATING` with `expires_at = now + 24h` → both valid during grace → auto-revoked. Revocation publishes `api_key.revoked` → gateway cache `DEL` (≤ seconds) |
| **Dashboard auth** | JWT (RS256, 15 min) + rotating refresh tokens with reuse detection (a reused refresh token revokes the whole family). Keys published via JWKS; rotation supported |
| **RBAC** | Roles: OWNER, ADMIN, DEVELOPER (keys, webhooks), VIEWER (read-only), PLATFORM_ADMIN (internal ops). Enforced with Spring Security `@PreAuthorize` at the service layer, not just the gateway (defence in depth) |
| **Tenant isolation** | Every query is scoped by `merchant_id` from the authenticated principal, **never from the request body**. Cross-tenant access returns 404. Integration tests try to read another merchant's payment |
| **Gateway → service trust** | Gateway strips any incoming `X-Merchant-Id` and sets its own. Services accept it only from the gateway: private network + a shared HMAC-signed internal header (portfolio) / mTLS (prod) |
| **TLS** | ALB terminates TLS (ACM). Internal TLS for Redis/Kafka/MySQL in the managed-services deployment |
| **Secrets** | Never in Git or images. Local: `.env` (git-ignored) + Docker secrets. AWS: Secrets Manager (DB passwords with rotation) / SSM Parameter Store SecureString (cheaper for static config), injected at task start. `gitleaks` in CI |
| **Input validation** | Bean Validation on DTOs, `FAIL_ON_UNKNOWN_PROPERTIES`, size limits, currency/amount allow-lists, URL validation for webhooks |
| **SQL injection** | JPA/JDBC parameter binding only; no string-concatenated SQL; native queries reviewed; DB users with least privilege (ledger: no UPDATE/DELETE) |
| **Request signing (optional, high-value merchants)** | `Paystream-Request-Signature: t=<ts>,v1=HMAC(signing_secret, t + "." + method + path + body)`, 5 min skew, nonce cache in Redis to block replays |
| **Webhook signatures** | `Paystream-Signature: t=1734084931,v1=<hex HMAC-SHA256(endpoint_secret, t + "." + raw_body)>`. Merchants verify with constant-time compare, reject `|now − t| > 300 s` (replay protection), dedupe by `Paystream-Event-Id`. During secret rotation both `v1` signatures are sent |
| **SSRF protection** | Webhook URLs must be HTTPS, must not resolve to private/link-local/metadata IPs (169.254.169.254), checked at registration **and** at send time (DNS rebinding), no redirects followed |
| **Sensitive-data masking** | Logback masking converter for tokens, keys, emails, auth headers; never log request bodies on payment endpoints at INFO; `card_last4` only |
| **Audit logging** | Append-only `audit_log` for security-relevant actions (login, key create/rotate/revoke, webhook changes, admin resolutions, DLQ replays): who, what, when, from where, before/after |
| **Dependency security** | Dependabot, OWASP dependency-check / Trivy image scanning in CI, distroless/temurin-jre base images, non-root containers |

### 15.3 PCI DSS implications (documented boundary)

Paystream **never sees a PAN or CVV**. Instruments are simulated tokens. In a real integration:

- A **hosted payment page / iframe / SDK** from a PCI DSS Level 1 vault collects card data in the browser and returns a token. The merchant qualifies for **SAQ A**, and our servers stay **out of the cardholder data environment (CDE)**.
- If Paystream itself stored PANs, the whole environment handling them would be in **PCI scope**: network segmentation, HSM-backed key management, quarterly ASV scans, annual QSA audit, strict access logging, and 3-D Secure / network tokenization. That is a different, much more expensive system. **Tokenization is the architectural decision that keeps scope small.**
- India-specific: RBI's card-on-file tokenization rules prohibit merchants and gateways from storing card numbers, which further supports a token-only design.

---

## 16. Observability

| Pillar | Tooling | Key content |
|---|---|---|
| Metrics | Micrometer → Prometheus → Grafana | RED per endpoint; JVM, Hikari (`active`, `pending`), Kafka client; **business metrics** below |
| Traces | OpenTelemetry Java agent → OTel Collector → Grafana Tempo (or Jaeger) | Spans across gateway → service → MySQL/Redis, **and across Kafka** via `traceparent` stored in outbox headers |
| Logs | JSON (logstash-logback-encoder) with `trace_id`, `span_id`, `merchant_id`, `payment_id` → Loki (portfolio) / CloudWatch (AWS) | Correlated with traces in Grafana |
| Dashboards | Provisioned as code under `observability/grafana/` | Platform overview, payment funnel, saga health, Kafka lag, webhooks, ledger invariants, load-test |

**Business / correctness metrics (more valuable than CPU graphs)**

| Metric | Alert |
|---|---|
| `paystream_payment_transitions_total{from,to}` | Decline rate > 30% for 10 min |
| `paystream_saga_stuck` | > 0 for 5 min |
| `paystream_outbox_unpublished`, `paystream_outbox_oldest_age_seconds` | Age > 60 s |
| `kafka_consumergroup_lag` | > threshold for 5 min |
| `paystream_payments_outcome_unknown` | > 0 for 30 min |
| `paystream_ledger_unbalanced_entries` | **> 0 → page immediately** |
| `paystream_captured_without_ledger_entry` | > 0 for 15 min |
| `paystream_webhook_delivery_success_ratio` | < 95% |
| `resilience4j_circuitbreaker_state{name="acquirer"}` | OPEN |
| `paystream_idempotency_replays_total` | Informational (shows merchant retry behaviour) |

**SLOs (initial):** 99.9% of `POST /v1/payments` succeed (non-5xx) per 30 days; 99% of payments reach a terminal or UNKNOWN state within 10 s; error-budget burn-rate alerts (fast 1 h / slow 6 h windows).

---

## 17. Cloud Deployment Architecture

### 17.1 Approaches compared

| | **A. Docker Compose on EC2** | **B. ECS Fargate + managed services** | **C. EKS (Kubernetes)** |
|---|---|---|---|
| Effort | Low | Medium (Terraform for VPC/ALB/ECS/RDS) | High |
| Monthly cost (portfolio) | Lowest | ~10–30× A | Highest (control plane alone ≈ $73) |
| HA | None (single VM) | Multi-AZ tasks, RDS Multi-AZ | Multi-AZ |
| Scaling | Manual (`--scale`) | Service auto scaling | HPA/KEDA on lag |
| Ops burden | You patch everything | Low | Highest |
| Interview signal | "Pragmatic" | "Knows AWS-native production" | "Knows K8s", but ask yourself whether it was justified |
| Best for | Portfolio demo + load tests | Production at the 1M tier | Many teams/services, platform team exists |

**Recommendation**
1. **Development:** Docker Compose on your laptop (with a "lite" profile).
2. **Portfolio deployment:** **Approach A** (one Graviton EC2 instance running Compose, provisioned by **Terraform**, **started only for demos/load tests**) + a domain with HTTPS. Cheap, reproducible, honest.
3. **Production-scale design (documented, optionally deployed briefly):** **Approach B**. Terraform modules written so B can be stood up for a day, screenshotted, benchmarked and destroyed.
4. **Kubernetes:** Helm charts/manifests tested on a **local k3d/kind cluster** (free). Shows K8s competence without paying for EKS. Kubernetes is justified only with many services and teams, a need for KEDA lag-based autoscaling, or multi-tenant platforms. **At our scale ECS is the better production answer**, and saying so is a senior signal.

### 17.2 Portfolio deployment (Approach A)

```mermaid
flowchart TB
    U["Internet"] --> R53["Route 53 / DNS<br/>api.paystream.yourdomain"]
    R53 --> EIP["Elastic IP"]
    subgraph VPC["VPC ap-south-1, single public subnet"]
        subgraph EC2["EC2 t4g.xlarge, Graviton, Docker Compose"]
            NGX["Nginx<br/>TLS via Let's Encrypt"]
            GWc["api-gateway"]
            SV["8 Spring Boot services<br/>+ acquirer-simulator"]
            MY[("MySQL 8")]
            RE[("Redis 7")]
            KA[("Kafka KRaft")]
            OBS["Prometheus, Grafana,<br/>Loki, Tempo"]
        end
    end
    EIP --> NGX --> GWc --> SV
    SV --> MY
    SV --> RE
    SV --> KA
    SG["Security group: 443 open,<br/>22 closed (SSM Session Manager)"] -.- EC2
    EC2 -.->|nightly backup| S3[("S3 backups")]
    GHA["GitHub Actions"] -->|"build, test, push images"| ECR[("ECR")]
    GHA -->|"deploy via SSM Run Command:<br/>compose pull + up"| EC2
    ECR --> EC2
```

### 17.3 Production-scale deployment (Approach B)

```mermaid
flowchart TB
    U["Internet"] --> WAF["AWS WAF"] --> ALB["ALB, multi-AZ, ACM TLS"]
    subgraph VPC["VPC, 2–3 AZs"]
        subgraph PUB["Public subnets"]
            ALB
            NAT["NAT gateway"]
        end
        subgraph PRIVAPP["Private app subnets"]
            ECS["ECS Fargate services<br/>gateway, merchant, payment, authorization,<br/>ledger, notification, recon, reporting"]
        end
        subgraph PRIVDATA["Private data subnets"]
            RDS[("RDS MySQL 8 Multi-AZ<br/>+ read replica")]
            EC[("ElastiCache Redis<br/>primary + replica")]
            MSK[("Amazon MSK<br/>3 brokers, 3 AZs")]
        end
    end
    ALB --> ECS
    ECS --> RDS
    ECS --> EC
    ECS --> MSK
    ECS --> NAT --> EXT["Acquirer / merchant webhooks"]
    ECS -.-> SM["Secrets Manager + KMS"]
    ECS -.-> CW["CloudWatch / AMP / AMG<br/>or self-hosted Grafana stack"]
```

### 17.5 Free-tier deployment plan (decision: deploy on the AWS Free plan)

Facts (AWS docs, checked 2026-12-13; re-verify before Phase 17): new accounts get **$100 in credits at sign-up, plus up to $100 more** for completing onboarding activities. The **Free plan lasts 6 months or until the credits run out**, whichever comes first. For accounts created on or after 2025-07-15, free-tier-eligible EC2 types include `t3/t4g.micro`, `t3/t4g.small`, `c7i-flex.large` and **`m7i-flex.large` (2 vCPU, 8 GB)**. Usage is paid from the credits; it is not unlimited.

**Implications for Paystream**

| Constraint | Consequence |
|---|---|
| 8 GB RAM maximum on the eligible types | Deploy the **lite** profile: 1 Kafka broker, JVM heaps ~256 MB per service, Prometheus + Grafana but no Loki/Tempo. Budget: infra ~3 GB + 8 services ~3 GB + OS ~1 GB |
| Credits are finite and the plan ends at 6 months | **Don't create the AWS account until Phase 16** so the 6-month window covers deployment, load testing and demos. Stop the instance when you're not demoing |
| Managed RDS/ElastiCache/MSK/ALB/NAT burn credits fast | Approach A only (Compose on one EC2). The managed design (Approach B) stays documented, deployed briefly or not at all |
| Public IPv4 and EBS also consume credits | One Elastic IP, a 30 GB gp3 volume, nightly backups to S3 with lifecycle expiry |
| A custom domain costs money | Use a free DNS name (e.g. a DuckDNS subdomain, or an `sslip.io` hostname derived from the IP) with a free Let's Encrypt certificate. A paid domain stays optional |
| Load tests above ~1k VUs won't fit | Larger cloud runs are optional, and each needs an explicit budget decision. Free-tier results get labelled as such |

Mandatory day-one guardrails: an AWS Budgets alert at $5/$20/$50, MFA on the root user, an IAM user/role for daily work, and no long-lived access keys in GitHub (use GitHub OIDC → IAM role).

### 17.4 CI/CD, migrations, health and rollback

| Concern | Design |
|---|---|
| CI (every PR) | `mvn verify` per changed module: unit tests, Testcontainers integration tests (MySQL, Kafka, Redis), contract tests for events, Spotless/Checkstyle, OWASP/Trivy scan, gitleaks |
| CD (main) | Build multi-arch images (amd64 + arm64) with Buildx → push to ECR tagged with the git SHA → deploy (A: SSM Run Command `docker compose pull && up -d`; B: ECS rolling/blue-green via CodeDeploy) |
| DB migrations | **Flyway**, per service, run at service startup (portfolio) or as a one-off task before deploy (prod). **Expand → migrate → contract** pattern: never drop/rename a column in the same release that stops using it, so old and new versions run side by side during a rolling deploy |
| Health checks | Spring Boot Actuator `liveness` (process OK) and `readiness` (DB, Kafka, Redis reachable; outbox relay running). The ALB/Compose healthcheck uses readiness. Graceful shutdown: stop accepting, finish in-flight, commit Kafka offsets, then exit (`server.shutdown=graceful`) |
| Rollback | Images are immutable and tagged by SHA → redeploy the previous SHA. Thanks to expand/contract, rollback never needs a schema rollback. Feature flags for risky behaviour |
| Event schema changes | Additive only within `v1`; breaking change → new `event_version` with consumers supporting both during migration, or a new `.v2` topic |

---

## 18. Cost-Conscious Infrastructure Recommendations

> **Pricing caveat.** These are **order-of-magnitude estimates** from approximate AWS on-demand pricing for ap-south-1, at **₹88 = $1** (assumed). Prices change: verify with the AWS Pricing Calculator before spending. New AWS accounts may receive promotional credits; check the current free-tier terms.

### 18.1 Development (local)

| Item | Cost |
|---|---|
| Docker Compose on your laptop | **$0** |
| Requirement | ~16 GB RAM for the full stack. On 8 GB use the `lite` profile (1 Kafka broker, 4 services, no Loki/Tempo) |

### 18.2 Portfolio (Approach A)

| Item | On-demand usage (~60 h/month) | Always-on (730 h) |
|---|---|---|
| EC2 t4g.xlarge (4 vCPU / 16 GB, Graviton) | ~$8 | ~$95 |
| EBS gp3 40 GB | ~$4 | ~$4 |
| Public IPv4 / Elastic IP | ~$1 (charged hourly, also while the instance is stopped if the IP stays allocated) | ~$4 |
| Route 53 hosted zone + domain (amortized) | ~$1.5 | ~$1.5 |
| ECR + S3 backups | ~$1 | ~$2 |
| CloudWatch (minimal) | ~$1 | ~$5 |
| **Total** | **≈ $15–20/mo (≈ ₹1,300–1,800)** | **≈ $110/mo (≈ ₹9,700)** |

Load-test days: a separate k6 runner instance (c7g.xlarge-class) + a temporarily larger app instance for ~6 h ≈ **$5–15 per test day**. **Never run k6 from the same box as the system under test**, because that fabricates bottlenecks.

### 18.2a Free-plan deployment (the chosen path)

| Item | Cost to you |
|---|---|
| m7i-flex.large + 30 GB gp3 + Elastic IP, used ~60–100 h/month for demos and tests | **$0 out of pocket** (paid from the $100–200 credits) |
| Always-on for 6 months | Likely exceeds the credits. Not planned; check burn in Cost Explorer weekly |
| DNS + TLS | $0 (free subdomain + Let's Encrypt) |

### 18.3 Managed portfolio (Approach B, stood up briefly)

| Item | Approx. monthly if left running |
|---|---|
| ALB | ~$20–25 |
| ECS Fargate, ~9 tasks × 0.5 vCPU / 1 GB | ~$140–170 |
| RDS MySQL db.t4g.medium (single-AZ / Multi-AZ) | ~$55 / ~$110 |
| ElastiCache cache.t4g.small | ~$25 |
| Kafka: MSK 2× kafka.t3.small (or self-host on 1 EC2 ≈ $30) | ~$75 |
| NAT gateway + data | ~$40 |
| CloudWatch / Secrets Manager | ~$20 |
| **Total** | **≈ $380–470/mo (≈ ₹33,000–41,000)**. For a portfolio, **run it for one day (~$15) and destroy it** |

### 18.4 Hypothetical production at the 1M-payer tier (99.95% design)

| Item | Approx. monthly |
|---|---|
| Compute (ECS Fargate, 2–6 tasks/service across 3 AZs) | $1,200–1,800 |
| RDS: payment + ledger on r6g.xlarge Multi-AZ, others smaller, 1 read replica | $1,500–2,200 |
| MSK 3× m7g.large + storage | $600–800 |
| ElastiCache r6g.large primary + replica | $350–450 |
| ALB, NAT, WAF, data transfer | $300–500 |
| Observability (managed or self-hosted), logs | $300–600 |
| Backups, cross-region DR copies | $150–300 |
| **Total** | **≈ $4,400–6,650/mo (≈ ₹3.9–5.9 lakh)**, before reserved-instance/savings-plan discounts (~30–40%) |

Cost levers: Graviton (~20% cheaper), Savings Plans, right-size after load tests, self-host Kafka until MSK's ops savings justify the price, VPC endpoints to cut NAT data charges.

---

## 19. Implementation Roadmap

### 19.1 Repository layout (monorepo, Maven multi-module)

```
paystream/
├── pom.xml                      # parent: Java 21, Spring Boot 4.2 BOM, plugin management
├── libs/
│   ├── event-contracts/         # envelope + event payload records + JSON schemas
│   ├── outbox-starter/          # outbox entity, writer, relay (auto-configuration)
│   ├── inbox-starter/           # idempotent consumer support
│   ├── idempotency-starter/     # Redis + DB idempotency filter/aspect
│   ├── observability-starter/   # logging, masking, tracing conventions
│   └── test-support/            # Testcontainers base classes, fixtures
├── services/
│   ├── api-gateway/
│   ├── merchant-service/
│   ├── payment-service/
│   ├── authorization-service/
│   ├── ledger-service/
│   ├── notification-service/
│   ├── reconciliation-service/
│   └── reporting-service/
├── simulators/acquirer-simulator/
├── deploy/
│   ├── docker-compose/          # compose.yml, compose.lite.yml, .env.example
│   ├── terraform/               # aws-ec2-compose/, aws-ecs/ modules
│   └── k8s/                     # Helm chart, tested on k3d
├── observability/               # prometheus.yml, grafana dashboards + provisioning, alerts
├── load-tests/k6/               # scenarios, thresholds, results README
├── docs/
│   ├── 00-system-design-blueprint.md
│   ├── adr/                     # ADR-0001 ... one file per decision
│   ├── flows/                   # the 10 scenario write-ups
│   ├── api/                     # OpenAPI specs
│   ├── benchmarks/              # measured results, labelled local/cloud
│   └── runbooks/                # DLQ replay, restore, UNKNOWN resolution
├── .github/workflows/
└── PROGRESS.md
```

### 19.2 Phases

Each phase delivers the 11 items you specified (problem, design, diagram, tech choice, tables, contracts, code, explanation, tests, failure analysis, milestone doc). **Exit criteria must pass before moving on.**

| # | Phase | Key deliverables | Exit criteria |
|---|---|---|---|
| 0 | **System design (this doc)** | Blueprint, ADR list | You approve; open decisions resolved |
| 1 | Foundation | Maven parent, module skeletons, Compose (MySQL, Redis, Kafka ×3 KRaft, Prometheus, Grafana), CI skeleton, coding conventions, error model library | `docker compose up` healthy; CI green; one Testcontainers smoke test |
| 2 | Merchant & auth | Signup/login/JWT/refresh, API keys (hash, rotate, revoke), RBAC, gateway with key verification + rate limiting, audit log | Auth test matrix (valid, revoked, rotated, wrong mode, cross-tenant) passes |
| 3 | Payment service & DB | Payment aggregate, `Money`, state machine, Flyway schema, create/get/cancel APIs | State-machine unit tests cover every legal and illegal transition; repository ITs on real MySQL |
| 4 | Idempotency | Redis + DB idempotency, fingerprinting, replay | Concurrency test: 50 parallel identical requests → exactly 1 payment; Redis-killed test still correct |
| 5 | Kafka & contracts | `event-contracts`, topic provisioning, producer/consumer config, envelope, contract tests | Round-trip and schema-compat tests pass |
| 6 | Outbox & reliable consumers | `paystream-outbox` relay (single leader per service with a fenced DB lease, batching, no locks across Kafka I/O), DLT for poison messages. First producers: merchant-service (`merchant.registered`, `api_key.*`), payment-service (`payment.*`). First consumer: api-gateway (durable revocation: group for L2, broadcast for L1). Inbox → Phase 7, non-blocking retry topics → Phase 10, merchant-settings projection → backlog (Phase 6 P6-8/P6-10) | Chaos test: kill service after commit → event still delivered; Kafka-down test |
| 7 | Authorization & saga | acquirer-simulator, authorization-service, orchestrator, saga table, timeout sweeper, **inbox library** (first consumer: saga replies; moved from Phase 6, P6-8) | E2E: success, decline, timeout→UNKNOWN→inquiry resolves; duplicate/out-of-order reply tests |
| 8 | Ledger | Accounts, posting engine, balances, invariant job | Property-based test: random postings always balance; duplicate events post once |
| 9 | Refunds & reconciliation | Refund aggregate, concurrent refund safety, settlement-file ingestion, three-way match | Concurrent partial refunds never exceed captured; UNKNOWN auto-resolved from file |
| 10 | Webhooks | Endpoint mgmt, signing, scheduler, backoff, SSRF guard, redelivery | Failing endpoint test follows the schedule; signature verification sample in README |
| 11 | Reliability | Resilience4j tuning, bulkheads, load shedding, graceful shutdown | Fault-injection suite (Toxiproxy) passes |
| 12 | CQRS & reporting | Projections, history search, daily stats, rebuild-by-replay | Projection rebuild produces identical results; lag metric exposed |
| 13 | Security hardening | Masking, request signing, secrets handling, dependency scanning, threat model (STRIDE) doc | Security checklist complete; no secrets in repo/images |
| 14 | Integration & failure testing | Full E2E suite on Compose, failure scenarios F1–F12 (§2.4) with global invariants | All 12 scenarios (F1–F12) automated and green twice in a row (corrected from "10" in the Phase 14 design) |
| 15 | Load & performance | k6 scenarios at arrival rates T1 / T2 / step toward T3 (the "100 / 1k / 5k / 10k VUs" restated as rates: Phase 15 §2.1), Grafana load dashboard, bottleneck analysis, optimize, rerun | Results documented with environment specs; **before/after** for each optimization (three runs each, invariants green after every run) |
| 16 | Docker & CI/CD | Hardened multi-stage images, multi-arch builds, full GitHub Actions pipeline | Push to main → images in ECR (made precise in Phase 16 §2.9: GHCR until the owner creates the AWS account; the ECR job is gated, never faked) |
| 17 | Cloud deployment | Terraform A (EC2) + B (ECS), HTTPS, backups, deploy + rollback runbook | Public demo URL; rollback performed once; restore drill performed once |
| 18 | Monitoring, optimization, docs | Final dashboards, alerts, README, demo video, interview notes | A fresh developer can run it from the README alone |

**Order change (Phase 5, decision P5-10).** The outbox and inbox were Phase 8, after the saga and the ledger. Both of those depend on reliable publishing; without an outbox the saga is a dual write on the money path (state committed, command never sent). They now come first: outbox 6, saga 7, ledger 8. Details: `docs/phases/phase-05-kafka-contracts.md` §2.9.

---

## 20. Key Architecture Decisions & Trade-offs

Summaries below. Each becomes a full ADR file in `docs/adr/` (template: Context, Decision, Alternatives, Trade-offs, Failure implications, Scalability implications, Status).

**ADR-001 — Kafka instead of RabbitMQ**
- *Problem:* reliable, ordered-per-payment, replayable event distribution to multiple independent consumers.
- *Decision:* Kafka.
- *Alternatives:* RabbitMQ (excellent for task queues, per-message routing, delayed messages via plugin); AWS SQS/SNS (fully managed, FIFO groups give per-key order but at lower throughput, and there is no replay).
- *Trade-offs:* Kafka gives a durable log, **replay**, partition ordering, consumer groups at scale, and the ability to add a new consumer (reporting) that reads history. It costs more operationally, and delayed retries are awkward, which is why webhooks retry from a DB schedule.
- *Failure implications:* broker loss is tolerated with RF=3 / ISR=2; consumers must be idempotent.
- *Scalability:* scales by partitions. Partition count is effectively fixed for key-ordered topics.

**ADR-002 — MySQL instead of MongoDB for payments and ledger**
- *Problem:* multi-row atomic writes with strict invariants (payment + history + outbox; balanced journal entries).
- *Decision:* MySQL 8 (InnoDB).
- *Alternatives:* MongoDB (multi-document transactions exist but are a later addition with more caveats; the schema-flexibility benefit is irrelevant for fixed financial records); PostgreSQL (equally valid; MySQL chosen per brief and its wide use in Indian fintech); NewSQL (CockroachDB/TiDB: distributed ACID at higher latency and cost).
- *Trade-offs:* relational constraints, mature replication, and `CHECK`/unique constraints as a correctness backstop. Horizontal write scaling needs sharding (Vitess) later.
- *Failure implications:* Multi-AZ failover has a write gap of roughly 60–120 s, covered by client retries + idempotency.

**ADR-003 — Redis for the idempotency fast path, MySQL as the authority**
- *Decision:* Redis `SET NX PX` for locking and fast replay, with a DB unique constraint in the business transaction.
- *Alternatives:* DB only (correct, but every duplicate and in-flight check hits the primary); Redis only (**incorrect**: async replication can lose keys on failover).
- *Trade-offs:* two stores to keep consistent. Crash windows are analyzed in §10.2.

**ADR-004 — Saga (orchestrated) instead of distributed transactions (2PC/XA)**
- *Problem:* a payment spans our DB, an external acquirer, and other services' DBs.
- *Decision:* orchestrated saga with compensations before the pivot and retries after it.
- *Alternatives:* 2PC/XA (the external acquirer cannot participate; a blocking coordinator hurts availability; locks are held across network calls); choreography (no single owner of timeouts or state).
- *Trade-offs:* intermediate states are visible (`AUTHORIZATION_PENDING`), so merchants must handle async results. Compensation logic must be written and tested.

**ADR-005 — Transactional outbox instead of direct publishing**
- *Problem:* the dual write. A DB commit and a Kafka send cannot be atomic; publishing before commit can announce something that rolls back, and publishing after commit can lose the event on a crash.
- *Decision:* write events to `outbox_events` in the same transaction; a relay publishes them.
- *Alternatives:* polling relay (chosen first: simple, no extra infrastructure, ~100 ms–1 s latency) vs **Debezium CDC** (reads the binlog, lower latency, no polling load, but needs Kafka Connect to operate); listen-to-yourself (publish only, consume your own event to update the DB: complex, and read-your-writes breaks).
- *Trade-offs:* at-least-once publication, so consumers must dedupe. Extra writes on the hot path; outbox purging required.
- *Phase 6 refinements:* one relay leader per service (DB lease + fencing token) because `SKIP LOCKED` across instances reorders events of one aggregate; no row locks held during Kafka I/O; payload stored as the codec's bytes (`MEDIUMBLOB`), not `JSON`. See `docs/phases/phase-06-outbox.md` §2.2–2.5. Full record: [`docs/adr/0005-transactional-outbox.md`](adr/0005-transactional-outbox.md).

**ADR-006 — CQRS for history and reporting**
- *Problem:* merchant history search and aggregates (filters, date ranges, sums) compete with the write path and need different indexes.
- *Decision:* event-fed read models in reporting-service.
- *Alternatives:* read replica (simpler: fine at the 1M tier, but still the write schema); OpenSearch (better full-text search, more infrastructure).
- *Trade-offs:* eventual consistency (seconds), so status-critical reads stay on the primary. Rebuildable by replay. **Honest note:** at 1M payers a read replica would suffice. We build CQRS to demonstrate the pattern and to isolate analytics load (see D-1).

**ADR-007 — Event-driven architecture, not event sourcing**
- *Decision:* state is stored as current-state rows (plus status history). Events are notifications, not the source of truth.
- *Why not event sourcing:* rebuilding state from events, snapshotting and event-schema evolution forever add a lot of complexity. The double-entry ledger already gives an append-only audit trail of money. The distinction is a frequent interview question.

**ADR-008 — Async confirm (`202`) instead of synchronous authorization**
- *Decision:* confirm returns `202 AUTHORIZATION_PENDING`; the result arrives via webhook or polling.
- *Alternative:* synchronous authorization within the confirm request (Stripe-like for cards: better merchant UX, but holds a request thread across the bank call and couples API availability to acquirer latency).
- *Trade-off:* simpler merchant integration vs resilience. Possible hybrid: wait up to ~1.5 s for a result, then return 202 (see D-2).

**ADR-009 — UUIDv7 primary keys**
- Time-ordered (good InnoDB locality), globally unique (shard-friendly), not enumerable. Costs 16 bytes vs 8 bytes for BIGINT in every secondary index.

**ADR-010 — Kubernetes deferred**
- Not justified for 8 services run by one engineer. ECS is the production recommendation. K8s manifests are validated locally on k3d.
- *Revisit when:* many teams, need for KEDA/custom autoscaling, multi-cloud, or an existing platform team.

**ADR-011 — Webhook retries scheduled in the DB, not via Kafka retry topics**
- Backoff spans up to 72 h with per-delivery state, manual redelivery and an audit trail. Kafka retry topics have fixed delays and block or reorder partitions, which suits short internal retries only.

**ADR-012 — READ COMMITTED isolation**
- See §8.1. Fewer gap-lock deadlocks. Correctness comes from constraints, optimistic versions and explicit `FOR UPDATE`.

---

## 21. Decisions — Resolved

**Resolution (2026-12-13):** every recommendation below was accepted. Environment answer for D-14: 16 GB laptop; deployment must use the AWS Free plan (see §17.5). Spring Boot 4.2 was chosen over 3.5 (ADR-0013).

| ID | Decision | Options | My recommendation |
|---|---|---|---|
| **D-1** | Service count | (a) all 8 services; (b) 6 services: fold reconciliation into a scheduled module of authorization-service and start reporting as a read replica, extracting both later | **(a)**, but build reconciliation and reporting last. If you are time-constrained, (b) is a perfectly defensible design |
| **D-2** | Confirm semantics | (a) always async `202`; (b) sync with timeout; (c) hybrid: wait ≤ 1.5 s, then 202 | **(a)** first (cleaner saga, matches UPI), add (c) as an enhancement in Phase 11 |
| **D-3** | Outbox relay | (a) polling publisher; (b) Debezium CDC | **(a)** now; document (b) as the 10M-tier upgrade |
| **D-4** | Event serialization | (a) JSON + JSON Schema in `event-contracts` + contract tests; (b) Avro + Schema Registry | **(a)**: less infrastructure, readable in Kafka UI. Discuss (b) in the ADR |
| **D-5** | Primary keys | (a) UUIDv7 `BINARY(16)`; (b) BIGINT auto-increment + separate public ID | **(a)** |
| **D-6** | Build tool | Maven or Gradle (Kotlin DSL) | **Maven**, unless you already prefer Gradle |
| **D-7** | Deployment target | (a) EC2 + Compose (on-demand) with ECS as a 1-day demo; (b) ECS always-on; (c) EKS | **(a)** + local k3d for K8s |
| **D-8** | Fee model | Flat % (e.g. 2%) per merchant vs tiered/fixed+% | Flat % configurable per merchant, fee **not** refunded on refunds |
| **D-9** | Domain model purity | Separate JPA entities from domain objects vs annotate domain classes with JPA | **Pragmatic:** JPA annotations on aggregates, but the state machine and money logic in plain classes, unit-tested without Spring |
| **D-10** | Currencies | INR only vs INR + USD (no FX) | INR + USD, single currency per payment |
| **D-11** | Negative merchant balance on refund | Allow (merchant owes the platform) vs reject the refund | **Allow + flag** (real gateways do; rejecting refunds hurts payers) |
| **D-12** | UI | API + Swagger + Grafana only vs a minimal dashboard (e.g. a small React app) | API-first. A minimal UI is optional in Phase 18 for the demo video |
| **D-13** | Local Kafka topology | 1 broker (light) vs 3 brokers (can demonstrate ISR/broker failure) | **3 brokers** in the full profile, 1 in lite |
| **D-14** | Your environment | Laptop RAM/OS? AWS account ready? Budget ceiling per month? | Needed to size the lite profile and the cloud plan |

---

## 22. Mentor Challenges — Interview Questions for You

Answer these in your own words before we start. Weak spots tell me where to slow down.

1. A merchant sends `POST /v1/payments` with key K, our server commits, and the response is lost. The merchant retries with key K **but changes the amount**. What do we return, and why is returning the original payment wrong?
2. Why is it **unsafe** to retry `/authorize` after a timeout with a new request ID, yet safe to retry `/status`? What property of the acquirer API makes our design work, and what would you do if the acquirer lacked it?
3. The ledger consumer has been failing for 20 minutes. Product asks you to "roll back the captures so the books match". Why is that wrong, and what is the right recovery?
4. Our payment topic has 12 partitions and we need 24. What exactly breaks if we just add partitions, and how would you migrate safely?
5. Redis fails over and loses the last second of writes. Walk through what happens to an in-flight idempotent request. Is double charging possible? Why not?
6. Why can't Kafka's exactly-once semantics give us exactly-once **webhook delivery**? What do we promise merchants instead, and what must they do?
7. Two partial refunds of ₹600 arrive concurrently for a ₹1,000 capture. Show, at the SQL level, how the design prevents refunding ₹1,200.
8. CAP: during a network partition between payment-service and its MySQL primary, do we choose C or A for `POST /payments`? For `GET /v1/payments` (history)? Justify each.
9. Every capture updates the `Acquirer Receivable` balance row. At 500 TPS, what happens, and what are two fixes?
10. An interviewer says: "1M users at 2.3 TPS: why not a monolith?" Give an answer that is honest **and** defends the architecture.

---

*Blueprint v1.0, approved. Implementation progress: see [PROGRESS.md](../PROGRESS.md).*
