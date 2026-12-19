# Phase 12: CQRS & reporting (payment history, merchant summaries, rebuildable projections)

| | |
|---|---|
| **Status** | Design **in review**: decisions P12-1..12 (§11) wait for approval. No code yet |
| **Branch** | `phase/12-cqrs-reporting` (design) |
| **Blueprint sections** | FR-7, FR-9, §2 consistency table ("reports/history: eventual, seconds"), §5 service table (reporting-service), §7 reporting_db, §8 topics, §9.3 replay & recovery, §13.4 read replicas, §14.3 "Reporting down", §19.2 row 12, ADR-006, D-1 |
| **Exit criteria (blueprint §19.2)** | **A projection rebuild produces identical results; a lag metric is exposed.** |
| **Planned PRs** | **12a** reporting-service: module, schema, event archive + inbox, the projector for `payment.events` and `ledger.events`, the `payment.created` r2 revision, lag metrics · **12b** the read API: `GET /v1/payments` (history, filters, cursor pagination) and `GET /v1/reports/summary` (per-time-zone days), gateway routes, `EXPLAIN` tests · **12c** rebuild and verify (shadow tables, compare, swap), E2E `scripts/e2e/phase-12.sh`, learning doc |
| **Headline challenges** | (1) **Do we need an 8th service at all?** The blueprint itself says a read replica would do at 1M payers (§2.1). (2) **"Rebuild by replaying Kafka from the earliest offset" stops working after 7 days**, because every topic keeps events for 7 days (§2.4). (3) **A "day" is not a UTC day** for a merchant in India (+05:30), and a fixed per-merchant zone needs a rebuild whenever it changes (§2.5). (4) **Counters are not idempotent**: `count = count + 1` applied twice is wrong, and a replay applies every event again (§2.6). (5) **The events don't carry what history needs**: no description, no merchant reference (§2.7) |

---

## 1. Business problem

A merchant has two questions that the platform cannot answer today:

- **"Show me my payments."** The only read is `GET /v1/payments/{id}`. A merchant who wants "yesterday's failed payments" or "the payment for order #1234" has no way to find them. A dashboard with a list needs a **search with filters and pages**.
- **"How did I do this week?"** How much was captured each day, how many authorizations succeeded, how much was refunded, how much we kept in fees. Today the answer is spread over three databases: payments in `payment_db`, fees in `ledger_db`, refunds in both.

Why not just add `GET /v1/payments?status=…` to payment-service?

- **Paystream example.** A merchant's finance team opens the dashboard at 10:00 and asks for "last 90 days, per day". That is a `GROUP BY` over 90 days of payments.
- **In simple words.** The kitchen (payment-service) should cook orders, not also count every plate sold this quarter while the lunch rush is on.
- **The concept.** The write model is shaped for **commands**: one row per payment, locked and updated by the saga. Reports and searches want **other shapes**: rows per merchant and day, indexes per filter. Running them on the write database competes with the hot path for buffer pool, I/O and locks. **CQRS** (Command Query Responsibility Segregation) gives the reads their own model, fed by the events the write side already publishes.
- **Ohh, so this is that.** The `payments` table is the kitchen's order book; the read model is the restaurant's sales report, rebuilt from the receipts.

The price is **eventual consistency**: a payment created a second ago may not be in the list yet. The blueprint accepts this for history and reports ("seconds"), and keeps `GET /v1/payments/{id}` on payment-service's primary, where the status is always current.

### 1.1 What Phase 12 delivers

- **History:** `GET /v1/payments` with filters (status, currency, created from/to, merchant reference) and cursor pagination, served from a read model.
- **Summary:** `GET /v1/reports/summary?from&to&granularity=day&timezone=…`: per day and currency, payments created, authorization success rate, captured volume, refunds, fees, net.
- **Rebuild and verify:** an operator can rebuild both projections from the beginning and **prove** they match the live ones (the exit criterion), and swap them in.
- **Lag:** how far behind the read side is, in records and in seconds.

