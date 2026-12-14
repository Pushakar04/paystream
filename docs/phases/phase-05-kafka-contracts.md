# Phase 5: Kafka and event contracts

| | |
|---|---|
| **Status** | DESIGN approved (P5-1..11). **5a** merged (Pushakar04/paystream#18) · **5b** implemented, awaiting PR review (§13) |
| **Branch** | `phase/05-kafka-contracts` |
| **Blueprint sections** | §6 (shared libraries), §9.1–9.4 (topics, envelope, catalogue, delivery semantics), §19.2 (roadmap), §20 D-4 (JSON + JSON Schema), D-13 (1 vs 3 brokers) |
| **Exit criteria (blueprint §19.2)** | **Round-trip** and **schema-compatibility** tests pass |
| **Planned PRs** | **5a** `paystream-event-contracts` library (envelope, payloads, schemas, golden samples, compatibility tests; no Kafka) · **5b** Kafka plumbing (topic provisioning, producer/consumer configuration, round-trip ITs on a real broker, E2E topic check) |
| **Headline challenge** | The blueprint runs the saga (Phase 6) and the ledger (Phase 7) **before** the outbox (Phase 8). That makes the money path a dual write. §2.9 proposes moving the outbox to Phase 6 (decision P5-10) |

---

## 1. Business problem

So far every Paystream flow is **synchronous and inside one service**. Acme Shoes creates a payment; payment-service writes MySQL; done. The next phases need services to tell each other things that happened:

| Who needs to know | What | When it starts mattering |
|---|---|---|
| api-gateway | "Key `key_…` was revoked" | Now. Phase 2 uses Redis pub/sub, which is fire-and-forget (Phase 2 §14.2 known limitation) |
| payment-service | "Merchant `mer_…` registered / changed limits" | Phase 3 P3-4: amount limits stay platform config until merchant events exist |
| authorization-service | "Authorize payment `pay_…`" | The saga |
| ledger-service | "Payment `pay_…` captured ₹1,250.00" | Booking money |
| notification, reporting, reconciliation | Everything about payments | Phases 9–12 |

Kafka carries these messages. Before **any** service publishes for real, two things must be settled, because they are expensive to change later:

1. **The contract.** What exactly is in a message, and how it may change without breaking a consumer that was deployed last week. A Kafka topic keeps messages for 7 days. A consumer may read a message written by an **older** producer, and a producer may write for an **older** consumer (rolling deploys). Changing a field name is not a refactor here; it is an outage.
2. **The plumbing.** Which topics exist, with how many partitions and replicas, who creates them, and which producer and consumer settings make delivery durable and ordered.

> **Simple words.** An event is a letter one service posts to others. Phase 5 designs the **envelope and the letter format** and builds the **post office**. It does not start posting real letters yet: posting safely needs the outbox (§2.9).

**In scope.** `paystream-event-contracts` library: envelope, payload records for the 6 events whose producers already exist, JSON Schemas, golden samples, codec, topic specs. Compatibility rules and tests. Topic provisioning for the two topics whose producers exist. Producer and consumer configuration. Round-trip tests through a real broker with the services' real configuration. E2E check of the topics on the Compose cluster.

**Out of scope.** Publishing from business code (outbox phase, §2.9). Consumers that act on events (inbox phase). Retry and dead-letter topics (inbox phase). Authorization commands and replies, ledger and reconciliation events (the phases that build those services define them, §2.5). Schema Registry (§3).

---

## 2. System design

### 2.1 What Phase 5 builds, and what it doesn't

```mermaid
flowchart LR
    subgraph LIB["libs/paystream-event-contracts (pure Java + Jackson, no Spring, no Kafka)"]
        ENV["EventEnvelope + EventCodec"]
        PAY["payload records<br/>PaymentCreated · PaymentCancelled · PaymentExpired<br/>MerchantRegistered · ApiKeyCreated · ApiKeyRevoked"]
        SCH["JSON Schemas (src/main/resources/schemas)<br/>+ golden samples + schemas.lock"]
        TOP["TopicSpec: PAYMENT_EVENTS · MERCHANT_EVENTS"]
    end
    MER["merchant-service"] -->|"provisions paystream.merchant.events.v1"| K[("Kafka<br/>1 broker lite / 3 brokers full")]
    PS["payment-service"] -->|"provisions paystream.payment.events.v1"| K
    MER -.uses.-> LIB
    PS -.uses.-> LIB
    GW["api-gateway"] -.->|"later: consumes merchant.events"| K
    T["round-trip ITs<br/>(real broker, real service config)"] -->|"produce samples → consume → compare"| K
```

Nothing in a request path publishes. The services only **provision** their topics and carry the producer and consumer **configuration** that the round-trip tests exercise.

### 2.2 The envelope

Every message on every topic is one JSON object: an envelope that is the same everywhere, and a `data` payload that depends on the event type. This is the blueprint §9.2 envelope with four changes (marked ★):

```json
{
  "event_id": "evt_01JF3Z9A6M2K7V9T1B6X5N0C3R",
  "event_type": "payment.cancelled",
  "event_version": 1,
  "aggregate_type": "payment",
  "aggregate_id": "pay_01JF3Z8Q4M2K7V9T1B6X5N0C3R",
  "aggregate_version": 2,
  "merchant_id": "mer_01JF2A1B2C3D4E5F6G7H8J9K0M",
  "livemode": false,
  "occurred_at": "2026-12-14T10:15:31.402Z",
  "producer": "payment-service",
  "correlation_id": "req_01JF3Z9A1X2Y3Z4A5B6C7D8E9F",
  "causation_id": null,
  "data": {
    "payment_id": "pay_01JF3Z8Q4M2K7V9T1B6X5N0C3R",
    "status": "CANCELLED",
    "amount": 125000,
    "currency": "INR",
    "cancellation_reason": "requested_by_customer",
    "cancelled_at": "2026-12-14T10:15:31.398Z"
  }
}
```

| Field | Meaning | Who uses it |
|---|---|---|
| `event_id` ★ | Unique per event. **`evt_` public ID** (the prefix was reserved in Phase 2) instead of a raw UUID | Consumer dedupe key (inbox table) |
| `event_type`, `event_version` | Which payload schema `data` follows | The codec picks the payload record; a consumer skips versions it doesn't know (§2.6) |
| `aggregate_type`, `aggregate_id` ★ | The thing that changed, as a **public ID** (`pay_…`, `key_…`, `mer_…`) | Kafka key; joins across services |
| `aggregate_version` | The aggregate's version **after** the change. For payments: the JPA `@Version` (0 on create) | Consumers that keep state ignore an event whose version ≤ the one already applied (out-of-order or replayed messages) |
| `merchant_id`, `livemode` | Tenant and mode | Filtering; never mixing test and live |
| `occurred_at` ★ | When the change committed, UTC, **exactly 3 fractional digits** | Display, lag metrics. **Not** for ordering (clocks differ between services) |
| `producer` | Service name | Debugging |
| `correlation_id` | The `req_…` that started the chain | Trace a saga across services |
| `causation_id` ★ | The `evt_…` this event reacted to; `null` for events caused by an API request | Same |

**Why public IDs (★) and not raw UUIDs.** A consumer in another service should never need to know that payment-service stores IDs as `BINARY(16)`. `pay_…` is what merchants, logs, webhooks and support tickets already use; the same string everywhere means one `grep` finds everything. The public ID is a lossless encoding of the UUIDv7, so a consumer can still decode it if it needs to.

**Kafka record, not just JSON.** The envelope is the record **value**. Around it:

| Part | Content | Why |
|---|---|---|
| Key | `aggregate_id` for payment events, `merchant_id` for merchant events (§2.7) | Same key → same partition → ordered |
| Headers | `event_type`, `event_version`, `content-type: application/json`, `traceparent` (when tracing exists) | A consumer or tool can route or skip **without parsing** the value. The value stays the source of truth; the headers are a copy |
| Timestamp | Producer `CreateTime` | Kafka's own retention and lag tooling |

### 2.3 Serialization: our codec, not Spring's type headers

Spring Kafka's JSON deserializer can choose the Java class from a `__TypeId__` header that the **producer** writes. That couples the consumer to the producer's class names, and the "trusted packages" setting that makes it safe is a well-known foot-gun.

We send the value as **bytes produced by `EventCodec`** (event-contracts, Jackson 3, snake_case, ISO-8601 UTC timestamps, no type headers). The consumer reads `event_type` + `event_version` and asks the codec for the matching record. Unknown pair → the codec returns "unknown" instead of throwing, and the consumer decides (§2.6).

Kafka serializers are configured as `ByteArraySerializer` / `ByteArrayDeserializer`; the codec runs in our code, where a malformed message becomes a typed, testable result instead of an exception deep inside the client's poll loop.

### 2.4 Schema-first: three artefacts that must agree

For each event type and version there are three files:

| Artefact | Example | Role |
|---|---|---|
| JSON Schema (draft 2020-12) | `schemas/payment/payment.cancelled.v1.json` | **The contract.** Reviewed in PRs. Language-neutral (a future Python consumer can use it) |
| Java record | `PaymentCancelledV1` | What Java producers build and Java consumers read |
| Golden samples | `samples/payment.cancelled.v1/minimal.json`, `full.json` | Real example messages, frozen forever once released |

Tests keep them in agreement (§8): every sample validates against its schema; every sample decodes into the record and re-encodes to the same JSON; every record the test fixtures can build validates against the schema.

The envelope has its own schema (`envelope.v1.json`) whose `data` is `"type": "object"`; each payload schema describes `data`.

**Why hand-written schemas, not generated from the records.** A generated schema changes whenever someone renames a Java field, which is exactly the accident we want a test to catch. Hand-written schema + test = a rename fails the build. (The cost: three files per event instead of one. Worth it for something other teams depend on.)

### 2.5 Which events exist in Phase 5

Only events whose **producer behaviour already exists** (rule: no code for contracts that aren't established):

| Topic | Event | Produced when (already built) | `data` fields |
|---|---|---|---|
| payment.events | `payment.created` v1 | `POST /v1/payments` commits (Phase 3) | `payment_id, status, amount, currency, capture_method, payment_method_type, expires_at, created_at` |
| | `payment.cancelled` v1 | cancel commits (Phase 3) | `payment_id, status, amount, currency, cancellation_reason, cancelled_at` |
| | `payment.expired` v1 | expiry sweeper (Phase 3) | `payment_id, status, amount, currency, expired_at` |
| merchant.events | `merchant.registered` v1 | signup (Phase 2) | `merchant_id, status, registered_at` |
| | `api_key.created` v1 | key create or rotate (Phase 2) | `api_key_id, key_prefix, created_at` |
| | `api_key.revoked` v1 | revoke or rotation expiry (Phase 2) | `api_key_id, key_prefix, revoked_at` |

All fields are required in v1. Enum values use the public API's spelling (`CANCELLED`, `AUTOMATIC`, `requested_by_customer`, `card`). Test/live mode is the envelope's `livemode` (for merchant events, which belong to no single mode, `livemode` is `null`). The other blueprint §9.3 events (`payment.authorized`, `AuthorizePayment`, `ledger.entry_posted`, …) are added by the phase that builds their producer, following the rules in §2.6. That will also be the first real test of the evolution process.

**Not in events, on purpose (decision P5-6):** `description`, `metadata`, `merchant_reference`, `customer_reference`, merchant name or email, payment method token. They are free text a merchant controls, or personal data. A Kafka topic is a **log**: copied to every consumer, kept for 7 days, and impossible to edit. A deletion request can't reach it. A consumer that needs those fields asks the owning service's API. Adding an optional field later is a compatible change (§2.6), so leaving them out now costs nothing.

`card_last4` and `card_brand` are already masked data (Phase 3 stores no PAN); they are allowed.

### 2.6 Compatibility rules (the heart of Phase 5)

**The problem, with timestamps.** payment-service v12 and the ledger both run version 1 of `payment.cancelled`.

- t0: payment-service v13 deploys with a new `data` field.
- t1: the ledger still runs the old build (it deploys tomorrow) and reads a v13 message. → **Forward compatibility**: old reader, new writer.
- t2: the ledger deploys its new build. Its consumer group restarts at its committed offset and reads messages written at t0 − 1 h by v12. → **Backward compatibility**: new reader, old writer.
- t3: someone resets a consumer group to the earliest offset to rebuild a projection. It reads 7 days of messages, from several producer versions.

Both directions must work **inside one `event_version`**. So the rules are:

| Change to a released `event_version` | Allowed? | Why |
|---|---|---|
| Add an **optional** field | ✅ | Old readers ignore it (tolerant reader); new readers treat it as absent in old messages |
| Add a **required** field | ❌ | Old messages don't have it: new readers fail at t2/t3 |
| Remove or rename a field | ❌ | Old readers that need it fail at t1 |
| Change a type or unit (`amount` from minor units to decimal) | ❌ | Silently wrong money. The worst kind |
| Add a value to an enum (`status: "PARTIALLY_CAPTURED"`) | ✅ **only because** readers must map unknown values to `UNKNOWN` (rule below) | A strict enum reader would fail at t1 |
| Make a required field optional | ❌ | Old readers expect it |
| Tighten a constraint (max length 64 → 32) | ❌ | Old messages may violate it |

**Reader rules (every consumer):**
1. Ignore unknown fields. (The opposite of Phase 3's strict request parsing: we are strict with **untrusted input from the internet**, tolerant with **contracts between our own services**.)
2. Map unknown enum values to an explicit `UNKNOWN` and decide what to do with it; never throw.
3. Unknown `event_type` or a higher `event_version` than the reader knows → **skip, count a metric, commit the offset**. Not an error.

**Breaking change → new `event_version`.** The producer publishes **both** v1 and v2 of the event until every consumer reads v2 (a temporary dual publish from the same outbox row, so both or neither). Then v1 is retired. Changing the **key** or **partitioning** of a topic → a new topic (`….v2`), because ordering guarantees don't carry across.

**Released schemas are immutable.** `schemas.lock` holds the SHA-256 of every released schema file. A test fails if a locked file changes. Editing a released schema means writing a new version, or (for an optional field) a reviewed lock update whose diff the compatibility test checks (§8).

> **Ohh, so this is…** the same idea as a public REST API's versioning, except the "client" may read a message **days** after it was written and you can't ask it to upgrade first.

### 2.7 Topics, keys and the compaction trap

| Topic | Key | Partitions (local) | RF lite / full | `min.insync.replicas` | Cleanup | Retention |
|---|---|---|---|---|---|---|
| `paystream.payment.events.v1` | `payment_id` (`pay_…`) | 12 | 1 / 3 | 1 / 2 | delete | 7 d |
| `paystream.merchant.events.v1` | `merchant_id` (`mer_…`) | 3 | 1 / 3 | 1 / 2 | **delete** ★ | 7 d |

**★ Blueprint flaw: `merchant.events` must not be compacted.** The blueprint says "compacted + 7 d". Compaction keeps only the **latest message per key**, and the key is `merchant_id`. Timeline:

- t0: Acme revokes `key_A` → `api_key.revoked(key_A)`, key `mer_acme`.
- t1: Acme creates `key_B` → `api_key.created(key_B)`, key `mer_acme`.
- t2: the log cleaner runs. Only t1 survives for `mer_acme`.
- t3: a new gateway instance bootstraps by reading the topic from the start. It never sees that `key_A` was revoked.

Compaction is for **changelogs** ("the current state of X is …"), where the last message per key really is the whole truth. `merchant.events` is a stream of **different facts** about different entities sharing a key. Plain 7-day deletion, and the gateway keeps treating merchant-service as the source of truth (verify-and-cache, Phase 2), using events only to **invalidate**.

**Why `merchant_id` and not `api_key_id` as the key.** `merchant.suspended` (future) must be ordered relative to that merchant's key events: "suspended, then a key created" must not be read in the opposite order. One key per merchant gives that.

**Partition counts are hard to change.** Adding partitions to a keyed topic moves keys to new partitions, breaking per-key ordering at the moment of change. So the counts are chosen up front from the blueprint's "portfolio" column and are **not** a throughput claim. No benchmark has been run.

### 2.8 Who creates topics

Broker auto-create is off (Phase 1). Options:

| Option | For | Against |
|---|---|---|
| **A.** The owning producer service declares its topics; Spring's `KafkaAdmin` creates missing ones at startup | Topic lives next to its producer; works on a fresh Compose with zero manual steps | The app needs topic-create rights (not acceptable in production) |
| B. A provisioning script or job from a manifest | Separates rights | One more thing to run and keep in sync locally |
| C. Terraform/IaC | Production answer | Phase 17 |

**Recommendation (P5-8): A now, C in production.** `TopicSpec` constants live in event-contracts (name, partitions, cleanup, retention); replication factor and `min.insync.replicas` come from configuration (`1/1` lite, `3/2` full). `paystream.kafka.provision-topics=true` locally; the cloud phase sets it to `false` and creates the same specs with IaC. `KafkaAdmin` never deletes topics or lowers partitions; it can raise partitions, which §2.7 says not to do: a test pins the counts.

If Kafka is down when a service starts, `KafkaAdmin` logs an error and the service **still starts**: nothing in Phase 5 needs Kafka to serve a request, and readiness does not depend on it (yet).

### 2.9 The roadmap problem: dual writes on the money path

**Paystream example.** Phase 6 (as planned): the customer confirms a payment. payment-service commits `status = AUTHORIZATION_PENDING`, then sends `AuthorizePayment` to Kafka.

- t0: MySQL commit succeeds.
- t1: Kafka send fails (broker unreachable, or the pod is killed between the two lines).
- Result: the payment says "waiting for the bank" forever, and nobody ever asked the bank. Swap the order (send, then commit) and the opposite happens: the bank charges the card for a payment whose row rolled back.

**Simple words.** Two systems, two writes, no shared transaction: one can succeed while the other fails.

**Concept.** That is the **dual-write problem**. The **transactional outbox** fixes it: write the event into an `outbox` table **in the same MySQL transaction** as the state change, and let a relay copy it to Kafka afterwards, retrying until it succeeds. Both or neither.

The blueprint schedules the outbox (and the inbox, its consumer-side twin) in **Phase 8**, after the saga (6) and the ledger (7), which both depend on it. Phase 2 and Phase 3 also promised "Phase 5" for things that need reliable publishing (durable revocation; merchant-settings projection). Phase 5 can't keep those promises safely without an outbox.

| Option | Result |
|---|---|
| **R1. Move "Outbox & reliable consumers" to Phase 6**, shift saga → 7, ledger → 8 (rest unchanged) | Saga and ledger are built on top of reliable delivery from day one. The outbox phase gets real first producers and consumers: durable `api_key.revoked` → gateway (closes the Phase 2 limitation) and `merchant.registered` → payment-service merchant settings (closes P3-4). **Recommended** |
| R2. Keep the order; Phase 6 builds a "mini outbox" | Builds the same thing twice, the first time without the chaos tests |
| R3. Keep the order; publish directly from Phase 6, "fix it in Phase 8" | Two phases of a money path with a known dual write. Rejected |
| R4. Pull the outbox into Phase 5 | Phase 5 becomes two phases in one; harder to review and learn |

No phase tag beyond `phase-04` exists yet, so renumbering costs only doc edits (blueprint §19.2, `PROGRESS.md`, forward references in Phase 2/3 docs). **Approved; done in PR 5a (§12).**

### 2.10 Contract tests in a monorepo (and the trap)

Producers and consumers live in one repository and compile against **the same** event-contracts version. A rename therefore compiles cleanly on both sides, the build is green, and then production breaks: during a rolling deploy, old consumers read new messages (t1 in §2.6), and replays read week-old messages (t3).

So the compatibility tests do **not** compare code with code. They compare the current code with **frozen artefacts from previous releases**: locked schemas and golden samples that are never edited. That's what consumer-driven contract tools (Pact) achieve across repositories; in one repository, frozen files do the same job with no extra infrastructure.

**Shared records are a published language, not shared entities.** The blueprint forbids shared domain entities (§6). An event record is a wire DTO. Consumers map it into **their own** model at the edge (the ledger never uses `PaymentCreatedV1` as its domain object).

---

## 3. Technology choices

| Need | Choice | Why / alternatives |
|---|---|---|
| Wire format | **JSON** + JSON Schema (blueprint D-4 (a), confirmed) | Readable in Kafka UI and logs, no extra service. Avro + Schema Registry gives compact binary and registry-enforced compatibility, but adds a stateful service to run, secure and back up; our compatibility tests (§8) give the guarantee at build time instead. Revisit if message volume makes size matter (it won't at portfolio scale) |
| Schema validation | **networknt `json-schema-validator` 3.0.9** (test scope) | Draft 2020-12; built on Jackson **3.1.8**, the same Jackson our Boot 4 stack uses (checked on Maven Central). Runtime validation on the producer hot path: not now (the tests make it redundant; can be switched on later for non-prod) |
| Serialization | **Own `EventCodec`** (Jackson 3) over `ByteArraySerializer` | No `__TypeId__` coupling, no trusted-packages risk, malformed input becomes a typed result (§2.3) |
| Kafka client | **Spring for Apache Kafka 4.x** (from the Boot 4.2 BOM) | Already in the blueprint; KafkaAdmin, listener containers, error handlers later |
| Topic provisioning | `KafkaAdmin` + `NewTopic` beans, locally (P5-8) | §2.8 |
| Test broker | Testcontainers `apache/kafka` (`KafkaContainerConfig`, exists since Phase 1) | Single broker = RF 1. Broker-failure behaviour is tested on the 3-broker Compose cluster |
| **Not added** | Schema Registry, Pact, Kafka Streams, Kafka transactions | §3 row 1; §2.10; nothing here processes streams; our side effects are in MySQL, where Kafka transactions don't reach (blueprint §9.4) |

---

## 4. Database design

**None.** Phase 5 adds no tables. (The outbox phase adds `outbox` and `inbox`.)

---

## 5. Contracts

### 5.1 Producer configuration (every producing service)

| Setting | Value | Why |
|---|---|---|
| `acks` | `all` | A write counts only when every in-sync replica has it. With `min.insync.replicas=2` on 3 brokers, one broker can die without losing an acknowledged event |
| `enable.idempotence` | `true` | The broker drops duplicates caused by the producer's own retries, and keeps order per partition |
| `max.in.flight.requests.per.connection` | `5` | The maximum that keeps ordering with idempotence on |
| `retries` / `delivery.timeout.ms` | default (`MAX_INT` / 120 s) | Retry for up to 2 minutes, then fail. The outbox retries after that |
| `linger.ms` | `5` | Small batching window. A tuning knob, not a measured optimisation |
| `compression.type` | `lz4` | Cheap CPU, JSON compresses well. Not benchmarked |
| key / value serializer | `StringSerializer` / `ByteArraySerializer` | §2.3 |

### 5.2 Consumer configuration (every consuming service, used from the outbox phase on)

| Setting | Value | Why |
|---|---|---|
| `enable.auto.commit` | `false` | Commit the offset **after** the DB transaction commits (blueprint §9.1) |
| Listener ack mode | `RECORD` | Commit per record. Simple and correct; batching is a later optimisation if lag says so |
| `auto.offset.reset` | `earliest` (default for business consumers) | A new consumer group must not silently skip existing events. Exceptions (e.g. a cache-invalidation consumer that only cares about new events) set `latest` explicitly |
| `isolation.level` | `read_committed` | Harmless without transactions; correct if a Kafka→Kafka transactional producer is ever added |
| key / value deserializer | `StringDeserializer` / `ByteArrayDeserializer` | §2.3. Never fails on malformed values; the codec does |

### 5.3 Public API

Unchanged. No endpoint is added or changed in Phase 5.

---

## 6. Flows

### 6.1 Round-trip test (what PR 5b proves on a real broker)

```mermaid
sequenceDiagram
    autonumber
    participant T as Round-trip IT (payment-service context)
    participant KA as KafkaAdmin
    participant K as Kafka (Testcontainers)
    participant P as KafkaTemplate (service config)
    participant C as Test consumer (service consumer config)
    T->>KA: application starts
    KA->>K: create paystream.payment.events.v1 (12 partitions)
    loop every golden sample
        T->>P: send(key = aggregate_id, value = codec.encode(sample), headers)
        P->>K: acks=all · idempotent
    end
    C->>K: poll
    K-->>C: records
    C->>T: decode with EventCodec
    T->>T: assert decoded == sample · key == aggregate_id · headers match value · same key ⇒ same partition, order kept
```

### 6.2 Reading a message from the future (forward compatibility)

```mermaid
flowchart TD
    M["record arrives<br/>headers: payment.cancelled / v1"] --> D{"codec knows<br/>type + version?"}
    D -->|"yes"| P["parse: unknown fields ignored<br/>unknown enum → UNKNOWN"]
    D -->|"no (new type, or v2)"| S["skip · metric events.skipped{type,version}<br/>commit offset"]
    P --> OK["hand payload to the consumer"]
    P -->|"malformed JSON or missing required field"| BAD["Malformed result → DLT<br/>(inbox phase)"]
```

---

## 7. Code structure

```
libs/paystream-event-contracts/                (new module · depends on: paystream-common, jackson-databind)
├── src/main/java/com/paystream/events/
│   ├── EventEnvelope.java          record (wire fields, wire order) + builder; cross-checks type/aggregate vs data
│   ├── EventPayload.java           interface of every payload record (eventType(), aggregateId(); not serialized)
│   ├── EventType.java              registry: (type, version) → aggregate type, topic, payload class
│   ├── AggregateType.java          payment | merchant | api_key, ID prefix, mode-specific or not
│   ├── EventCodec.java             encode / decode → DecodeResult
│   ├── DecodeResult.java           sealed: Decoded | Unknown | Malformed
│   ├── EventHeaders.java           event_type, event_version, content-type (traceparent later)
│   ├── Fields.java                 shared field checks (IDs, money, currency, millis timestamps)
│   ├── TopicSpec.java, Topics.java PAYMENT_EVENTS, MERCHANT_EVENTS; keyFor(envelope)
│   ├── ContractFiles.java          loads released schemas/samples via schemas.lock (works from a jar)
│   ├── payment/                    PaymentCreatedV1, PaymentCancelledV1, PaymentExpiredV1 + open enums
│   └── merchant/                   MerchantRegisteredV1 + the two api-key records (created, revoked), MerchantStatus
├── src/main/resources/paystream-events/
│   ├── schemas/<type>/v<n>/r<rev>.json            one immutable file per released revision (envelope included)
│   ├── samples/<type>/v<n>/r<rev>/<scenario>.json frozen example messages
│   └── schemas.lock                               SHA-256 of every released file (also the index)
└── src/test/java/…                 SchemaSampleAgreementTest, CodecRoundTripTest, CompatibilityTest,
                                    SchemaEvolutionTest (+ SchemaEvolution checker), SchemaLockTest,
                                    EnvelopeTest, EventCodecTest, NoPersonalDataTest, TopicsTest

services/payment-service, services/merchant-service   (PR 5b)
├── pom.xml                         + spring-kafka, + paystream-event-contracts
├── application.yml                 spring.kafka.* (§5.1, §5.2), paystream.kafka.{provision-topics, replication-factor, min-insync-replicas}
├── infrastructure/KafkaTopicsConfig.java   NewTopic beans from TopicSpec (if provision-topics)
└── src/test/…/EventRoundTripIT.java
```

Samples live in `main/resources` (not `test`) so that **consumer** modules can load the producer's golden samples in their own tests.

---

## 8. Test plan

| Test | What it proves | Exit criterion |
|---|---|---|
| `SchemaSampleAgreementTest` | Every sample validates against its schema (envelope + payload); the schemas themselves are valid draft 2020-12 | |
| `CodecRoundTripTest` | sample → decode → record → encode → **equal JSON** (tree-equal, not string-equal); fixture-built records validate against the schema | **Round-trip** |
| `CompatibilityTest` | (a) **backward:** the current reader decodes every frozen sample of every released version. (b) **forward:** JSON the current writer produces validates against every **released** schema of the same version (with additional properties allowed). (c) a sample with an extra unknown field and an unknown enum value still decodes (tolerant reader). (d) the schema diff checker rejects: removed field, renamed field, new required field, changed type, tightened constraint | **Schema-compat** |
| `SchemaLockTest` | A locked file whose hash changed fails with a message explaining "write a new version, or add only an optional field and update the lock" | |
| `EnvelopeTest` | Rejects a non-`evt_` event ID, a timestamp without 3 fractional digits, `aggregate_version < 0`, unknown `aggregate_type` | |
| Mutation checks (manual, recorded in §12/§13) | Rename a record field → round-trip fails. Add a required field → compatibility fails. Edit a released schema → lock fails | Shows the tests can fail |
| `EventRoundTripIT` (both services, 5b) | Topic created with the right partitions/cleanup/retention; every sample survives produce→consume through the real broker with the service's own config; key = aggregate ID; headers agree with the value; 100 events on one key arrive in order | **Round-trip** (real broker) |
| `TopicsTest` (5a) | Partition counts, retention, cleanup policy and keys pinned (§2.7) | |
| E2E `scripts/e2e/phase-05.sh` (5b) | On the 3-broker Compose cluster: both topics exist with RF 3, `min.insync.replicas=2`, cleanup `delete`, 7 d; a sample produced with `kafka-console-producer` is consumed byte-identical; Phase 4 E2E still green | |

---

## 9. Failure scenarios

| Scenario | Phase 5 behaviour | Later |
|---|---|---|
| Kafka down at service start | Service starts; `KafkaAdmin` logs an error; topics are created on the next start | Outbox relay retries publishing; health shows Kafka down without failing readiness |
| One broker of three down | `acks=all` still succeeds with `min.insync.replicas=2` (shown in Phase 1 §9) | Phase 14 chaos test |
| Two brokers down | Produce fails with `NotEnoughReplicas`. **Correct**: refusing beats accepting a write that one more failure would lose | Outbox keeps the event in MySQL until Kafka recovers |
| Producer sends a breaking schema change | Build fails (`CompatibilityTest`, `SchemaLockTest`) | Same |
| Consumer gets an unknown type or version | Skipped, metric, offset committed | Inbox phase implements the counter |
| Malformed message (bad JSON, missing required field) | Codec returns `Malformed` | Inbox phase routes it to the DLT |
| Someone adds partitions to a keyed topic | `TopicsTest` fails if done via code; done by hand, ordering per key breaks at that moment | Documented runbook: new topic + migration, never "just add partitions" |
| PII added to an event | Review rule P5-6; a test asserts no payload record has fields named like `email`, `name`, `description`, `metadata` | Phase 13 masking |

---

## 10. Learning topics (→ `docs/learning/phase-05-concepts.md`, written with PR 5b)

Event vs command vs message · envelope and metadata · partition, key and per-key ordering · replication factor, ISR, `acks=all`, `min.insync.replicas` · producer idempotence (and why it is **not** end-to-end exactly-once) · consumer groups and offsets, commit after DB commit · backward vs forward vs full compatibility, with timelines · tolerant reader · schema-first vs code-first · why JSON and not Avro here · compaction vs deletion (the revocation trap) · the dual-write problem and why the outbox comes next · monorepo contract-test trap.

---

## 11. Decisions (approved)

| # | Decision | Recommendation |
|---|---|---|
| **P5-1** | Wire format JSON + JSON Schema, no Schema Registry (confirms D-4) | **Yes** (§3) |
| **P5-2** | Schema-first: hand-written schema + record + frozen golden samples, kept in agreement by tests | **Yes** (§2.4) |
| **P5-3** | Compatibility: only optional additions inside a version; tolerant readers; open enums with `UNKNOWN`; breaking change = new `event_version` dual-published; released files locked by hash | **Yes** (§2.6) |
| **P5-4** | Envelope = blueprint §9.2 + public IDs (`evt_`, `pay_`, `mer_`, `key_`), 3-digit UTC `occurred_at`, type/version copied to headers | **Yes** (§2.2) |
| **P5-5** | Define only the 6 events whose producers exist; others arrive with their phase | **Yes** (§2.5) |
| **P5-6** | No free text or personal data in events | **Yes** (§2.5) |
| **P5-7** | `merchant.events` uses delete (7 d), **not** compaction (blueprint fix) | **Yes** (§2.7) |
| **P5-8** | Owning service provisions its topics via `KafkaAdmin` locally; IaC in production; RF/ISR from config | **Yes** (§2.8) |
| **P5-9** | Own codec over byte-array serializers; no Spring JSON type headers; no Kafka starter library yet (outbox/inbox starters will own producer/consumer wiring) | **Yes** (§2.3) |
| **P5-10** | **Roadmap change:** Outbox & reliable consumers becomes Phase 6; saga → 7; ledger → 8. Phase 2/3 "Phase 5" promises move to the new Phase 6 | **Yes** (§2.9) |
| **P5-11** | PR split: 5a contracts library (+ roadmap doc edits if P5-10 approved), 5b Kafka plumbing + round-trip ITs + E2E + learning doc | **Yes** |

---

## 12. Implementation notes (PR 5a: `paystream-event-contracts`)

### 12.1 What was built

- **Module** `libs/paystream-event-contracts` (Java + Jackson 3 only; networknt `json-schema-validator` 3.0.9 in test scope).
- **Envelope** `EventEnvelope`: a record whose components are the wire fields in wire order. The constructor cross-checks the envelope against its payload: `event_type`/`event_version`, `aggregate_type`, `aggregate_id`, and `merchant_id` (for merchant events). Its `Builder` derives those fields from the payload.
- **Payloads** for the 6 events, plus open enums (`UNKNOWN` + `@JsonEnumDefaultValue`). Field rules live in `Fields`: canonical upper-case public IDs, amounts from 1 to 2^53 − 1, ISO currency, timestamps truncated to milliseconds.
- **`EventCodec`**: `encode` refuses to write `UNKNOWN`. `decode` returns a sealed `DecodeResult`: `Decoded`, `Unknown` or `Malformed`, and never throws. Reading is strict except where compatibility needs tolerance:
  - **rejected:** type coercion, duplicate keys, trailing content, messages over 1 MiB, timestamps without exactly 3 fractional digits in UTC;
  - **tolerated:** unknown fields are ignored, and unknown enum values become `UNKNOWN`.
- **Topics:** `TopicSpec`/`Topics` (2 topics, `keyFor(envelope)`) and `EventHeaders`.
- **Contract files** under `paystream-events/`: 7 schema files (the envelope plus 6 events), 7 golden samples and `schemas.lock`. `ContractFiles` reads them through the lock file, so a consumer module can load the samples from the jar.
- **Roadmap change P5-10** applied:
  - blueprint §19.2: rows reordered, plus a note;
  - blueprint §9.1/§9.2: no compaction, public IDs;
  - `PROGRESS.md`;
  - forward references in the Phase 2–4 docs, learning docs, ADR-0014 and code comments: old 6→7, 7→8, 8→6, and the "Phase 5" promises → 6.

### 12.2 Changes from the design (and why)

| Design said | Implemented | Why |
|---|---|---|
| `payment.created` has optional `card_brand`, `card_last4` | Left out | They are only known at authorization (the saga phase). The rule is "no fields without an established source"; they'll come as an optional revision r2, which will also be the first real use of the evolution process |
| `api_key.*` data has `livemode`; `api_key.created` has optional `expires_at` | Left out | `livemode` already belongs to the envelope. `expires_at` belongs to the *old* key in a rotation (an update), not to creation |
| Envelope `livemode`: boolean | `boolean` for payment and API-key events, **`null` for merchant events** (enforced by the record and by an `if/then` in the envelope schema) | A merchant exists in both modes, so any boolean would be false information |
| `cancellation_reason: "REQUESTED_BY_CUSTOMER"` (§2.2 sample) | `"requested_by_customer"` | Same spelling as the public API, so the webhooks built from events later match the API |
| Files `schemas/payment/payment.cancelled.v1.json`, samples `{minimal,full}.json`, "lock update for an optional field" | `schemas/<type>/v<n>/r<rev>.json`, `samples/<type>/v<n>/r<rev>/<scenario>.json`; a compatible change adds a **new revision file** | An edited file would erase the old revision, leaving nothing to check compatibility against. With revisions, every released file stays immutable and `CompatibilityTest` checks r(n) against r(n+1) mechanically |
| Compatibility diff checker (unspecified) | `SchemaEvolution`: existing properties must stay **identical** (description may change, enums may only grow), `required` must stay the same, every other keyword must stay the same | "Is this JSON Schema change safe?" is undecidable in general. A conservative rule is simple to explain and impossible to sneak past. Loosening a constraint is rejected too |
| Schemas open (`additionalProperties` absent) | Same, plus a **closed-world check** in the tests | Open schemas are needed for forward compatibility, but then validation alone wouldn't catch a producer writing an undeclared field. The tests compare field names with the schema's `properties` |
| `TopicSpecTest` in 5b | `TopicsTest` in 5a | `TopicSpec` lives in this module |
| — | Amount maximum 2^53 − 1 | A JavaScript or `jq` consumer stores numbers as doubles and would silently round larger amounts. Money must never be rounded |

**Not changed on purpose:** comments inside **applied Flyway migrations** (`V2__payments.sql` says "Phase 6" for authorization) keep the old number. Editing even a comment changes the migration's checksum, and Flyway would then refuse to start against every existing database. The Phase 3 doc's copy of that DDL uses the new numbers.

### 12.3 Evidence

| Check | Result |
|---|---|
| Module tests | **143 tests**, 0 failures: agreement 19, round-trip 25, compatibility 26, evolution checker 10, lock 3, envelope 12, codec 36, no-PII 6, topics 6 |
| Exit criterion **schema compatibility** | ✅ `CompatibilityTest` (backward over all released samples, forward over all released revisions, tolerant reader, revision chain) + `SchemaEvolutionTest` (every §2.6 row) |
| Exit criterion **round-trip** (library half) | ✅ `CodecRoundTripTest`: every sample decodes and re-encodes tree-equal; every Java-built event validates against its schemas and declares nothing extra. The broker half is PR 5b |
| Guards against vacuous passes | `theValidatorsCanFail`: the meta-schema rejects a broken schema, the envelope schema rejects a bad ID, timestamp and `livemode`, and the closed-world check finds a smuggled field |
| Full build `./mvnw clean spotless:check verify` | ✅ **535 tests** (392 before + 143), 0 failures, Docker ITs included |

**Mutation checks** (each change applied alone, tests run, change reverted):

| Mutation | Caught by |
|---|---|
| M1 rename `cancelledAt` → `canceledAt` in the record | 8 failures + 1 error (round-trip, compatibility, agreement) |
| M2 add a required field to the **released** r1 schema | 7 failures (lock, compatibility, round-trip) |
| M3 edit a released sample (`amount` 125000 → 125001) | `SchemaLockTest` (+ 2 tests that depend on the sample) |
| M4 remove `@JsonEnumDefaultValue` from `PaymentStatus` | `unknownEnumValuesBecomeUnknownInsteadOfFailing` |
| M5 allow duplicate JSON keys | `duplicateKeysAreMalformed` |
| M6 allow scalar coercion (`"125000"` → 125000) | `typesAreNotCoerced` |
| M7 `merchant.events` partitions 3 → 6 | `TopicsTest` |
| M8 stop truncating timestamps to milliseconds | 7 failures (round-trip equality, envelope) |

### 12.4 Known limitations

- Producer-side runtime validation against the JSON Schemas is off: the build-time tests cover the Java producers. A non-Java producer would need its own contract tests against the same files.
- `NoPersonalDataTest` is a name-based tripwire, not proof. Reviewers still own P5-6.
- The schema evolution rule only understands flat object schemas (what we have). Nested objects in a payload will need the checker extended first.
- Nothing publishes or consumes yet (by design). PR 5b adds the broker round-trip. The outbox (Phase 6) is the first real producer.

---

## 13. Implementation notes (PR 5b: Kafka plumbing, broker round trip, E2E)

### 13.1 What was built

- **payment-service and merchant-service:**
  - New dependencies: `spring-boot-starter-kafka` (spring-kafka 4.2.0, kafka-clients 4.4.0) and `paystream-event-contracts`.
  - `application.yml`: `spring.kafka.*` exactly as in §5.1 and §5.2 (producer, consumer, listener `ack-mode: record`), plus admin timeouts and `modify-topic-configs: false`.
  - `KAFKA_BOOTSTRAP_SERVERS` is a required placeholder. The local profile sets it to `localhost:9092` and `KAFKA_PROVISION_TOPICS=true`.
- **`infrastructure/KafkaTopicsConfig`** in each service: a `NewTopic` from the service's `TopicSpec` (payment → `payment.events`, merchant → `merchant.events`). It's active only when `paystream.kafka.provision-topics=true`.
- **`paystream-test-support`: `kafka/EventRoundTrip`**, the broker half of the round-trip check, shared by both services. It asserts:
  - the topic was provisioned as specified;
  - the contracted client settings;
  - every released sample survives the broker (key, value and headers);
  - ordering per key.

  Kafka and event-contracts are `optional` dependencies, so the gateway doesn't inherit them.
- **Tests:**
  - `EventRoundTripIT` in both services: Testcontainers Kafka, each service's own Spring beans.
  - `KafkaTopicsConfigTest` in both services: no Docker; loads the real `application.yml`.
- **E2E:** `scripts/e2e/phase-05.sh` (`make e2e`), checked against the 3-broker Compose cluster and written to adapt to lite mode. The Phase 4 E2E moved to `make e2e-04`.
- **Learning doc:** `docs/learning/phase-05-concepts.md`, 12 lessons plus 5 self-check questions.

### 13.2 Changes from the design (and why)

| Design said | Implemented | Why |
|---|---|---|
| RF / `min.insync.replicas` from service config (`1/1` lite, `3/2` full) | **Broker defaults** unless `KAFKA_TOPIC_REPLICATION_FACTOR` / `KAFKA_TOPIC_MIN_INSYNC_REPLICAS` are set | Compose already sets `default.replication.factor` and `min.insync.replicas` correctly for each mode (1/1 lite, 3/2 full), and a service can't know which mode it's running against. One less setting to get wrong locally. Production sets them explicitly (IaC) |
| Shared round-trip test code: unspecified | `EventRoundTrip` helper (composition), not an abstract base class | Each service's IT already extends its own base (MySQL, Redis, passports), and Java allows only one superclass |
| "Kafka down at start: service starts" | Same, and **measured**: provisioning adds about **7 s** to startup when the broker is unreachable (5 s admin operation timeout + 2 s close timeout). `KafkaTopicsConfigTest` keeps it under 15 s | Without explicit timeouts, the admin client's defaults would block startup much longer |
| E2E: sample "consumed byte-identical" | Byte-identical for the sample **as one line**, because the console producer is line-based. The value is still valid JSON; this run's marker goes in `correlation_id` | Lets the E2E use only Kafka's own tools on the read side |
| — | E2E also stops one broker of three: `acks=all` still succeeds; 12 partitions report under-replicated; all are back in sync after restart | Shows `min.insync.replicas=2` doing its job on real brokers |

### 13.3 Evidence

| Check | Result |
|---|---|
| Full build `./mvnw clean spotless:check verify` | ✅ **551 tests** (535 + 16), 0 failures |
| `EventRoundTripIT`, payment-service | ✅ 4/4: topic has 12 partitions, `delete`, 7 d; contracted settings; 3 payment samples survive the broker (key, value, headers); 100 events for one payment arrive on one partition in order |
| `EventRoundTripIT`, merchant-service | ✅ 4/4: topic has 3 partitions; 3 merchant samples survive; 100 key events (50 keys × created+revoked) of one merchant arrive in order |
| `KafkaTopicsConfigTest` × 2 | ✅ 4/4 each: broker down → starts in about 7 s; off by default; broker-default RF; explicit RF 3 / ISR 2 applied |
| E2E `scripts/e2e/phase-05.sh` on the 3-broker cluster | ✅ **18/18**: both topics RF 3, `min.insync.replicas=2`, `delete`, 7 d, partitions 12/3; console-tool round trip byte-identical, keyed, same partition, in order; `kafka-3` stopped → `acks=all` succeeds, 12 under-replicated partitions, back in sync after restart |
| Phase 4 E2E (regression) | ✅ **18/18**. The Phase 4 doc said "19/19"; the script has 18 checks, so that was my miscount. Corrected in the Phase 4 doc and `PROGRESS.md` |
| Exit criteria | ✅ **Round-trip** (library: `CodecRoundTripTest`; broker: `EventRoundTripIT` + E2E) · ✅ **Schema-compat** (5a) |

**Mutation checks (5b):**

| Mutation | Caught by |
|---|---|
| MB1 provisioning switched off in the IT | `paymentServiceProvisionsItsTopicAsSpecified` |
| MB2 `acks: 1` | 1 failure + 2 errors: Kafka **refuses to create** an idempotent producer without `acks=all` (`ConfigException`), and the settings test fails |
| MB3 Spring's JSON value serializer instead of byte arrays | 3 failures (settings, samples, ordering) |
| MB4 `retention.ms` not set on the topic | `KafkaTopicsConfigTest`. The broker IT alone would **not** catch it: the broker default retention is also 7 days. That's why the unit test checks the requested config, not just the result |

**A bug in my own E2E, found and fixed:** the first run reported `retention.ms=86400000`. `grep 'retention.ms='` also matches `delete.retention.ms` (the tombstone retention, 1 day), which sorts first. The pattern is now anchored. The topics were right all along: `kafka-configs --describe` shows `retention.ms=604800000` as a `DYNAMIC_TOPIC_CONFIG`.

### 13.4 Known limitations

- **Two brokers down** isn't exercised. In our KRaft setup every broker is also a controller, so losing two of three loses the controller quorum, and the symptom is producer timeouts rather than a clean `NotEnoughReplicas`. Phase 14 covers broker failure scenarios with dedicated tooling.
- No Kafka health indicator or consumer-lag metric yet: nothing consumes. Both arrive with the first consumers (Phase 6) and dashboards (Phase 18).
- `KafkaTopicsConfig` is duplicated in the two services (about 20 lines). The outbox starter (Phase 6) will absorb it.
- Nothing publishes from business code. That's by design (§2.9) until the outbox.
