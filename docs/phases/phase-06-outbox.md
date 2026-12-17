# Phase 6: Transactional outbox and reliable consumers

| | |
|---|---|
| **Status** | DONE. 6a (#21), 6b (#22), 6c (#23) merged, tagged `phase-06` |
| **Branch** | `phase/06-outbox` |
| **Blueprint sections** | §6 (shared libraries), §8 (shared `outbox_events` / `processed_events` DDL), §9.4 (delivery semantics), §9.5 (retry, DLT, ordering), §12.3 (crash after commit, Kafka down), §19.2 row 6, F3/F4/F11 |
| **Exit criteria (blueprint §19.2)** | **Chaos test:** kill the service after commit → the event is still delivered. **Kafka-down test:** APIs keep working, events queue and drain in order when Kafka returns |
| **Planned PRs** | **6a** outbox library + relay (proved with a test table and a real broker, no producers) · **6b** first producers: merchant-service and payment-service write their events through the outbox, plus chaos and Kafka-down E2E · **6c** first consumer: api-gateway revocation over Kafka, Redis pub/sub dual write removed, poison → DLT |
| **Headline challenges** | (1) The blueprint's relay (`FOR UPDATE SKIP LOCKED` on every instance) **reorders events of one payment** (§2.5). (2) It holds row locks **while talking to Kafka** (§2.4). (3) Storing the event in a MySQL `JSON` column changes the bytes we validated (§2.2). (4) A revocation must reach **every** gateway instance, which a normal consumer group does not do (§2.7). (5) Two roadmap items have no real user yet (inbox, payment-service merchant projection): §2.9, §2.10 |

---

## 1. Business problem

Phase 5 built the post office: topics, envelope, codec. Nobody posts letters yet. Today three things that other services must hear about are either not announced at all, or announced unreliably:

| What happened | Who must hear it | Today |
|---|---|---|
| Key `key_…` was revoked (it leaked) | every api-gateway instance | Redis `DEL` + `PUBLISH` **after** the MySQL commit (Phase 2 §14.2 known limitation) |
| Payment `pay_…` was created, cancelled or expired | ledger, notifications, reporting (later phases) | not announced |
| Merchant `mer_…` registered, key created | gateway, reporting (later) | not announced |

### 1.1 The dual-write problem, as a timeline

Acme Shoes' developer pastes a live key into a public GitHub repo. Acme's admin revokes it at once.

```
t0  merchant-service: BEGIN; UPDATE api_keys SET status='REVOKED'; INSERT audit_event; COMMIT   ✅ MySQL says revoked
t1  merchant-service: the pod is OOM-killed (or Redis is unreachable for 3 tries)                 💥
t2  never happens:    DEL apikey:7QX2… ; PUBLISH apikey-revocations 7QX2…
t3  attacker:          POST /v1/payments with the leaked key
    gateway:           L1 hit (≤ 10 s old) or L2 hit (≤ 5 min old) → key is ACTIVE → request accepted  ❌
```

Two writes to two systems (MySQL, then Redis) cannot be made atomic. Whichever order you choose, a crash between them leaves the systems disagreeing. Phase 2 bounded the damage with short cache TTLs and a 503 that makes the client retry, but the gap is real:

- **L2 is 5 minutes.** If the merchant-service dies at t1, the revoked key keeps working for up to 5 minutes. On a payment platform that is an incident.
- **Pub/sub is fire-and-forget.** A gateway that is reconnecting to Redis at t2 never hears the message (bounded by the 10 s L1 TTL).

The same trap waits for every future event. "Commit the payment, then send `payment.captured` to Kafka" loses the event if the process dies between the two steps, and the ledger never books the money.

### 1.2 The outbox idea, as a timeline

```
t0  merchant-service: BEGIN
                        UPDATE api_keys SET status='REVOKED'
                        INSERT audit_event
                        INSERT outbox_events(api_key.revoked, …)        ← same transaction
                      COMMIT                                             ✅ both or neither
t1  merchant-service: dies                                               💥 (doesn't matter)
t2  relay (any surviving instance, or the restarted one):
                      SELECT … FROM outbox_events WHERE published_at IS NULL ORDER BY id
                      send to paystream.merchant.events.v1, wait for acks=all
                      UPDATE outbox_events SET published_at=now(6) WHERE id IN (…)
t3  every gateway:    consumes api_key.revoked → evicts L1, deletes L2   ✅
```

> **Simple words.** Instead of phoning the gateways after you file the paperwork, you put the letter **in the same folder** as the paperwork. Either the folder is filed (paperwork + letter) or nothing is. A clerk (the relay) empties the outgoing tray and keeps trying until the post office accepts each letter.
>
> **Concept.** *Transactional outbox*: the event is a row in the **same database transaction** as the state change. A separate *relay* copies rows to the broker, **at least once**.
>
> **Ohh, so this is that:** "the event can't be lost and can't be invented": it exists exactly when the state change committed. The price is that it may be sent **twice** (§2.4), so every consumer must tolerate duplicates.

**In scope.** An outbox library (`libs/paystream-outbox`): writer, relay with a single-leader lease, purge job, metrics. Outbox tables in `merchant_db` and `payment_db`. Producers for the 6 events Phase 5 defined. The gateway as the first consumer (revocation), with bounded retry and a dead-letter topic for poison messages. Removal of the Redis pub/sub dual write. Chaos, Kafka-down and failover tests.

**Out of scope (and why).** Inbox library (§2.9: no consumer needs it until the saga, Phase 7). Non-blocking retry topics (first user is notifications, Phase 10). payment-service merchant projection (§2.10: nothing to project yet). Admin outbox/DLT endpoints (§2.11: there is no admin auth model yet; metrics and a CLI runbook instead). Change data capture (§3).

---

## 2. System design

### 2.1 The picture

```mermaid
flowchart LR
    subgraph MS["merchant-service"]
        MAPP["ApiKeyService / RegistrationService"] -->|"same TX"| MDB[("merchant_db<br/>api_keys · audit_events<br/>outbox_events · outbox_relay_lease")]
        MREL["OutboxRelay<br/>(leader only)"] -->|"read pending, mark published"| MDB
    end
    subgraph PSV["payment-service"]
        PAPP["PaymentService / ExpirySweeper"] -->|"same TX"| PDB[("payment_db<br/>payments · history<br/>outbox_events · outbox_relay_lease")]
        PREL["OutboxRelay<br/>(leader only)"] -->|"read pending, mark published"| PDB
    end
    MREL -->|"acks=all"| MT[["paystream.merchant.events.v1"]]
    PREL -->|"acks=all"| PT[["paystream.payment.events.v1"]]
    MT -->|"group api-gateway (durable)<br/>DEL L2"| GW["api-gateway"]
    MT -->|"no group, every instance<br/>evict L1"| GW
    GW -.->|"poison only"| DLT[["…merchant.events.v1.api-gateway.dlt"]]
    PT -.->|"consumers arrive in Phases 7–12"| LATER["ledger · notification · reporting"]
```

Each service owns its outbox table in its own database (DB per service, blueprint §8). The library is shared code. Every table and every topic stays owned by one service.

### 2.2 The outbox row: store the bytes we validated, not a `JSON` column

The blueprint (§8) stores `payload JSON`. That breaks a Phase 5 guarantee:

| | `JSON` column | `MEDIUMBLOB` of the codec's bytes |
|---|---|---|
| What gets published | MySQL's **re-serialisation**: keys reordered (MySQL sorts object keys by length, then by bytes), whitespace changed, numbers re-printed | **exactly** what `EventCodec.encode` produced and Phase 5's tests validated |
| Validation at insert | MySQL parses it again (CPU on the hot write path) | none (already validated by the codec in Java) |
| Query inside the payload | `JSON_EXTRACT` works | needs decoding; we keep the columns we query on (type, aggregate) outside the payload |
| Envelope "wire order" (P5-4) | lost | kept |

> **Ohh, so this is that:** "the database is a storage box, not an editor." If the relay publishes something different from what the producer encoded, every golden-sample test in Phase 5 tested the wrong bytes.

**Recommendation P6-2:** `payload MEDIUMBLOB` holding the encoded envelope. `MEDIUMBLOB` because `EventCodec.MAX_EVENT_BYTES` is 1 MiB and `BLOB` stops at 64 KiB. Events are ~0.5–1 KB in practice (estimate, from the golden samples). The producer's `max.request.size` (1 MiB by default) must be **larger** than `MAX_EVENT_BYTES` plus headers, or a legal event becomes unpublishable. The 6a config raises it to 2 MiB and a unit test pins the inequality.

The full DDL is in §4.

### 2.3 Writing: `OutboxWriter.append(envelope)`

```java
// inside the existing business transaction, e.g. ApiKeyService.revoke
if (key.revoke(caller.subjectId(), now)) {
    auditLog.record(...);
    outbox.append(ApiKeyEvents.revoked(key, now, requestContext));   // Propagation.MANDATORY
}
```

- **`Propagation.MANDATORY`**, as `AuditLog` already does: calling `append` outside a transaction throws. This makes it impossible to write the event "after commit" by accident, the exact bug we are removing.
- `append` encodes with `EventCodec` (so an invalid event fails **the business transaction**: better a 500 than a committed change whose event can never be published), derives topic and key from `EventType.topic().keyFor(envelope)`, and inserts one row with a plain JDBC `INSERT`.
- **Business code never touches `KafkaTemplate`.** A small ArchUnit-style test in each service enforces it (P6-4).

**What each producer emits (only the 6 events defined in Phase 5):**

| Service | Code path | Events, same TX | `aggregate_version` source |
|---|---|---|---|
| merchant-service | `RegistrationService.register` | `merchant.registered` | `1` (only event of a merchant so far) |
| merchant-service | `ApiKeyService.create` | `api_key.created` | `1` (created) |
| merchant-service | `ApiKeyService.revoke` (only when the state actually changed) | `api_key.revoked` | `2` (revoked is terminal) |
| merchant-service | `ApiKeyService.rotate`, grace = 0 | `api_key.created` (new) + `api_key.revoked` (old) | 1 / 2 |
| merchant-service | `ApiKeyService.rotate`, grace ≥ 1 h | `api_key.created` (new) only | 1 |
| payment-service | `PaymentService.create` | `payment.created` | `payments.version` after the insert |
| payment-service | `PaymentService.cancel` | `payment.cancelled` | `payments.version` after the update |
| payment-service | `ExpirySweeper.expireOneBatch` | one `payment.expired` per payment in the batch | `payments.version` after the update |

Three things this table settles:

1. **Rotation with a grace period does not need an invalidation.** Today `rotate` always calls the Redis invalidator. It doesn't have to: the gateway's cached entry for the old key has `expires_at = null`, refreshes at most 5 minutes later (L2 TTL) and then picks up the expiry. The shortest grace is 1 hour, so the key still stops on time. Only grace = 0 is a revocation, and it emits `api_key.revoked`.
2. **`merchant_db` has no `@Version` columns.** For API keys the lifecycle is so small that the version is the state's position (created = 1, revoked = 2). This is deterministic and monotonic, which is all consumers need. A merchant gets a real version column when `merchant.suspended` arrives.
3. **Idempotent replays emit nothing.** A replayed `POST /v1/payments` (Phase 4) returns the stored response without running business code, so it writes no second outbox row. 6b has a test for this.

**Correlation and causation.** `correlation_id` = the request's `req_…` id (from the passport/MDC). The sweeper has no request: `correlation_id = null`, as the schema allows. `causation_id` stays `null` until an event causes another event (saga, Phase 7).

**Tracing (`traceparent`).** Phase 5 reserved the header. No service creates spans yet (tracing arrives in Phase 18). **P6-9:** no `headers`/`traceparent` column now. The relay sets `event_type`, `event_version` and `content-type` headers from the row. Adding a nullable column later is a cheap, compatible migration. Adding it now would store nulls with no requirement behind them.

### 2.4 Relaying: read, send, then mark. Never hold locks across the network

The blueprint (§12.3) does this in **one** transaction:

```
BEGIN; SELECT … FOR UPDATE SKIP LOCKED LIMIT 500; send 500 to Kafka; UPDATE published_at; COMMIT
```

That holds row locks and a pooled connection **for as long as Kafka takes**. With Kafka down, `delivery.timeout.ms` defaults to 120 s. Every relay iteration would then pin a connection and lock 500 rows for two minutes, on the same database that serves payments.

**Recommended relay loop (P6-3):**

```
loop (leader only, one thread):
  1. rows  = SELECT id, topic, partition_key, payload, event_type, event_version
             FROM outbox_events WHERE published_at IS NULL ORDER BY id LIMIT :batch      -- no lock, autocommit read
  2. send every row asynchronously (KafkaTemplate, acks=all, idempotent producer)
     wait for all futures (bounded by delivery.timeout.ms = 30 s)
  3. ok   = the longest prefix of rows (in id order) whose send succeeded
     BEGIN
       UPDATE outbox_events SET published_at = NOW(6), publish_attempts = publish_attempts + 1
       WHERE id IN (:ok) AND <this instance still holds the lease with :token>                -- fencing, §2.5
       UPDATE outbox_events SET publish_attempts = publish_attempts + 1, last_error = :e
       WHERE id = :first_failed_id
     COMMIT
  4. batch was full → loop immediately · empty → sleep poll-interval · failure → back off (jitter, cap 5 s)
```

**Why only the successful prefix.** Suppose rows 1..5 are sent, and row 3 fails while 4 and 5 succeed. If we marked 4 and 5, and 4 is the next version of the same payment as 3, the consumer would see v4 now and v3 later. Marking only 1..2 means 3, 4 and 5 are sent again. Consumers then see duplicates, which they already tolerate (§2.8). They never see a gap filled out of order.

> **Simple words.** The clerk mails 5 letters and gets receipts for #1, #2, #4 and #5 but not #3. The clerk ticks off only #1 and #2 and re-mails 3, 4 and 5 next round. Two customers get a letter twice, nobody gets letter 4 before letter 3.
>
> **Concept.** *At-least-once with ordered retry*: duplicates are the price of never losing or reordering.

**Where duplicates come from (all expected):**

| t0 | t1 | t2 | Result |
|---|---|---|---|
| relay sends row 7, Kafka acks | relay process dies before step 3 | new leader reads row 7 (still pending), sends again | `evt_…7` on the topic **twice** |
| relay sends row 7, ack lost on the network | producer times out → treats as failure | next round re-sends | twice (the idempotent producer dedupes retries **within one producer session**, not across rounds or restarts) |
| old leader paused (GC) past its lease | new leader publishes 7, 8 | old leader wakes, finishes sending 7 | 7, 8, 7: fencing stops the old leader from **marking**, not from **sending** (§2.5) |

**Kafka down (F4).** Step 2 fails. Rows stay pending; APIs keep committing (they only write MySQL). The relay backs off up to 5 s between attempts. `paystream.outbox.oldest.pending.age` grows and alerts at 60 s. When Kafka returns, the backlog drains in id order. Producer timeouts are tightened for the relay (P6-3): `max.block.ms = 5 s` (default 60 s: a metadata wait would freeze the relay thread a full minute per attempt) and `delivery.timeout.ms = 30 s`.

**Poison rows.** Phase 5's codec makes an invalid event impossible to *insert*. A row can still fail to publish forever (for example, the topic was deleted, or it's too large after a config change). It blocks every row behind it, which is the honest behaviour for an ordered log. `publish_attempts` and `last_error` show it, an alert fires at `publish_attempts ≥ 10`, and the runbook (6b) says how to fix the cause. We **never** auto-skip a row: skipping `api_key.revoked` would silently re-open the security hole.