Out of scope:
- Full-text search on descriptions (OpenSearch: rejected in ADR-006).
- CSV exports, scheduled reports, settlement reports (a payout feature this platform doesn't have).
- Operator (cross-merchant) dashboards: Phase 18 uses Grafana for those.

---

## 2. System design

```mermaid
flowchart LR
    subgraph write side
        PS["payment-service<br/>payments (primary)"]
        LS["ledger-service<br/>journal"]
    end
    PE[["paystream.payment.events.v1<br/>(12 partitions, key payment_id)"]]
    LE[["paystream.ledger.events.v1<br/>(6 partitions, key payment_id)"]]
    PS -- outbox --> PE
    LS -- outbox --> LE
    subgraph reporting-service
        C["consumer<br/>(group reporting)"]
        A[("event_log<br/>archive + inbox")]
        P["projector<br/>(pure rules)"]
        RM[("payment_read_model")]
        ST[("merchant_stats_15m")]
        API["GET /v1/payments<br/>GET /v1/reports/summary"]
    end
    PE --> C
    LE --> C
    C -- "1 transaction:<br/>insert event (dedupe) + apply" --> A
    C --> P
    P --> RM
    P --> ST
    GW["api-gateway"] -- "GET /v1/payments<br/>GET /v1/reports/**" --> API
    GW -- "GET /v1/payments/{id}" --> PS
    API --> RM
    API --> ST
```

One consumer reads two topics. For every event, **one database transaction**:
1. inserts the raw event into `event_log` (primary key `event_id`; a duplicate insert means "already applied": skip, commit);
2. applies it to `payment_read_model` and `merchant_stats_15m`.

The projector is pure code (event in, row changes out). The same projector serves the live consumer and the rebuild (§2.4).

### 2.1 Challenge: an 8th service, or not? (P12-1)

The brief says "do not introduce unnecessary microservices". The blueprint's own ADR-006 admits: "at 1M payers a read replica would suffice", and D-1 offers "start reporting as a read replica". So this phase has to earn its service.

| Option | What it gives | What it can't do |
|---|---|---|
| **(a) MySQL read replica of `payment_db`** | History search without loading the primary. Zero new code paths for writes | **Fees live in `ledger_db`**, a different database (database per service, Phase 1). A replica of `payment_db` can't join them. Daily sums would run `GROUP BY` over 90 days of raw payments on every dashboard load. The replica has the write model's indexes, unless we add indexes that only exist on the replica (drift) |
| **(b) A read-model module inside payment-service** | No new deployable | payment-service would consume `ledger.events` to learn fees: the payment owner now depends on the ledger's events for something that isn't payment logic. Report queries share payment-service's pool and CPU: a heavy dashboard can slow confirms. **Phase 11 just built shedding to protect that path** |
| **(c) reporting-service with its own `reporting_db`** (blueprint) | Combines payment and ledger events; read shapes and indexes of its own; reporting outage → history 503, payments unaffected (§14.3); can be scaled or turned off alone | One more deployable, schema and consumer group to run |

**Recommendation: (c).** The deciding fact is that the summary needs data owned by **two** services (payments and fees), so either something joins across databases at query time, or something keeps a combined copy. A combined copy fed by events is exactly what CQRS is. We keep it small: one consumer, two tables plus the archive, two endpoints, no Redis, no outbox (it publishes nothing).

- **In simple words.** If the report only needed the order book, a photocopy (replica) would do. It also needs the accountant's fee book, so someone has to keep a combined notebook.
- **Ohh, so this is that.** A read replica copies **one** database. A projection can **merge many** streams into the shape the reader wants.

### 2.2 What the read side consumes (blueprint correction)

The blueprint lists "all domain events", including `reconciliation.events` and `merchant.events`. We need only two topics:

| Topic | Events used | For |
|---|---|---|
| `paystream.payment.events.v1` | `payment.created`, `…authorization_pending`, `…authorized`, `…declined`, `…failed`, `…outcome_unknown`, `…capture_pending`, `…captured`, `…capture_failed`, `…capture_unknown`, `…cancelled`, `…expired`, `refund.created`, `refund.succeeded`, `refund.failed` | status, amounts, timestamps; counts and volumes |
| `paystream.ledger.events.v1` | `ledger.entry_posted` (r2: `fee`, `net`, `entry_type`, `effective_at`) | fees and net per payment and per day |

Not consumed:
- `reconciliation.events`: when reconciliation resolves an outcome, payment-service applies it and publishes the normal payment event (`payment.authorized`, `refund.succeeded`, …, Phase 9d). Reading both would count it twice.
- `merchant.events`: the API takes the merchant id from the gateway's passport (Phase 2). Nothing in a report needs the merchant's name.

Unknown event types are archived and ignored by the projector (forward compatibility, Phase 5 rules).

### 2.3 The read model: one row per payment, merged safely

`payment_read_model` holds what the list shows: id, status, amounts, currency, method, card brand/last4, references, timestamps, fee, net.

Ordering facts we rely on (from earlier phases):
- `payment.events` is keyed by `payment_id`, and payment-service's relay has one leader (Phase 6), so the events of one payment arrive **in the order they were committed**, on one partition, to one consumer thread.
- Every payment event carries `aggregate_version`, a per-payment sequence (envelope, Phase 5).

What can still break the order:
- a record sent to the DLT and replayed later (Phase 7);
- `refund.*` events: their aggregate is the **refund**, so their `aggregate_version` counts refund changes, not payment changes;
- `ledger.entry_posted` is on **another topic**: no ordering against payment events at all.

So each field gets a merge rule that gives the same row **whatever the order** (P12-4):

| Fields | Source | Rule |
|---|---|---|
| status, `status_version` | payment events | apply if `aggregate_version > status_version` (the blueprint's `last_event_version` guard), **except** that `CAPTURED` never replaces `PARTIALLY_REFUNDED` or `REFUNDED` |
| `created_at`, `capture_method`, `payment_method_type`, references, description | `payment.created` | fill if empty (a stub row may exist when a later event arrived first) |
| `amount_authorized`, `amount_captured`, `card_*`, `authorized_at`, `captured_at`, … | their events | take the event's value (each field is written by one event type only) |
| `amount_refunded` | `refund.succeeded.amount_refunded` (the payment's running total after this refund) | `GREATEST(current, event)`: refunds only ever grow |
| status after a refund | `refund.succeeded.payment_status` | apply when `amount_refunded` grew (a refund exists only after a capture, and nothing but refunds follows a capture) |
| `fee_amount`, `net_amount` | `ledger.entry_posted` | added per journal entry; each event applied once (`event_log` dedupe) |

- **Paystream example.** t0: `payment.captured` (version 6) fails on a reporting DB blip and goes to the DLT. The row still says `CAPTURE_PENDING`, version 5. t1: `refund.succeeded` arrives with `amount_refunded` 2000 → `amount_refunded` grows 0 → 2000, so the status becomes `PARTIALLY_REFUNDED`. t2: the DLT record is replayed. A plain version guard says "6 > 5, apply" and would set the status back to `CAPTURED`: wrong. With the rule: the captured fields are filled and `status_version` becomes 6, but `CAPTURED` doesn't replace `PARTIALLY_REFUNDED`.
- **The concept.** After a capture the statuses form a ladder, `CAPTURED < PARTIALLY_REFUNDED < REFUNDED`, decided by `amount_refunded`, not by arrival order. 12a tests every permutation and duplication of a payment's events (jqwik) and asserts one final row.
- **Ohh, so this is that.** A version guard is a "last writer wins, by version". It only works when one sequence orders everything. When two sequences meet (payment and refund), you need a merge rule that doesn't care about order: a **CRDT-style** max or a lattice.

### 2.4 Challenge: "rebuild from the earliest offset" only reaches back 7 days (P12-2)

The blueprint's recovery plan: "Projections can be fully rebuilt by resetting the consumer-group offset to the earliest offset into an empty table." Every topic keeps **7 days** (§8). So on day 8:

- t0 (day 1): payment P created and captured; reporting projects it.
- t1 (day 8): Kafka deletes the segment holding P's events.
- t2 (day 9): we reset offsets and rebuild. **P is gone** from history and from day 1's totals. "Identical results" fails, and nobody notices until a merchant does.

| Option | Cost | Verdict |
|---|---|---|
| (a) Retention "forever" on `payment.events` and `ledger.events` | Broker disk grows forever; MSK Serverless/tiered storage costs in Phase 17; every new consumer group could read years of data by mistake | rejected for now |
| (b) Rebuild from the sources of truth (export from `payment_db` and `ledger_db`) | Needs export APIs on two services, and they hold **current state**, not the events (ADR-007: no event sourcing): the per-day history of *when* things happened is partly lost (e.g. the status history is there, fee entries are there, but the export must re-create events) | rejected: a second code path that must match the live one |
| **(c) reporting-service archives every event it receives** (`event_log`, raw envelope bytes) and rebuilds from **its own archive**, in arrival order | ~1 KB per event (blueprint §3.4 sizing) in `reporting_db`; the archive is also the inbox (same primary key), so it costs one row we needed anyway | **recommended** |

With (c), the archive *is* the replayable log, kept as long as we keep the database (backups are Phase 17). Kafka replay remains a second path while events are younger than 7 days, and the 12c IT checks both give the same result.

Limits we document (not fix):
- The archive starts when reporting-service first runs. Payments older than Kafka's 7 days at that moment are never in history. Paystream has no production data yet; a real migration would need a one-off export (option b) once.
- Archive purge/tiering (e.g. to S3 after 13 months) is a Phase 17/18 decision. Without it the table grows by ~8 events per payment.

- **In simple words.** Kafka is a mailbox that empties itself after a week. If you want to re-read last month's letters, keep a copy of each letter when it arrives.
- **Ohh, so this is that.** "Replay to rebuild" needs a log that is **at least as long as the history you want to rebuild**. Retention is a product decision, not a Kafka default.

### 2.5 Challenge: whose "day"? (P12-3)

A merchant in Bengaluru asks for "Monday". Monday in India runs from **Sunday 18:30 UTC to Monday 18:30 UTC**. A table with UTC-day rows (`merchant_daily_stats`, blueprint) gives the wrong numbers for every merchant outside UTC, and the half-hour offset means even hourly UTC rows can't be added up into an Indian day. (After the Phase 11 `SagaSchedulerIT` bug, we know how real +05:30 is.)

| Option | Problem |
|---|---|
| (a) UTC days only | Wrong for every non-UTC merchant |
| (b) One time zone per merchant, buckets computed at write time | Merchants have a country, not a zone (India has one zone; the US has six). Changing the zone means rebuilding the merchant's stats. Two users of one merchant in different zones can't both be served |
| **(c) 15-minute UTC buckets; the API adds them into days of any IANA zone at query time** | More rows: at most 96 per merchant, livemode and currency per day, and only for quarters with activity |

**Recommendation: (c).** Every real-world UTC offset is a multiple of 15 minutes (+05:30 India, +05:45 Nepal, +08:45 Eucla), so 15-minute buckets add up exactly into any zone's day, including DST days of 23 or 25 hours. The API takes `timezone=Asia/Kolkata` (default `UTC`) and converts each requested day to a UTC range.

Range limit: a day-granularity query may cover at most **93 days** (≤ 8,928 bucket rows per currency). Longer ranges and month granularity are a later change (a daily rollup per zone, or month rows in UTC), listed in §9.

- **Ohh, so this is that.** Store facts in the **finest unit that every reader can combine** (UTC, 15 minutes); apply the reader's calendar at **read time**.

### 2.6 Challenge: counting each event exactly once, including on rebuild (P12-4)

`captured_amount = captured_amount + 5000` is not idempotent. Kafka delivers at least once; the outbox can publish twice (Phase 6); the DLT can replay.

- The `event_log` insert and the counter updates are in **one transaction**. A duplicate `event_id` fails the insert, so the transaction applies nothing (the inbox pattern, Phase 7).
- Each metric is bucketed by the **business time inside the event**, never by arrival time: `payment.captured.captured_at`, `refund.succeeded.succeeded_at`, `ledger.entry_posted.effective_at`. A replay next month puts every count back into the same quarter-hour.
- Sums commute, so the order across payments doesn't matter. That makes the stats deterministic under rebuild.

Metrics per bucket `(merchant_id, livemode, currency, bucket_start)`:

| Column | Incremented by | Bucket time |
|---|---|---|
| `created_count` | `payment.created` | `created_at` |
| `authorized_count` | `payment.authorized` | `authorized_at` |
| `declined_count` | `payment.declined` | `declined_at` |
| `failed_count` | `payment.failed` | `failed_at` |
| `captured_count`, `captured_amount` | `payment.captured` (`amount_captured`) | `captured_at` |
| `refunded_count`, `refunded_amount` | `refund.succeeded` (`amount`) | `succeeded_at` |
| `fee_amount` | `ledger.entry_posted` (`fee`; refunds return no fee: Phase 9 posting rules) | `effective_at` |

Derived at query time:
- **authorization success rate** = authorized ÷ (authorized + declined + failed). `OUTCOME_UNKNOWN` is not an outcome; when reconciliation resolves it, the resulting `payment.authorized`/`failed` counts in the quarter it happened.
- **net** = captured − refunded − fees (the merchant's view, matching the ledger's payable movement).

Amounts are never added across currencies: the summary has one series per currency.

### 2.7 Challenge: the events don't carry what history needs (P12-5)

A merchant searches by **their own order id** (`merchant_reference`) and reads the **description** in the list. `payment.created` v1 has neither (it has amount, currency, method, capture method, expiry). The read model can't show what it never received.

| Option | Verdict |
|---|---|
| reporting-service calls payment-service for each new payment | sync coupling on the event path; payment-service down → projection stuck; rejected |
| **Revision r2 of `payment.created` v1** adding optional `merchant_reference`, `description`, `customer_reference` | additive, allowed by the Phase 5 compatibility rules (consumers ignore unknown fields; the field is optional so r1 events still validate) — **recommended** |
| put `metadata` in the event too | free-form JSON a merchant may fill with personal data; it would spread to every consumer and to the archive. It stays on `GET /v1/payments/{id}` only — **rejected** |

The public webhook mapper (Phase 10) is not changed: public events keep their current shape.

### 2.8 Eventual consistency, as the client sees it (P12-6)

- t0: client `POST /v1/payments` → 201 `pay_…`.
- t0 + 20 ms: client `GET /v1/payments?limit=20` → **may not list it yet**.
- t0 + ~1 s (normal lag): listed.

Rules:
- `GET /v1/payments/{id}` stays on payment-service (blueprint §13.4: never read-after-write from a replica or projection). The gateway routes the collection to reporting and the item to payment-service.
- The list's documentation says it is eventually consistent and names the lag metric.
- A status in the list may be older than the one from `GET /v1/payments/{id}`. The item endpoint wins.

### 2.9 Lag: how far behind are we? (P12-7)

Two numbers, because each lies alone:

| Metric | Meaning | Where it lies |
|---|---|---|
| `kafka_consumer_fetch_manager_records_lag_max{client_id=…}` (Micrometer's built-in Kafka binder) | records not yet read, per partition | doesn't say how *old* they are; 0 when the consumer is dead and its metrics disappear |
| `paystream_projection_event_age_seconds` (histogram: apply time − `occurred_at`) | how old events are when applied | silent when no events arrive |
| `paystream_projection_last_applied_timestamp_seconds` (gauge) | when we last applied anything | with the two above, tells "idle" from "stuck" |

Alert rules (lag > 60 s for 5 min with records waiting) are Phase 18.

### 2.10 Rebuild and verify (P12-8, the exit criterion)

An operator calls, on the **management port** (like reconciliation's ops endpoint, Phase 9c: never routed by the gateway; operator authentication is Phase 13):

- `POST /actuator/projections {"action":"verify"}`
  1. pauses the consumer (Spring Kafka `pause()`), waits for in-flight records, records `S = max(event_log.seq)`;
  2. rebuilds into **shadow tables** (`payment_read_model_rebuild`, `merchant_stats_15m_rebuild`) by replaying `event_log` rows `seq ≤ S` in `seq` order through the same projector;
  3. compares shadow and live (row counts + an ordered checksum of every column) and returns the differences (first 100);
  4. resumes the consumer.
- `POST /actuator/projections {"action":"rebuild"}`: steps 1–2 without pausing for the bulk replay (pause only for the tail `S..max`), then `RENAME TABLE live TO old, rebuild TO live` (atomic in MySQL), drop `old`, resume.

Why replay in `seq` order is deterministic:
- within a payment, `seq` is the order the consumer applied the events, which is the partition order;
- across payments, the merge rules and the sums commute (§2.3, §2.6).

12c's IT: generate a few hundred payments with refunds, duplicates, a DLT-replayed record and out-of-order ledger events, then
- `verify` → zero differences;
- a **second reporting instance with an empty database and a new consumer group** reads Kafka from the earliest offset → the same checksum (the blueprint's path, while events are < 7 days old).

- **Ohh, so this is that.** A projection is a **cache with a recipe**. If you can't throw it away and cook it again to the same result, it isn't a projection, it's a second source of truth.

### 2.11 Reporting down (P12-9)

| Failure | Behaviour |
|---|---|
| reporting-service down | gateway breaker for the reporting route (Phase 11, P11-9) → 503 `Retry-After: 5`; payments, `GET /v1/payments/{id}` unaffected |
| `reporting_db` down | 503 + `Retry-After: 1` (common handler, P11-7); consumer retries with back-off (`TemporaryFailures`, Phase 11c); events wait in Kafka |
| poison event (fails the schema/projector) | reporting's own DLT at once, as ledger does (database trouble is retried without limit, anything else is not, Phase 11c); `verify` will report the payment as different until it is replayed |
| reporting down > 7 days | events older than 7 days are lost to reporting (Kafka retention). Documented, alert in Phase 18 |

---

## 3. Technology choices

| Need | Choice | Why / rejected |
|---|---|---|
| Read store | **MySQL 8.4** (`reporting_db`), JdbcTemplate | Same engine and operations as the other services; keyset pagination and `INSERT … ON DUPLICATE KEY UPDATE` cover everything. OpenSearch (full-text) and ClickHouse (analytics) rejected: more infrastructure for a need we don't have |
| Consumer | spring-kafka, the common error handler (Phase 11c), DLT | as in ledger/recon |
| Inbox | the event archive *is* the inbox (`event_log.event_id` PK); not `paystream-inbox`'s table | one row instead of two per event; the library's table has no payload |
| Time zones | `java.time.ZoneId` (IANA tzdb in the JDK) | — |
| Rebuild | our code; Spring Kafka `MessageListenerContainer.pause()` | Kafka Streams state stores rejected: a second runtime for two tables |

---

## 4. Database design (`reporting_db`, migrations V1–V3 in 12a)

```sql
-- V2: the archive and inbox. seq gives the replay order.
CREATE TABLE event_log (
  seq              BIGINT       NOT NULL AUTO_INCREMENT,
  event_id         BINARY(16)   NOT NULL,
  topic            VARCHAR(64)  NOT NULL,
  kafka_partition  INT          NOT NULL,
  kafka_offset     BIGINT       NOT NULL,
  event_type       VARCHAR(64)  NOT NULL,
  aggregate_id     BINARY(16)   NOT NULL,
  merchant_id      BINARY(16)   NOT NULL,
  occurred_at      DATETIME(6)  NOT NULL,
  received_at      DATETIME(6)  NOT NULL,
  payload          MEDIUMBLOB   NOT NULL,   -- the envelope bytes exactly as received
  PRIMARY KEY (seq),
  UNIQUE KEY uk_event_id (event_id)
) ENGINE=InnoDB;

-- V3: the projections
CREATE TABLE payment_read_model (
  payment_id          BINARY(16)   NOT NULL,
  merchant_id         BINARY(16)   NOT NULL,
  livemode            BOOLEAN      NOT NULL,
  status              VARCHAR(32)  NULL,      -- NULL only while a stub waits for its first payment event
  status_version      INT          NOT NULL DEFAULT 0,
  amount              BIGINT       NULL,
  currency            CHAR(3)      NULL,
  amount_authorized / amount_captured / amount_refunded  BIGINT NOT NULL DEFAULT 0,
  fee_amount / net_amount                                 BIGINT NOT NULL DEFAULT 0,
  capture_method, payment_method_type, card_brand, card_last4,
  merchant_reference VARCHAR(64) NULL, description VARCHAR(255) NULL, customer_reference VARCHAR(64) NULL,
  failure_code        VARCHAR(48)  NULL,
  created_at          DATETIME(6)  NULL,
  authorized_at / captured_at / closed_at   DATETIME(6) NULL,
  updated_at          DATETIME(6)  NOT NULL,
  PRIMARY KEY (payment_id),
  KEY idx_prm_list    (merchant_id, livemode, created_at DESC, payment_id DESC),
  KEY idx_prm_status  (merchant_id, livemode, status, created_at DESC, payment_id DESC),
  KEY idx_prm_ref     (merchant_id, livemode, merchant_reference)
) ENGINE=InnoDB;

CREATE TABLE merchant_stats_15m (
  merchant_id      BINARY(16)  NOT NULL,
  livemode         BOOLEAN     NOT NULL,
  currency         CHAR(3)     NOT NULL,
  bucket_start     DATETIME    NOT NULL,      -- UTC, minute in (0, 15, 30, 45)
  created_count, authorized_count, declined_count, failed_count,
  captured_count, refunded_count          INT    NOT NULL DEFAULT 0,
  captured_amount, refunded_amount, fee_amount  BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (merchant_id, livemode, currency, bucket_start)
) ENGINE=InnoDB;
```

(The column lists with `/` are shorthand in this design; 12a writes them out.)

- The list query `WHERE merchant_id=? AND livemode=? [AND status=?] AND (created_at, payment_id) < (?, ?) ORDER BY created_at DESC, payment_id DESC LIMIT ?` uses `idx_prm_list` or `idx_prm_status` with no filesort. 12b checks both with `EXPLAIN` in a test (blueprint §13.4 asks for it in Phase 12).
- The currency filter is applied on top of these indexes (few currencies per merchant); `created_at` from/to bound the range.
- Users: `reporting_migrator` (DDL), `reporting_app` (DML on the three tables; `event_log`: `INSERT, SELECT` only, so the app can't rewrite history). 12a adds a grants IT like ledger's.

---

## 5. Contracts

### 5.1 API (12b; through the gateway, passport auth, merchant from the passport)

`GET /v1/payments?status=&currency=&created_gte=&created_lt=&merchant_reference=&limit=20&cursor=`

```json
{
  "object": "list",
  "data": [ { "id": "pay_…", "status": "CAPTURED", "amount": 5000, "currency": "INR",
              "amount_captured": 5000, "amount_refunded": 0, "fee": 100, "net": 4900,
              "card_brand": "visa", "card_last4": "4242", "merchant_reference": "order-1234",
              "description": "…", "created_at": "…", "captured_at": "…" } ],
  "has_more": true,
  "next_cursor": "eyJ…"
}
```

- `limit` 1–100 (default 20). The cursor is opaque (base64url of `created_at`, `payment_id` and a hash of the filters). A cursor used with different filters → 400 `invalid_cursor`.
- Errors: 400 `validation_failed` (bad status, currency, date order), 400 `invalid_cursor`, 503.

`GET /v1/reports/summary?from=2026-12-01&to=2026-12-07&granularity=day&timezone=Asia/Kolkata`

```json
{
  "object": "report.summary", "timezone": "Asia/Kolkata", "granularity": "day",
  "from": "2026-12-01", "to": "2026-12-07",
  "series": [ { "currency": "INR", "days": [ { "date": "2026-12-01", "payments_created": 120,
       "authorizations_succeeded": 110, "authorizations_failed": 8, "authorization_success_rate": 0.9322,
       "captured_count": 104, "captured_amount": 5200000, "refunded_count": 3, "refunded_amount": 60000,
       "fee_amount": 104000, "net_amount": 5036000 } ] } ]
}
```

- `from`/`to` are inclusive local dates; at most 93 days; `granularity` only `day` in Phase 12; unknown zone → 400.
- Days with no activity appear with zeros (a chart needs every day).
- `authorization_success_rate` is `null` when there were no outcomes that day (not 0).

### 5.2 Events

- `payment.created` v1 **r2**: adds optional `merchant_reference`, `description`, `customer_reference` (§2.7). payment-service fills them from the payment. A contract test proves r1 consumers still accept r2 and r2 consumers accept r1.
- No new topics; reporting publishes nothing.

### 5.3 Metrics and configuration

- Metrics: §2.9, plus `paystream_projection_applied_total{event_type}`, `…_skipped_total{reason=duplicate|unknown_type}`.
- Configuration: `paystream.reporting.summary.max-days` (93), `paystream.reporting.list.max-limit` (100), consumer concurrency (default 3), `SHUTDOWN_DRAIN_DELAY` as every service.
- Ports: `SERVER_PORT` 8087, `MANAGEMENT_PORT` 8187.

---

## 6. Flows

### 6.1 A payment's life, as reporting sees it

1. `payment.created` (v1) → archive; read-model row inserted (status `CREATED`); stats `created_count +1` in the quarter of `created_at`.
2. `payment.authorized` (v3) → status `AUTHORIZED`, card brand/last4; `authorized_count +1`.
3. `payment.captured` (v5) → `CAPTURED`, `amount_captured`; `captured_count +1`, `captured_amount +5000`.
4. `ledger.entry_posted` (other topic, any time) → row `fee +100`, `net +4900`; stats `fee_amount +100` in the quarter of `effective_at`.
5. `refund.succeeded` (`amount_refunded` 2000) → `PARTIALLY_REFUNDED`; `refunded_count +1`, `refunded_amount +2000`.
6. The same `payment.captured` delivered again → `event_id` exists → nothing.

### 6.2 Rebuild (12c)

Operator: `verify` → "0 differences, 41,280 events, 2.3 s" → `rebuild` (if the projector changed, e.g. a new column) → swap → `verify` again.

---

## 7. Code structure

```
services/reporting-service/
  src/main/java/com/paystream/reporting/
    ReportingApplication.java
    messaging/      ReportingConsumer, KafkaConfig (error handler as Phase 11c)
    archive/        EventArchive (insert-or-skip, read by seq)
    projection/     Projector (pure: event → changes), PaymentRowMerge, StatsBucket, ProjectionStore (JDBC)
    query/          PaymentHistoryQuery, Cursor, SummaryQuery, LocalDayRanges   (business logic here, not in controllers)
    api/            PaymentHistoryController, ReportController (thin), DTOs
    ops/            ProjectionsEndpoint (verify, rebuild; management port)
  src/main/resources/db/migration/V1__baseline.sql, V2__event_log.sql, V3__projections.sql
deploy/: Compose service, MySQL user/grants, gateway routes
```

---

## 8. Test plan

Unit:
- `Projector`: every event type → expected row changes.
- **Order independence (jqwik):** for generated payment histories (authorize, capture, partial refunds, ledger entries), every permutation and every duplication of the events gives the same read-model row and the same stats. This is the core property behind "identical results".
- `LocalDayRanges`: India (+05:30), Nepal (+05:45), New York on the DST change days (23 h, 25 h), UTC; each day = a whole number of 15-min buckets.
- `Cursor`: round trip; tampered or foreign-filter cursor rejected.
- Success-rate `null` on no outcomes; net arithmetic.

Integration (Testcontainers MySQL + Kafka):

| # | Scenario | Expected | PR |
|---|---|---|---|
| F12-a | the same event delivered 3 times | applied once (archive 1 row, counters once) | 12a |
| F12-b | `payment.captured` sent to the DLT, a refund applied, the DLT record replayed | final status `PARTIALLY_REFUNDED`, captured fields filled | 12a |
| F12-c | `ledger.entry_posted` before `payment.created` | stub row, then complete; fee correct | 12a |
| F12-d | `reporting_db` down during consumption (Toxiproxy) | retried, nothing lost, nothing doubled (as F11-n) | 12a |
| F12-e | an r1 `payment.created` (no references) | row with null references | 12a |
| F12-f | list: 250 payments, pages of 20, payments inserted while paging | no duplicates, no gaps in the original set; `EXPLAIN` shows the index, no filesort | 12b |
| F12-g | summary for an IST merchant across midnight IST | a payment at 18:40 UTC counts on the next local day | 12b |
| F12-h | reporting-service stopped | gateway 503 for `/v1/payments` (list); `GET /v1/payments/{id}` and `POST` work | 12b |
| F12-i | **verify after a mixed workload** | 0 differences (**exit criterion**) | 12c |
| F12-j | **Kafka replay into an empty database (new group, earliest)** | same checksum as live (**exit criterion**) | 12c |
| F12-k | rebuild with the consumer under load | swap atomic; no events lost across the swap (counts before + during = after) | 12c |
| F12-l | lag metrics | records lag and event age exposed on `/actuator/prometheus`; age grows while the consumer is paused (**exit criterion**) | 12a/12c |

Grants IT (`reporting_app` can't `UPDATE`/`DELETE` `event_log`). Mutation testing on the merge rules and the bucket arithmetic, as in earlier phases.

E2E `scripts/e2e/phase-12.sh` (12c, Compose): create payments (some declined, captured, refunded) → poll the list until they appear (prints the observed lag) → summary for today in UTC and Asia/Kolkata matches what the script created → `verify` reports 0 differences → stop reporting-service: list 503, payments still accepted → start: catches up.

---

## 9. Failure scenarios and limits

| # | Scenario | Behaviour | Test |
|---|---|---|---|
| F12-a/b/c | duplicates, DLT replay, cross-topic order | merge rules give one answer | IT + property |
| F12-d | reporting DB blip | retry, exactly once | IT |
| F12-h | reporting down | list/summary 503; payments unaffected | IT, E2E |
| F12-i/j | rebuild | identical | IT, E2E |
| — | reporting down > 7 days | missed events (Kafka retention) | documented |
| — | a just-created payment missing from the list | by design (eventual); `GET /{id}` is current | E2E prints the lag |
| **Limits** | history starts at the archive's first day (no backfill) · archive grows without purge until Phase 17/18 · summary ≤ 93 days, day granularity only · no full-text search · lag numbers are from local runs, not load tests (Phase 15) | documented |

---

## 10. Learning topics (→ `docs/learning/phase-12-concepts.md`, with 12c)

CQRS (and what it is not: event sourcing, ADR-007) · read replica vs projection · eventual consistency and read-your-writes · inbox + archive · version guards vs order-independent merges (max, lattice) · idempotent counters · business time vs processing time · time zones and 15-minute buckets · keyset (cursor) pagination vs OFFSET · `EXPLAIN` and covering indexes · rebuild, verify and the shadow-table swap · consumer lag in records vs seconds.

---

## 11. Decisions (for approval)

| # | Decision | Alternatives considered |
|---|---|---|
| P12-1 | **New reporting-service with `reporting_db`** (§2.1): the summary combines payment and ledger data | read replica of `payment_db` (can't see fees); module in payment-service (couples it to ledger events; shares the hot path's resources) |
| P12-2 | **Event archive (`event_log`) in reporting_db is the rebuild source**; doubles as the inbox; Kafka replay still works within 7 days (§2.4) | infinite topic retention; rebuild from source-service exports |
| P12-3 | **15-minute UTC buckets, days computed per IANA time zone at query time**; ≤ 93 days (§2.5) | UTC days (blueprint `merchant_daily_stats`); one zone per merchant at write time |
| P12-4 | **Exactly-once apply via archive insert in the same transaction; per-field merge rules** (version guard for payment status, `GREATEST` for refunded amount, refund statuses never regress, sums for stats), proven by a permutation property test (§2.3, §2.6) | version guard only (wrong when refund and payment sequences meet) |
| P12-5 | **`payment.created` r2 with optional `merchant_reference`, `description`, `customer_reference`**; `metadata` never in events (§2.7) | sync lookups from reporting; metadata in events |
| P12-6 | **Gateway: `GET /v1/payments` (collection) → reporting; `GET /v1/payments/{id}` stays on payment-service**; list documented as eventual (§2.8) | everything on payment-service; item reads from the projection |
| P12-7 | **Lag = Kafka records lag + event-age histogram + last-applied gauge** (§2.9) | records lag only |
| P12-8 | **Rebuild/verify on the management port: shadow tables, checksum compare, `RENAME TABLE` swap** (§2.10) | truncate and replay in place (history wrong/empty during rebuild); Kafka offset reset only (7-day limit) |
| P12-9 | **Failure behaviour per §2.11**: gateway breaker → 503; DB → 503 + retry; poison → DLT | — |
| P12-10 | **Consume only `payment.events` and `ledger.events`** (§2.2) | all four domain topics (recon resolutions would double-count) |
| P12-11 | **Metrics in business time, per currency; success rate = authorized ÷ (authorized + declined + failed); net = captured − refunded − fees** (§2.6) | arrival-time buckets (replay moves numbers); a mixed-currency total |
| P12-12 | **Keyset pagination on `(created_at DESC, payment_id DESC)` with a filter-bound opaque cursor; limit ≤ 100** (§5.1) | OFFSET (slow and skips/duplicates rows as payments arrive) |

### 11.1 Corrections to the blueprint (with 12a)

- §5 / §7: `merchant_daily_stats` → `merchant_stats_15m` (P12-3); reporting_db also holds `event_log` (P12-2).
- §5 / §8 topic table: reporting consumes payment and ledger events only, not reconciliation and merchant events (P12-10).
- §9.3 "rebuilt by resetting the consumer-group offset to the earliest offset": true only within the 7-day retention; the archive is the long-term rebuild source (P12-2).
- §5 API table: `GET /v1/reports/summary` gains `timezone` (P12-3).