### 2.5 Who relays: one leader per service, not `SKIP LOCKED` on every instance

**Challenge to blueprint §12.3.** With `SELECT … FOR UPDATE SKIP LOCKED` on two instances:

```
outbox (pending): id 41 pay_A v2 (captured) · id 42 pay_B v1 · … · id 541 pay_A v3 (refunded)
t0  relay-1 locks ids 41..540 (LIMIT 500)
t1  relay-2 skips locked rows, locks 541.. → sends pay_A v3 (refunded)        ← first
t2  relay-1 is still sending (slow batch) → sends pay_A v2 (captured)         ← second
ledger sees "refunded" before "captured" for pay_A                            ❌
```

`SKIP LOCKED` is the right tool for **independent** jobs, such as Phase 3's expiry sweeper: no two expirations depend on each other. An outbox is an **ordered** log. Splitting it between two workers splits the order.

> **Ohh, so this is that:** `SKIP LOCKED` = "many workers, any order". Outbox = "one queue, keep the order". Different tools.

**Recommended (P6-1): a leader lease in the service's own database.**

```sql
-- acquire or renew: one statement, DB clock only (no trust in app clocks)
UPDATE outbox_relay_lease
   SET owner = :me,
       token = IF(owner = :me AND expires_at > NOW(6), token, token + 1),   -- new token on takeover
       expires_at = NOW(6) + INTERVAL 10 SECOND
 WHERE name = 'outbox-relay'
   AND (owner = :me OR expires_at <= NOW(6));
-- 1 row updated → I'm leader (read back token) · 0 rows → someone else is
```

- Every instance tries every 3 s. The leader renews; the others stand by. Failover takes ≤ 10 s (lease TTL) + 3 s (attempt interval).
- **Fencing token.** The "mark published" `UPDATE` joins the lease row and requires `token = :myToken AND owner = :me`. A paused ex-leader that wakes up can still *send* (Kafka doesn't know our token: that is a duplicate, tolerated), but it can't *mark*. So it can never mark a row the new leader hasn't sent.
- The leader also runs the purge job (§2.6), so one lease guards both.

**Alternatives considered:**

| Option | Verdict |
|---|---|
| MySQL `GET_LOCK('outbox-relay')` | Bound to one **connection**: we'd hold a Hikari connection forever and lose the lock silently if the pool recycles it. Rejected |
| ShedLock library | Fine product, but it protects **scheduled runs**, not a continuous loop with fencing. A 30-line lease is easier to test than adapting it. Rejected for now |
| Shard the outbox by partition hash, one lease per shard | The way to scale past one relay thread. Not needed until a benchmark shows one relay is the bottleneck (no numbers are claimed here). Documented as the scale path |
| Debezium CDC (binlog → Kafka) | §3 |

**Is one relay thread enough?** Unknown until measured. It does batched async sends (one round trip per batch, not per row), so it is not one-row-per-RTT. Phase 15 (load testing) measures relay throughput and `oldest.pending.age` under load. Until then the docs make **no TPS claim**.

**Same-aggregate ordering on the write side.** The relay publishes in `id` order. Can two transactions write events for the **same payment** with ids out of commit order? Only if both commit. Every event-emitting change bumps `payments.version` (optimistic lock, Phase 3), and the sweeper claims rows with `FOR UPDATE SKIP LOCKED`. So of two concurrent changes to one payment, the second one's `UPDATE … WHERE version = ?` matches 0 rows and **rolls back, outbox row included**. A 6b test proves this: concurrent cancel and expire, exactly one event, with the version the winner wrote.

### 2.6 Cleanup

Published rows are kept **7 days** (same as topic retention: an event you can still find on Kafka, you can still find in the DB, with `published_at`), then deleted in batches of 1 000 by the leader, in the same way as `IdempotencyPurgeJob` (P6-5). Pending rows are **never** purged.

> Why keep them at all? When support asks "did Paystream ever announce `pay_…` was cancelled, and when?", `SELECT published_at FROM outbox_events WHERE aggregate_id = …` answers it without Kafka tooling. It costs about one row per event for 7 days, on a table whose hot part (pending rows) stays tiny.

### 2.7 First consumer: gateway revocation needs a broadcast, not a work queue

A Kafka **consumer group** shares partitions among its members: each message goes to **one** instance. That is right for "book this payment once" (work queue). It is wrong for "forget this key", because **every** gateway instance has its own L1 cache.

```
3 gateways in group "api-gateway" · merchant.events has 3 partitions · key_7QX2 lives on partition 1
gw-1 owns p0, gw-2 owns p1, gw-3 owns p2
api_key.revoked(key_7QX2) → only gw-2 receives it → gw-1 and gw-3 keep the key in L1 for ≤ 10 s   ❌
```

The cache has two tiers with different needs, so the gateway runs **two listeners** on the same topic (P6-6):

| Listener | Purpose | Kafka mode | Start position | Offsets | If it misses messages |
|---|---|---|---|---|---|
| **L2 cleaner** | `DEL apikey:<prefix>` in Redis (shared by all instances) | consumer group `api-gateway` (durable work queue) | committed offset (`earliest` first time) | committed **after** the Redis `DEL` succeeds | impossible: resumes from the last commit, even after **all** gateways were down |
| **L1 evictor** | evict the prefix from this instance's Caffeine cache | **no group**: manual assignment of all partitions (broadcast) | end of the log at startup | never committed | can't matter: a fresh instance has an empty L1 |

> **Simple words.** One noticeboard in the office (L2, Redis) and a sticky note on each desk (L1). One person is assigned to fix the noticeboard, and if they're out, the next person in the queue does it tomorrow. Every desk reads the announcement for its own sticky note, but someone joining today has no old notes to fix.
>
> **Concept.** *Competing consumers* (consumer group) vs *publish–subscribe broadcast* (independent readers).
>
> **Ohh, so this is that:** "Kafka does both, the group id decides which."

**Why not one durable group per instance (`api-gateway-<hostname>`)?** Containers get new hostnames on every deploy, so each deploy leaves an orphaned group behind (offsets kept 7 days) and lag alerts on dead groups. A restarted instance doesn't need history anyway.

**Ordering of the two steps.** L1 and L2 are evicted independently. Race: gw-1's L1 is evicted, a request arrives, gw-1 refills L1 from L2 *before* the L2 cleaner has run, and L2 still says ACTIVE. Fix: the L1 evictor **also** deletes L2 (idempotent, an extra `DEL` per instance per revocation; revocations are rare) **before** evicting L1. The durable L2 cleaner is still there for the all-instances-down case.

The remaining stale window: a verify call that started before the commit and writes the old ACTIVE value into L2 after the `DEL`. This exists today. It is bounded by the 5-minute L2 TTL and would need a revision check on cache fill to close. It is **not made worse** by Phase 6 and is listed as a known limitation.

**What the gateway does with each message:** it reads the `event_type` header first (no decode), handles `api_key.revoked` and ignores the rest (`merchant.registered`, `api_key.created`). An unknown type or version is skipped (tolerant reader, P5-3). A `Malformed` decode result is poison (§2.8).

**Latency.** Phase 2's E2E measured revocation in 38 ms via pub/sub. The Kafka path adds the relay poll interval (P6-3: 100 ms idle poll), `linger.ms` (5 ms) and the consumer's fetch. The 6c E2E measures "revoke → 401 on every gateway" and reports the number. **No target is claimed before that measurement.** If it is unacceptable, the fix is a "wake the relay after commit" hint, not a return to the dual write.

### 2.8 Errors on the consumer side: bounded blocking retry, DLT for poison only

For the gateway (P6-7):

| Failure | Example | Handling |
|---|---|---|
| Transient | Redis down while deleting L2 | **Blocking** retry with exponential backoff 200 ms → 5 s cap, **unbounded** for the L2 cleaner: skipping a revocation re-opens the hole, and stalling one low-volume partition is the honest outcome. Alert on lag > 60 s |
| Poison | bytes that don't decode (`Malformed`) on our own topic | no retry (it will never decode): publish to `paystream.merchant.events.v1.api-gateway.dlt` with the original headers plus `x-exception-*`, commit, alert |
| Not for us | `merchant.registered`, unknown type/version | skip, commit, count `paystream.consumer.skipped{reason}` |

Spring Kafka's `DefaultErrorHandler` + `DeadLetterPublishingRecoverer` does exactly this. We classify `Malformed` as a non-retryable exception and Redis exceptions as retryable. The L1 evictor never retries: Caffeine eviction cannot fail, and its L2 `DEL` is best-effort (the durable cleaner covers it).

The DLT is owned and provisioned by its consumer (gateway), named `<topic>.<group>.dlt` per blueprint §9.1, with 30 days retention and the same partition count as the source.

**Not in Phase 6:** non-blocking retry topics (`retry-0..n`). They trade ordering for throughput and suit notifications (Phase 10), not revocations. They are built with their first user.

### 2.9 Challenge: the inbox has no user yet

Blueprint §9.4: "inbox insert + business write in one DB transaction". The inbox exists to make a **database side effect** happen once. Phase 6's only consumer (the gateway) has **no database**, and its side effect (cache eviction) is naturally idempotent: evicting twice is the same as once.

Building `paystream-inbox` now means designing it against an imaginary consumer. That is the "avoid generating code for components whose requirements and contracts have not yet been established" rule. Its first real user is payment-service consuming authorization replies (Phase 7). It brings real questions we can't answer today: the `command_id` stale-reply check (§11 of the blueprint) and the saga's per-payment blocking retry.

**Recommendation P6-8:** design the inbox table now (§4.3, the contract is known), build and test it in Phase 7 with its first consumer. Phase 6's exit criteria are producer-side (outbox) plus one consumer, which is what the blueprint's exit criteria test.

### 2.10 Challenge: the payment-service merchant projection has nothing to project

Phase 3 (P3-4) parked per-merchant amount limits "until merchant events give payment-service a local merchant-settings table". Looking at what exists:

- `merchant.registered` v1 carries `merchant_id`, `status`, `registered_at`. **There are no per-merchant limits anywhere**: merchant-service has no settings model, no API to change them, no `merchant.settings_changed` event.
- A projection used as a **gate** ("reject payments for merchants I haven't heard of") creates a race. A merchant registers, creates a key, sends its first payment 200 ms later, and the event hasn't arrived: a false 4xx.

So the projection would be built to store data nobody reads. **Recommendation P6-10:** don't build it in Phase 6. P3-4 stays open and moves to the backlog as "per-merchant settings (model + API + event + projection)", to be scheduled with merchant suspension (needed by risk and ops, Phase 13 at the latest). The roadmap row for Phase 6 is edited to say so.

### 2.11 Removing the dual write safely (expand, then contract)

Turning off `ApiKeyCacheInvalidator` and the gateway's Redis `RevocationListener` in the same deploy is safe **only** in the right order:

```
deploy 1 (expand):   gateways consume Kafka AND still listen on Redis pub/sub
deploy 2:            merchant-service writes api_key.revoked to the outbox, stops DEL+PUBLISH
deploy 3 (contract): gateways drop the pub/sub listener
```

If you swap the order (merchant-service first), revocations published between the two deploys reach nobody and wait for the 5-minute L2 TTL. 6c ships all three code changes, and its PR description states the deploy order. Locally Compose restarts everything together, so nothing breaks. The order is the lesson, and it's in the learning doc.

`ApiKeyService.revoke` no longer throws 503 when Redis is down: revocation now depends only on MySQL. That is a behaviour change for the better, and a test pins it.

**Admin endpoints** (`/admin/v1/outbox/stats`, `/admin/v1/dlq/{topic}/replay`, blueprint FR-12): there is no admin identity or role model yet (Phase 13). **P6-11:** in Phase 6, stats are Prometheus metrics, and DLT replay is a documented `kafka-console` runbook step. The HTTP endpoints come with admin auth.

### 2.12 Observability

| Metric | Type | Alert (documented; alerting wiring is Phase 18) |
|---|---|---|
| `paystream.outbox.pending` | gauge (leader computes `COUNT(*)` of pending, max every 5 s) | — |
| `paystream.outbox.oldest.pending.age` | gauge, seconds | > 60 s for 2 min |
| `paystream.outbox.published` | counter `{topic}` | — |
| `paystream.outbox.publish.failures` | counter `{topic, reason}` | rate > 0 for 5 min |
| `paystream.outbox.relay.leader` | gauge 0/1 per instance | sum ≠ 1 for 1 min |
| `paystream.outbox.max.attempts` | gauge | ≥ 10 (poison row) |
| `paystream.consumer.processed` / `.skipped` / `.dlt` | counters `{group, event_type, reason}` | `.dlt` > 0 |
| consumer lag | spring-kafka / kafka-clients metrics (`records-lag-max`) | > 60 s worth for 5 min |

---

## 3. Technology choices

| Need | Choice | Rejected alternative, and why |
|---|---|---|
| Get rows from MySQL to Kafka | **Polling relay** in the service | **Debezium CDC** (reads the binlog, no polling, no app-side relay). It needs Kafka Connect, binlog `ROW` format + retention, a connector per DB, and on AWS either MSK Connect or a self-run Connect cluster: a lot of moving parts for a 16 GB laptop and a free-tier deploy. It's the right upgrade if polling load or latency becomes the bottleneck. Recorded as ADR-005's "revisit" trigger |
| Leader election | **Lease row + fencing token** in the service DB | ShedLock, `GET_LOCK`, ZooKeeper/etcd (§2.5). No new infrastructure |
| Sending | **Spring Kafka `KafkaTemplate`** with the Phase 5 producer config | raw `KafkaProducer`. Spring already manages lifecycle and metrics |
| Consumer retry/DLT | **`DefaultErrorHandler` + `DeadLetterPublishingRecoverer`** | hand-written retry loop. The Spring classes are mature and well documented, and we configure them with our classification |
| Outbox DB access | **`JdbcTemplate`** (plain SQL) | JPA entity. The relay reads raw bytes in batches and marks by id, JPA adds a persistence context for no benefit. The writer participates in the JPA transaction through the same `DataSource` |
| Packaging | **`libs/paystream-outbox`**, a Spring Boot auto-configuration (like `paystream-web-starter`) | copy-paste per service. Two producers now, five later, and the relay is the part most likely to have subtle bugs. Technical concern only, per blueprint §6 |

---

## 4. Database design

### 4.1 `outbox_events` (merchant_db `V6__outbox.sql`, payment_db `V4__outbox.sql`)

```sql
CREATE TABLE outbox_events (
  id                BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,   -- publish order
  event_id          BINARY(16)   NOT NULL,                     -- UUIDv7 behind evt_…
  event_type        VARCHAR(80)  NOT NULL,                     -- copied to the event_type header
  event_version     SMALLINT UNSIGNED NOT NULL,
  aggregate_type    VARCHAR(40)  NOT NULL,                     -- for support queries, no decode needed
  aggregate_id      BINARY(16)   NOT NULL,
  aggregate_version BIGINT UNSIGNED NOT NULL,
  topic             VARCHAR(120) NOT NULL,
  partition_key     VARCHAR(64)  NOT NULL,                     -- public id, e.g. pay_… / mer_…
  payload           MEDIUMBLOB   NOT NULL,                     -- EventCodec bytes, published verbatim (§2.2)
  created_at        DATETIME(6)  NOT NULL,
  published_at      DATETIME(6)  NULL,
  publish_attempts  INT UNSIGNED NOT NULL DEFAULT 0,
  last_error        VARCHAR(255) NULL,                         -- exception class + short message, no payload
  PRIMARY KEY (id),
  UNIQUE KEY uk_outbox_event_id (event_id),
  KEY idx_outbox_pending (published_at, id),                   -- pending scan: published_at IS NULL ORDER BY id
  KEY idx_outbox_aggregate (aggregate_id)                      -- "was pay_… announced?"
) ENGINE=InnoDB;
```

Differences from blueprint §8, all deliberate: `payload` bytes instead of `JSON` (§2.2); `headers` dropped until tracing exists (§2.3); `event_version`, `aggregate_version`, `last_error` added; `idx_outbox_aggregate` added (one secondary index on a 7-day table, for the support question in §2.6).

**Index walk-through.** `WHERE published_at IS NULL ORDER BY id LIMIT 200` reads the `idx_outbox_pending` range where `published_at` is NULL, already sorted by `id`. No filesort, and it touches only pending rows however many published rows exist. The purge `WHERE published_at < :cutoff ORDER BY published_at LIMIT 1000` uses the same index from the other end. `EXPLAIN` checks for both are in the 6a ITs (the Phase 3 pattern). *Correction (after Phase 11b): that is the plan MySQL picks when its statistics say few rows are pending. When they say most rows are pending (a backlog, or just after it drained), it walked the primary key for the fetch and full-scanned for the stats. Both pending queries now say `FORCE INDEX (idx_outbox_pending)`; `OutboxRepositoryIT.thePendingQueriesReadThePendingIndexWhateverTheStatisticsSay` reproduces both situations.*

**READ COMMITTED** (ADR-012) matters here: the relay's plain `SELECT` takes no gap locks, so it never blocks a payment insert.

### 4.2 `outbox_relay_lease`

```sql
CREATE TABLE outbox_relay_lease (
  name        VARCHAR(40)  NOT NULL,
  owner       VARCHAR(100) NULL,               -- instance id: hostname + random suffix
  token       BIGINT UNSIGNED NOT NULL,        -- fencing token, +1 on every takeover
  expires_at  DATETIME(6)  NOT NULL,
  PRIMARY KEY (name)
) ENGINE=InnoDB;
INSERT INTO outbox_relay_lease (name, owner, token, expires_at)
VALUES ('outbox-relay', NULL, 0, '1970-01-01 00:00:01');
```

Grants: the existing `<svc>_app` user has `SELECT, INSERT, UPDATE, DELETE` on its whole database (ADR-0014). No change.

### 4.3 Inbox (designed now, built in Phase 7, P6-8)

Blueprint `processed_events (consumer_group, event_id, processed_at)`, PK `(consumer_group, event_id)`, purged after 7 days. Unchanged; listed so Phase 7 starts from a reviewed contract.

---

## 5. Contracts

### 5.1 Configuration (`paystream.outbox.*`, both producers)

| Property | Default | Why |
|---|---|---|
| `enabled` | `true` | ITs and the chaos test switch the relay off on one instance |
| `poll-interval` | `100ms` | idle poll; one indexed range read on an empty range |
| `batch-size` | `200` | bounded memory (≤ 200 × 1 MiB worst case) and bounded duplicate burst after a crash |
| `lease-ttl` / `lease-attempt-interval` | `10s` / `3s` | failover ≤ ~13 s |
| `max-backoff` | `5s` | Kafka-down retry cap |
| `retention` / `purge-batch-size` | `7d` / `1000` | §2.6 |
| relay producer overrides | `max.block.ms 5000`, `delivery.timeout.ms 30000`, `max.request.size 2097152` | §2.2, §2.4 |

### 5.2 Events

No new event types and no schema changes. The 6 Phase 5 events are produced as released. Topic, key, headers and codec are all from `paystream-event-contracts`.

### 5.3 Behaviour changes visible to API clients

| Endpoint | Before | After |
|---|---|---|
| `POST /v1/api-keys/{id}/revoke` and rotate with grace 0 | 503 if Redis invalidation failed 3 times (state already committed) | 200 once MySQL commits; Redis is no longer on this path |
| `POST /v1/api-keys/{id}/rotate` grace ≥ 1 h | Redis invalidation (503 possible) | no invalidation needed (§2.3) |
| everything else | — | unchanged; one extra `INSERT` per event-emitting transaction |

---

## 6. Flows

### 6.1 Happy path: cancel a payment

```mermaid
sequenceDiagram
    autonumber
    participant C as Acme backend
    participant P as payment-service
    participant DB as payment_db
    participant R as relay (leader)
    participant K as Kafka
    C->>P: POST /v1/payments/pay_A/cancel
    P->>DB: BEGIN, UPDATE payments SET status=CANCELLED, version=4 WHERE version=3
    P->>DB: INSERT payment_status_history, INSERT outbox_events(payment.cancelled v4)
    P->>DB: COMMIT
    P-->>C: 200 CANCELLED
    R->>DB: SELECT pending ORDER BY id LIMIT 200 (no lock)
    R->>K: send(key=pay_A, bytes) acks=all
    K-->>R: ack offset 1187
    R->>DB: UPDATE published_at=NOW(6) WHERE id IN (...) AND lease token matches
```

### 6.2 Exit criterion: the service dies right after commit

```mermaid
sequenceDiagram
    autonumber
    participant P1 as payment-service #1 (leader)
    participant DB as payment_db
    participant P2 as payment-service #2
    participant K as Kafka
    P1->>DB: COMMIT payment CANCELLED + outbox row 900
    Note over P1: kill -9 before the relay reads row 900
    Note over P2: lease expires after at most 10 s
    P2->>DB: UPDATE outbox_relay_lease (takeover, token 8 to 9)
    P2->>DB: SELECT pending - row 900 is there
    P2->>K: send payment.cancelled for pay_A
    P2->>DB: mark 900 published (token 9)
```

The E2E version uses one instance: stop it with `kill -9` after the API answers 200 but while its relay is paused (`paystream.outbox.enabled=false` on that run), then start a fresh instance and assert the event arrives. The IT version runs two relay beans against one DB with the first one frozen.

### 6.3 Exit criterion: Kafka is down

```mermaid
sequenceDiagram
    autonumber
    participant C as client
    participant P as payment-service
    participant DB as payment_db
    participant R as relay
    participant K as Kafka (all brokers stopped)
    C->>P: POST /v1/payments (x50)
    P->>DB: COMMIT payment + outbox (x50)
    P-->>C: 201 (x50) - APIs unaffected
    R->>K: send batch
    K--xR: timeout after max.block.ms 5 s
    Note over R: rows stay pending, backoff up to 5 s, oldest.pending.age grows
    Note over K: brokers restarted
    R->>K: send batch (50 events, in id order)
    K-->>R: acks
    R->>DB: mark published
```

### 6.4 Revocation reaches every gateway

```mermaid
sequenceDiagram
    autonumber
    participant A as Acme admin
    participant M as merchant-service
    participant R as relay (merchant)
    participant K as merchant.events
    participant G1 as gateway-1
    participant G2 as gateway-2
    participant RD as Redis (L2)
    A->>M: POST /v1/api-keys/key_X/revoke
    M->>M: TX api_keys REVOKED + audit + outbox api_key.revoked
    M-->>A: 200
    R->>K: api_key.revoked key=mer_Acme
    K-->>G1: L1 evictor (broadcast)
    G1->>RD: DEL apikey:7QX2
    G1->>G1: evict L1
    K-->>G2: L1 evictor (broadcast)
    G2->>RD: DEL apikey:7QX2
    G2->>G2: evict L1
    K-->>G2: L2 cleaner (group api-gateway, owns the partition)
    G2->>RD: DEL apikey:7QX2, then commit offset
```

---

## 7. Code structure

```
libs/paystream-outbox/                       (new; depends on event-contracts, spring-jdbc, spring-kafka, micrometer)
  com/paystream/outbox/
    OutboxWriter.java                        append(EventEnvelope), Propagation.MANDATORY
    OutboxRow.java                           record read by the relay
    OutboxRepository.java                    JdbcTemplate SQL: insert, pending, markPublished(fenced), recordFailure, purge
    RelayLease.java                          tryAcquire()/token(), DB-clock lease
    OutboxRelay.java                         the loop (§2.4), one daemon thread, SmartLifecycle (stops cleanly)
    OutboxPurgeJob.java                      leader-only, batched delete
    OutboxMetrics.java
    OutboxProperties.java                    paystream.outbox.*
    OutboxAutoConfiguration.java             conditional on DataSource + KafkaTemplate; AutoConfiguration.imports
  src/test/…                                 unit tests (prefix rule, backoff, lease SQL builders)

libs/paystream-test-support/
  com/paystream/test/outbox/OutboxAssertions.java   "table matches the contract", EXPLAIN helpers, wait-until-published

services/merchant-service/
  db/migration/V6__outbox.sql
  application/ApiKeyService.java             + outbox.append, - invalidator
  application/RegistrationService.java       + merchant.registered
  application/events/MerchantEvents.java     builds envelopes from domain objects (no Spring)
  infrastructure/ApiKeyCacheInvalidator.java deleted in 6c

services/payment-service/
  db/migration/V4__outbox.sql
  application/PaymentService.java, ExpirySweeper.java   + outbox.append
  application/events/PaymentEvents.java

services/api-gateway/
  auth/revocation/KafkaRevocationConfig.java        two listener containers, error handler, DLT topic
  auth/revocation/RevocationEvents.java             record → "revokes prefix X?" (header first, then decode)
  auth/revocation/RevocationL2Cleaner.java          group api-gateway: DEL L2, commit after
  auth/revocation/RevocationBroadcastListener.java  no group: DEL L2 (best effort), then evict L1
  auth/RevocationListener.java                      (Redis pub/sub) deleted in 6c
```

The `events/` factories are where domain objects become envelopes. Controllers don't change.

---

## 8. Test plan

| Layer | Test | Proves |
|---|---|---|
| unit | `OutboxRelayTest` with a fake sender: successes 1,2 / fail 3 / success 4,5 → marks only 1,2 | prefix rule (§2.4) |
| unit | backoff grows to the cap with jitter, resets after success | Kafka-down behaviour |
| unit | `OutboxWriter` outside a TX → `IllegalTransactionStateException` | can't write "after commit" |
| unit | `max.request.size` > `MAX_EVENT_BYTES` + header allowance | §2.2 |
| IT (MySQL) | lease: two `RelayLease`s, one wins; expiry → takeover with token + 1; ex-leader's fenced mark updates 0 rows | §2.5 |
| IT (MySQL) | `EXPLAIN` pending scan and purge use `idx_outbox_pending`, no filesort | §4.1 |
| IT (MySQL) | purge deletes only published rows older than retention, never pending | §2.6 |
| IT (MySQL+Kafka) | 1 000 rows over 50 aggregates → consumed per key in `aggregate_version` order | ordering |
| IT (MySQL+Kafka) | relay "crashes" after send, before mark (test hook) → restart → duplicate `event_id`, no loss | at-least-once |
| IT (MySQL+Kafka) | broker paused (Testcontainers `pause`) → rows stay pending → resume → drained in order | F4 |
| IT (service) | each code path in §2.3's table writes exactly the listed events, and a rollback writes none | producers |
| IT (service) | Phase 4 replayed create → 1 outbox row total | replays are silent |
| IT (service) | concurrent cancel + expire on one payment → 1 event, version = winner's | §2.5 write side |
| IT (service) | each service's `outbox_events` matches the contract (`OutboxAssertions`) | two migrations, one contract |
| IT (gateway) | `api_key.revoked` → L2 deleted and L1 evicted on **two** gateway contexts | broadcast |
| IT (gateway) | Redis down → L2 cleaner retries, lag grows, recovers when Redis returns, offset committed after | §2.8 |
| IT (gateway) | malformed bytes → DLT record with `x-exception-*` headers, partition keeps flowing | poison |
| IT (merchant) | revoke with Redis stopped → 200 (no longer 503) | §5.3 |
| arch | no class outside `libs/paystream-outbox` and tests uses `KafkaTemplate` in producers | P6-4 |
| E2E `phase-06.sh` | revoke → leaked key gets 401 on gateway; measured latency printed | revocation, real stack |
| E2E | `kill -9` payment-service after a 200 with relay disabled → restart → `payment.cancelled` on the topic | **exit criterion 1** |
| E2E | stop all 3 brokers → 20 creates succeed → start brokers → 20 `payment.created` arrive in order | **exit criterion 2** |
| E2E | Phase 2/3/4/5 E2E scripts still pass (`make e2e-02..05`) | no regressions |
| mutation | e.g. drop fencing from mark, publish whole batch on partial failure, remove `MANDATORY`, swap L2/L1 order, group-based L1 listener | tests bite (Phase 4/5 habit) |

---

## 9. Failure scenarios

| # | Scenario | Expected | Covered by |
|---|---|---|---|
| F3 | Crash after commit, before publish | event published by next leader within ~13 s | E2E + IT |
| F4 | Kafka down for minutes | APIs 2xx, backlog grows, drains in order, alert at 60 s | E2E + IT |
| F6-a | Crash after send, before mark | duplicate on the topic; gateway eviction idempotent | IT |
| F6-b | Leader GC pause > lease TTL | two senders briefly → duplicates; fencing prevents wrong marks | IT (lease) |
| F6-c | Row can never be published | relay stuck on that row, `max.attempts` alert, runbook; never skipped | unit + runbook |
| F6-d | MySQL down | business writes fail anyway; relay loop logs and backs off; no Kafka effect | unit |
| F6-e | All gateways down during a revocation | L2 cleaner group resumes from committed offset on restart | IT |
| F6-f | Redis down during revocation | revoke still 200; L2 cleaner retries; L1 evicted immediately | IT |
| F11 | Poison message on merchant.events | DLT + alert; partition not blocked | IT |
| F6-g | Outbox table grows (purge stuck) | `pending` is unaffected (index), purge lag visible; table size alert later (Phase 18) | IT purge |
| F6-h | Deploy order wrong (merchant first) | revocations wait for L2 TTL (≤ 5 min) during the gap | documented (§2.11) |

---

## 10. Learning topics (→ `docs/learning/phase-06-concepts.md`, written with 6c)

Dual write and why "after commit" isn't enough · transactional outbox · polling relay vs CDC · at-least-once, duplicates, and where they come from · why `SKIP LOCKED` breaks an ordered log · leases, clocks and fencing tokens (the "paused leader" story) · ordering proofs with optimistic locking · consumer groups (work queue) vs broadcast · blocking vs non-blocking retry, poison messages, DLT · expand/contract deployments · why the inbox waits for its first user.

---

## 11. Decisions (approved)

| # | Decision | Recommendation |
|---|---|---|
| **P6-1** | Relay runs on **one leader per service** via a DB lease with fencing token, not `SKIP LOCKED` on every instance (blueprint fix) | **Yes** (§2.5) |
| **P6-2** | Outbox `payload` is `MEDIUMBLOB` of the codec's bytes, not `JSON` (blueprint fix); `max.request.size` 2 MiB | **Yes** (§2.2) |
| **P6-3** | Relay reads without locks, sends, then marks the **successful prefix** in a short fenced TX; poll 100 ms; backoff ≤ 5 s; `max.block.ms` 5 s, `delivery.timeout.ms` 30 s (blueprint fix: no locks across network I/O) | **Yes** (§2.4) |
| **P6-4** | `OutboxWriter.append` is `Propagation.MANDATORY`, validates via `EventCodec`; business code never uses `KafkaTemplate` (arch test) | **Yes** (§2.3) |
| **P6-5** | Keep published rows 7 days, purge in batches by the leader; never skip or purge pending rows | **Yes** (§2.6) |
| **P6-6** | Gateway: durable group `api-gateway` for L2 + group-less broadcast for L1 (which also deletes L2 first) | **Yes** (§2.7) |
| **P6-7** | Gateway errors: unbounded blocking backoff for transient, DLT for poison only; non-blocking retry topics deferred to Phase 10 | **Yes** (§2.8) |
| **P6-8** | **Roadmap change:** inbox built in Phase 7 with its first consumer (table contract fixed now) | **Yes** (§2.9) |
| **P6-9** | No `headers`/`traceparent` column until tracing exists (Phase 18) | **Yes** (§2.3) |
| **P6-10** | **Roadmap change:** no payment-service merchant projection in Phase 6; P3-4 moves to a backlog item "per-merchant settings" | **Yes** (§2.10) |
| **P6-11** | Admin outbox/DLT endpoints wait for admin auth (Phase 13); metrics + runbook now | **Yes** (§2.11) |
| **P6-12** | PR split: **6a** `paystream-outbox` + relay ITs · **6b** producers in both services + chaos/Kafka-down E2E · **6c** gateway consumer, pub/sub removal, DLT, revocation E2E, learning doc | **Yes** |

---

## 12. Implementation notes (PR 6a: `libs/paystream-outbox`)

### 12.1 What was built

| Class | Role |
|---|---|
| `OutboxWriter` | `append(envelope)`: refuses to run outside a transaction, encodes with `EventCodec`, inserts one row |
| `OutboxRepository` | all outbox SQL: insert, pending scan, fenced mark, fenced failure record, purge, pending stats |
| `RelayLease` / `LeaseKeeper` | lease row with fencing token / this instance's view of it (own thread, monotonic local expiry) |
| `OutboxRelay` | one round = read → send all → wait in order → mark the successful prefix; loop with backoff |
| `KafkaOutboxSender` | relay-only producer copied from the service's Spring Boot producer config, with forced guarantees |
| `OutboxPurgeJob` | leader-only batched delete of rows published more than 7 days ago |
| `OutboxMetrics` | the §2.12 meters (pending gauges leader-only, NaN elsewhere) |
| `OutboxRuntime` | `SmartLifecycle`: threads `outbox-relay`, `outbox-lease`, `outbox-maintenance`; releases the lease on stop |
| `OutboxAutoConfiguration` | writer whenever there is a `DataSource`; relay only with `paystream.outbox.enabled` (default true) and a Kafka `ProducerFactory` |
| `paystream-outbox/mysql/outbox.sql` | canonical DDL; services copy it into their own Flyway migration (6b) |

No service depends on the library yet: 6b adds the producers.

### 12.2 Changes from the design (and why)

| Design said | Built | Why |
|---|---|---|
| Fenced mark "joins the lease row" in the `UPDATE` | `SELECT token … FOR SHARE` on the lease row, then the `UPDATE`, in one short transaction | The shared lock blocks a takeover (which needs an exclusive lock) until the mark commits, so check and update are atomic. A multi-table `UPDATE` reports an ambiguous row count (matched rows across both tables), and the relay needs the exact count |
| One relay loop renews the lease and relays | Separate `outbox-lease` thread | A batch may legitimately wait up to 35 s for Kafka (delivery timeout + 5 s). A renewal stuck behind it would lose a 10 s lease while the relay is healthy |
| — | Local leadership counted from **before** the acquire statement | The database set its expiry while the statement ran, so the local view always ends first. Caught by mutation M9 |
| `max.block.ms 5 s`, `delivery.timeout.ms 30 s` | plus `request.timeout.ms 10 s` | Kafka refuses `delivery.timeout.ms < linger.ms + request.timeout.ms`, and the default request timeout is 30 s |
| — | `paystream.outbox.producer.*` override map; `acks=all`, idempotence, in-flight 5 and serializers are forced last | Tests need short timeouts; nobody may weaken the guarantee by config (mutation M8) |
| `Propagation.MANDATORY` | Programmatic check of `TransactionSynchronizationManager.isActualTransactionActive()` | Same rule, but it holds however the bean is called (no proxy needed) |
| — | A synchronous send failure (e.g. no metadata within `max.block.ms`) stops the batch: later rows are not even sent | They couldn't be marked anyway; sending them would only create duplicates |
| — | `created_at`, `published_at` and lease expiry all use the DB clock (`NOW(6)`) | Instances with skewed clocks still agree on ages and on who leads |
| `OutboxAssertions` in test-support (§7) | Deferred to 6b | Its job is to compare a **service's** migrated tables with the canonical DDL; the first services arrive in 6b |

### 12.3 Evidence

- **Module tests: 58, 0 failures.**
  - Unit (34): the relay's decisions, backoff, lease keeper, properties, producer settings, writer, auto-configuration.
  - Integration (24, MySQL 8.4 + Kafka 4.3.2 via Testcontainers):
    - writer: exact codec bytes stored, rollback leaves nothing, no transaction = nothing written, duplicate `event_id` refused;
    - lease: single winner among 8 concurrent instances, takeover after expiry with a new token, ex-leader fenced out, release;
    - repository: pending order, purge never touches pending rows, batch limits, stats, `EXPLAIN` shows `idx_outbox_pending` with no filesort for both the pending scan and the purge (5 000 rows, 1 % pending);
    - relay: **1 000 events over 50 payments arrive in version order per key**; bytes and headers as stored; crash between ack and mark → every event exactly twice, none lost; **broker paused → round fails, rows stay pending with `publish_attempts` and `last_error` → broker resumed → all 20 versions of one payment drain in order**;
    - runtime: two instances, exactly one leader, graceful stop hands over in under 1 s, 20 events across the handover all delivered.
- **Mutation checks: 12 of 12 caught** (M1 mark whole batch on partial failure · M2 no fencing check · M3 token never bumps · M4 `SET` order swapped · M5 writer outside a transaction · M6 purge by `created_at` · M7 pending in reverse order · M8 `acks` not forced · M9 local validity from after the call · M10 no release on stop · M11 mark without the `published_at IS NULL` guard · M12 no backoff on failure).
- **Full repository build: 609 tests, 0 failures** (551 before + 58), `./mvnw clean verify`, 3 min 13 s on the cloud dev container.

### 12.4 Known limitations

- **Relay throughput is unmeasured.** One thread, batched async sends. No TPS is claimed; Phase 15 measures it.
- The Kafka-down IT pauses a **single** broker container. The real exit-criterion test (all 3 Compose brokers stopped, real services) is 6b's E2E.
- A paused ex-leader can still **send** after losing the lease (fencing only stops its writes to MySQL). That produces duplicates, which is by design (§2.4).
- A row that can never be published blocks the rows behind it, by design. The alert and runbook arrive with 6b, when there is a service to alert on.

---

## 13. Implementation notes (PR 6b: first producers, exit-criteria E2E)

### 13.1 What was built

| Where | Change |
|---|---|
| both services | depend on `paystream-outbox`; `paystream.outbox.enabled: ${OUTBOX_RELAY_ENABLED:true}`; ITs default to `false` (no Kafka) |
| merchant_db `V6__outbox.sql`, payment_db `V4__outbox.sql` | verbatim copies of the canonical DDL, enforced by a test |
| payment-service `PaymentEvents` | `payment.created` (create), `payment.cancelled` (cancel), `payment.expired` (sweeper, `correlation_id` null) |
| merchant-service `MerchantEvents` | `merchant.registered` (register), `api_key.created` (every new key, in `newKey`, so create and rotate), `api_key.revoked` (revoke when the state changed; rotate with grace 0) |
| test-support `OutboxConventions`, `OutboxTable` | "migration = canonical DDL", "no `KafkaTemplate`/`KafkaProducer` in main code" (P6-4, a source scan instead of ArchUnit: one rule doesn't justify a new dependency), read outbox rows back as envelopes |
| `scripts/e2e/phase-06.sh`, `make e2e` | 21 checks incl. both exit criteria (`make e2e-05` keeps Phase 5's) |
| `docs/runbooks/outbox.md` | signals, SQL to inspect, what to do for Kafka down, no leader, poison row, duplicates |

The Redis invalidator stays in this PR: removing the dual write is 6c, together with the consumer that replaces it (§2.11, expand before contract).

### 13.2 Changes from the design (and why)

| Design said | Built | Why |
|---|---|---|
| `aggregate_version` = `payments.version` "after the change" | Flush (`saveAndFlush` / `flush()`) **before** `append`, then read `getVersion()` | Hibernate bumps `@Version` at flush. Without the flush the event carries the *old* version (mutations MB2, MB3 prove the tests notice). Flushing first also runs the versioned `UPDATE` before the outbox insert, so a concurrent loser fails before writing anything |
| `merchant.registered` / `api_key.*` versions 1 / 1 / 2 | as designed | `merchant_db` has no `@Version`; the lifecycle position is deterministic |
| — | Event timestamps are milliseconds; the API shows microseconds | The contract (P5-4) says milliseconds. Consumers that compare with API responses must truncate. Found by `PaymentEventsIT` |
| Admin stats endpoint | Prometheus metrics + runbook | P6-11 |

### 13.3 Evidence

- **New tests (all green):**
  - payment-service: `PaymentEventsIT` (8), `OutboxPublishingIT` (1, real broker + real relay), `OutboxConventionsTest` (2);
  - merchant-service: `MerchantEventsIT` (7), `OutboxPublishingIT` (1), `OutboxConventionsTest` (2).
  - They cover: each code path writes exactly its events; a replay, a rejected create, a failed cancel, a failed registration and a refused key creation write **nothing**; revoking twice writes one event; rotate with grace writes no revocation.
  - **10 payments with a cancel and the expiry sweeper racing** each end with exactly one terminal event, matching the final status and carrying the final version (§2.5 write side).
- **Mutation checks, 8 of 8 caught:**
  - MB1 cancel emits nothing;
  - MB2 cancel event before flush;
  - MB3 sweeper without flush;
  - MB4 revoke announced when nothing changed;
  - MB5 rotate-with-grace announces a revocation;
  - MB6 registration emits nothing;
  - MB7 migration drifts from the canonical DDL;
  - MB8 a `KafkaTemplate` import in business code.
- **E2E `phase-06.sh`, 21/21 on the 3-broker Compose stack** (cloud dev container), including:
  - merchant topic for one merchant: `merchant.registered`, `api_key.created` ×2, `api_key.revoked`, in order;
  - payment topic: `payment.created` then `payment.cancelled`; both outbox rows marked; the instance reports `paystream_outbox_relay_leader 1`;
  - **exit criterion 1:** relay off, create → 201, row pending, `kill -9`, event not on Kafka; restart with relay on → event delivered (13 s including JVM startup);
  - **exit criterion 2:** all 3 brokers stopped → 10 creates + 5 cancels all succeed, 15 rows pending → brokers started → outbox drained 8 s after `docker start`, every payment's events in order.
- **Earlier E2Es unchanged:** Phase 2 13/13, Phase 3 21/21, Phase 4 18/18, Phase 5 18/18.
- **Full repository build** `./mvnw clean verify` (with spotless check): BUILD SUCCESS, **630 tests, 0 failures, 0 errors, 0 skipped** (609 after 6a + 21 new). One existing assertion changed: `MerchantServiceSmokeIT` now expects Flyway version 6.

### 13.4 Known limitations

- `paystream_outbox_oldest_pending_age_seconds` is refreshed every 5 s by the leader. In the E2E it read 0.14 s while 15 rows had waited ~3 s: the gauge was sampled just after the first row was written. Alerts use "for 2 min", so this lag doesn't matter, but a dashboard reader should know.
- The 13 s / 8 s figures are single functional runs on a dev container, **not** performance numbers.
- Consumers don't exist yet (6c, then Phases 7+). Until 6c, `api_key.revoked` is on Kafka but the gateway still relies on Redis pub/sub. *(Done in 6c, §14.)*

---

## 14. Implementation notes (PR 6c: first consumer, Redis pub/sub removed)

### 14.1 What was built, in three deployable commits (§2.11)

| Commit | Deploy step | Change |
|---|---|---|
| `feat(gateway): consume api_key.revoked from Kafka (6c expand)` | 1. every gateway | Kafka listeners added; the Redis pub/sub listener **still runs**. Either signal revokes |
| `feat(merchant): revoke through the outbox only, drop Redis (6c switch)` | 2. merchant-service | `ApiKeyCacheInvalidator` deleted. Revoke depends on MySQL only. merchant-service no longer uses Redis at all |
| `refactor(gateway): drop the Redis pub/sub revocation listener (6c contract)` | 3. every gateway | `RevocationListener` deleted |

Each commit builds and passes its module's tests on its own. Deploying them out of order (step 2 before step 1) leaves revocations waiting for the L2 TTL (≤ 5 min) during the gap: F6-h.

| Where | What |
|---|---|
| gateway `RevocationEvents` | Reads the `event_type` header first: another type is skipped **without decoding**. Then decodes: `api_key.revoked` → its `key_prefix`; unknown type/version → skipped (P5-3); undecodable → `PoisonEventException`. Counters `paystream.consumer.processed/skipped{group,…}` |
| gateway `RevocationL2Cleaner` | Group `api-gateway`, `AckMode.RECORD`: `DEL apikey:<prefix>` then commit. A Redis error becomes `CacheUnavailableException` |
| gateway `RevocationBroadcastListener` | All 3 partitions assigned manually (no `group.id`), starts at `END`, `AckMode.MANUAL` with no acks, so nothing is ever committed. Deletes L2 (best effort), then evicts L1. Poison is only logged here |
| gateway `KafkaRevocationConfig` | Error handler: **only** `CacheUnavailableException` is retried (exponential 200 ms → 5 s, no limit); everything else → `DeadLetterPublishingRecoverer` → `…merchant.events.v1.api-gateway.dlt` (same partition), offset committed, `paystream.consumer.dlt{reason}`. DLT topic provisioned when `paystream.kafka.provision-topics=true` |
| gateway `ApiKeyAuthenticator.evict` | Now **L2 first, then L1** (it used to be L1 first, which was harmless only while merchant-service deleted L2 before publishing) |
| gateway config | `spring.kafka.*` (consumer `read_committed`, no auto-create; producer for the DLT only), `paystream.gateway.revocation.*`, `REVOCATION_CONSUMER_ENABLED` (off in the IT profile) |
| `scripts/e2e/phase-06.sh` | +12 revocation checks (33 in total), incl. revoke with Redis stopped |
| `docs/adr/0005-transactional-outbox.md` | ADR written (was a blueprint summary) |
| `docs/learning/phase-06-concepts.md` | the §10 topics |
| `docs/runbooks/outbox.md` | + consumer lag, dead letters (inspect, replay) |

### 14.2 Changes from the design (and why)

| Design said | Built | Why |
|---|---|---|
| Transient = "Redis exceptions" retried, everything else default | **Allow-list**: only `CacheUnavailableException` is retried; any other exception (poison *or* a bug) is dead-lettered at once | With Spring's default classification an unexpected `NullPointerException` would be retried forever and block every later revocation on that partition. A dead letter costs at most the 5 min L2 TTL for one key, and it alerts |
| DLT headers `x-exception-*` | Spring Kafka's standard `kafka_dlt-*` headers (`exception-fqcn`, `exception-cause-fqcn`, `exception-message`, `original-topic/partition/offset`) | Standard names that the tooling already knows; same information |
| merchant-service stops `DEL` + `PUBLISH` | …and **drops Redis completely** (starter, config, IT container) | Nothing else in merchant-service used it. A dependency kept "just in case" is still a health check, a credential and a failure mode |
| "6c ships all three code changes" | Three separate commits, one per deploy step | One commit would have no deployable "expand" state, which is the whole point of §2.11 |
| `RevocationEventHandler` | `RevocationEvents` + two small listeners | Each listener's failure policy is different; one class with flags hid that |

### 14.3 Evidence

- **New tests (all green):**
  - `RevocationEventsTest` (6): header skip without decoding, headers optional, unknown version skipped, malformed and empty → poison.
  - `ApiKeyEvictionTest` (3): L2 deleted **while L1 still holds the key**, L1 evicted even with Redis down, the durable path sees Redis errors.
  - `RevocationConsumerIT` (4, real broker + Redis):
    - **two gateway instances** both return 401 after one `api_key.revoked`, with L1 TTL raised to 60 s so the TTL can't explain it (228 ms measured);
    - **Redis paused** → group lag stays 1 (not committed), unpause → L2 entry deleted, lag 0;
    - **L2 cleaner stopped** (all gateways down) → revocation sent → restarted → resumes from its committed offset and deletes the entry;
    - **poison** then a valid revocation on the same partition → poison in the DLT with original key, partition, headers and `kafka_dlt-exception-cause-fqcn = PoisonEventException`; the valid one still processed.
  - merchant-service `ApiKeyIT.revocationIsImmediateAndDependsOnlyOnMySql`: the context has no Redis bean; revoke 204, verify 401, idempotent.
- **Mutation checks, 6 of 6 caught:**
  - MC1 the L1 "broadcast" uses a consumer group;
  - MC2 evict L1 before L2;
  - MC3 the L2 cleaner swallows Redis errors;
  - MC4 poison retried like an outage;
  - MC5 malformed revocation silently skipped;
  - MC6 `event_type` header ignored.
- **E2E `phase-06.sh`, 33/33 on the 3-broker Compose stack**, including:
  - nobody subscribes to `apikey-revocations`;
  - revoke → 401 in **134 ms** (first run 144 ms);
  - L2 entry gone; group `api-gateway` lag 0; DLT topic has 3 partitions;
  - **Redis stopped:** revoke 204 (was 503), key rejected after 901 ms, group lag ≥ 1 until Redis is back, then 0;
  - both exit criteria again (14 s, 10 s).
- **Earlier E2Es:** Phase 2 13/13 (its revocation check, now served by Kafka: 122 ms vs 38 ms with pub/sub), Phase 3 21/21, Phase 4 18/18, Phase 5 18/18.
- **Full repository build** `./mvnw clean verify` (with spotless check): BUILD SUCCESS, **642 tests, 0 failures, 0 errors, 0 skipped** (630 after 6b + 13 new − 1 removed pub/sub test).

### 14.4 Known limitations

- **Latency is higher than pub/sub** (≈ 120–230 ms vs 38 ms in single runs): relay poll, `linger.ms`, consumer fetch. No target was set (§2.7); if it ever matters, the fix is a "wake the relay after commit" hint, not the dual write.
- **Stale-fill window** (§2.7, unchanged from Phase 2): a verify that started before the revoke commits can write ACTIVE into L2 after the `DEL`. Bounded by the 5 min L2 TTL; closing it needs a revision check on cache fill.
- **A gateway that can't reach Kafka** doesn't hear revocations. Its L1 still expires within 10 s, but its L2 reads can return a revoked key for up to 5 min if no other instance's L2 cleaner deletes it. The consumer-lag alert (documented, wired in Phase 18) is the signal.
- **DLT replay is manual** (runbook) until admin endpoints exist (P6-11, Phase 13).
- **The broadcast listener starts at the end of the log.** A revocation published while an instance is *starting* (between `seekToEnd` and its first fetch) isn't evicted from that instance's L1. A starting instance has (almost) nothing in L1: at worst a request served in that moment caches the key for its 10 s L1 TTL. The L2 cleaner still handles L2.
- The timings above are single functional runs on a dev container, **not** performance numbers.

