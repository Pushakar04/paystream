# Phase 6: Concepts (outbox, relays, leases, reliable consumers)

Every lesson has the same shape, so you can connect the idea to its name:

1. **Paystream example**: something that actually happens in our system.
2. **In simple words**: the idea without jargon.
3. **The concept**: the technical name and how it works.
4. **Where in the code**: the file to open.
5. **"Ohh, so this is that"**: one line to remember it by.
6. **Interview answer**: how to say it in 30 seconds.

Design: [`docs/phases/phase-06-outbox.md`](../phases/phase-06-outbox.md). Decision record: [ADR-0005](../adr/0005-transactional-outbox.md).

---

## 1. The dual write, and why "after commit" isn't enough

**Paystream example.** Phase 2's revoke: `COMMIT` the `REVOKED` row, then `DEL` + `PUBLISH` in Redis. Timeline:

```
t0  COMMIT api_keys.status = REVOKED
t1  merchant-service is OOM-killed
t2  nothing was published: every gateway still accepts the leaked key until its cache expires
```

Swap the order and you get the opposite bug: publish at t0, the commit fails at t1, and the gateways are told about a revocation that never happened.

**In simple words.** You write a cheque *and* phone the bank about it. Whichever you do first, you can faint before doing the second.

**The concept.** A **dual write** updates two systems (here MySQL and Kafka) that don't share a transaction. Every ordering has a crash window. "Retry the second write" doesn't close it, because the process that would retry is the one that died.

**Where in the code.** Phase 2's `ApiKeyCacheInvalidator` (deleted in 6c) is the historical example. Its `503 "the change was saved, but could not be propagated"` was the dual write made visible to the merchant.

**"Ohh, so this is that":** two writes, no shared transaction, so there's always a moment where only one happened.

**Interview answer.** "A DB commit and a broker publish can't be atomic. Publishing first can announce a rollback; publishing after can lose the event on a crash. So we don't do two writes: we make the event part of the one write we can make atomic."

---

## 2. Transactional outbox

**Paystream example.** `PaymentService.cancel` does, in **one** transaction:

```
UPDATE payments SET status = 'CANCELLED', version = 1 WHERE id = ? AND version = 0
INSERT INTO payment_status_history ...
INSERT INTO outbox_events (event_type = 'payment.cancelled', payload = <codec bytes>, ...)
COMMIT
```

Exit criterion 1 in the E2E: create a payment with the relay off, `kill -9` the service, and the event isn't on Kafka. Restart it and the event is delivered (13 s including JVM startup). It was safe in MySQL all along.

**In simple words.** Don't post the letter yourself. Drop it in the office outbox tray in the same motion as filing the paperwork. If you collapse right after, the letter is still in the tray, and the mail clerk sends it on the next round.

**The concept.**
- The event is a **row** written in the business transaction: both happen or neither does.
- A separate **relay** reads pending rows, publishes them and marks them published.
- Delivery is **at-least-once**: a crash after sending but before marking sends the row again.
- The API no longer depends on Kafka. Exit criterion 2: all three brokers stopped, 15 API calls all succeed, and the backlog drains when the brokers come back.

**Where in the code.**
- `libs/paystream-outbox/.../OutboxWriter.java`: `Propagation.MANDATORY`, so calling it outside a transaction throws.
- `PaymentService`, `ExpirySweeper`, `ApiKeyService`, `RegistrationService` call `outbox.append(...)`.
- `OutboxConventions.assertNoDirectPublishing` fails the build if business code imports `KafkaTemplate`.

**"Ohh, so this is that":** the outbox turns "write + send" into "write" (now) and "send" (later, retried).

**Interview answer.** "We insert the event into an outbox table in the same transaction as the state change, and a relay publishes it afterwards. That gives atomicity between state and event, at the price of at-least-once delivery and a little latency, so consumers must be idempotent."

---

## 3. Polling relay vs CDC

**Paystream example.** Our relay polls `outbox_events` every 100 ms when idle. Debezium would instead read MySQL's binlog and stream every new outbox row to Kafka.

**In simple words.** The mail clerk can walk past the tray every few seconds (polling), or a sensor in the tray can ring a bell when a letter lands (CDC).

**The concept.**

| | Polling relay | CDC (Debezium) |
|---|---|---|
| Latency | poll interval + send | binlog lag (lower) |
| Infrastructure | none beyond the service | Kafka Connect cluster, binlog access |
| Ordering | by our `id` | by binlog position |
| DB load | an indexed range scan per poll | reads the binlog |

**Where in the code.** `OutboxRelay` (the loop); `idx_outbox_pending` makes the poll an index range scan (EXPLAIN-tested in 6a).

**"Ohh, so this is that":** polling is "go and look", CDC is "get told".

**Interview answer.** "We started with a polling relay because it needs no extra infrastructure and the latency was acceptable: revocations reach the gateway in about 130 ms in our E2E. CDC is the upgrade path when polling load or latency matter, at the cost of running Kafka Connect."

---

## 4. At-least-once, and where duplicates come from

**Paystream example.**

```
t0  relay sends payment.created (event_id evt_A); Kafka stores it
t1  the ack is in flight; the relay process dies
t2  the new leader sees evt_A still pending → sends it again
```

Kafka now holds `evt_A` twice. Nothing is broken. That's the contract.

**In simple words.** If you're not sure the letter arrived, you send it again. The receiver may get two copies, but never zero.

**The concept.**
- **At-most-once**: send, then mark (or never retry). Loses messages.
- **At-least-once**: mark only after the ack. Duplicates possible. **This is ours.**
- **Exactly-once** across a DB and a broker doesn't exist without the consumer's help. "Effectively once" = at-least-once delivery + an idempotent consumer.

Duplicate sources in Paystream:
- a relay crash between send and mark;
- a fenced ex-leader (lesson 6);
- a send that timed out but actually succeeded;
- a consumer that crashes after its side effect but before committing its offset.

**Where in the code.** `OutboxRelay` marks only the acknowledged **prefix** (rows 1 and 2 ok, 3 failed, 4 and 5 ok → marks 1 and 2 only). That keeps order, at the cost of resending 4 and 5.

**"Ohh, so this is that":** at-least-once = "never zero, maybe two".

**Interview answer.** "Our pipeline is at-least-once by design. We dedupe at the consumer by `event_id`, or make the effect idempotent, like deleting a cache entry. Phase 7 adds an inbox table for consumers whose effect is a DB write."

---

## 5. Why `SKIP LOCKED` on every instance breaks an ordered log

**Paystream example.** Two payment-service instances, each running `SELECT … FOR UPDATE SKIP LOCKED LIMIT 50`:

```
t0  instance A locks rows 1..50 (row 37 = pay_X created)
t1  instance B skips them, locks 51..100 (row 63 = pay_X cancelled)
t2  B's network is faster: Kafka gets "cancelled" before "created" for pay_X
```

**In simple words.** Two clerks split the tray: one takes the top half, one the bottom. If the second one walks faster, a reply can arrive before the letter it answers.

**The concept.** `SKIP LOCKED` is a great **work-queue** pattern when items are independent. An outbox is an **ordered log per aggregate**, so parallel relays need partitioning by key (shard the relay by key hash) or a single leader. We chose one leader per service (P6-1). It also avoided the blueprint's second flaw: holding row locks during Kafka I/O.

**Where in the code.** `RelayLease`, `LeaseKeeper`; 6a's IT relays 1,000 rows over 50 aggregates and checks per-key order on the broker.

**"Ohh, so this is that":** `SKIP LOCKED` = "parallel and unordered"; an outbox needs "ordered per key".

**Interview answer.** "Competing relays with SKIP LOCKED can reorder events of one aggregate across batches. We run one relay per service, elected by a DB lease. If that becomes the bottleneck, we shard the relay by key hash, which keeps per-key order."

---

## 6. Leases, clocks and fencing tokens (the paused leader)

**Paystream example.**

```
t0   relay-1 holds the lease (token 7) until t0+10 s
t3   relay-1 freezes (long GC pause, VM paused)
t10  lease expires; relay-2 takes it: token 8
t11  relay-2 publishes rows 40..60 and marks them
t12  relay-1 wakes up, still believing it leads, tries "mark rows 40..45 published"
```

Its `UPDATE … WHERE … AND (SELECT token FROM outbox_relay_lease) = 7` matches **0 rows**. The stale leader's write is refused.

**In simple words.** A hotel key card stops working the moment the room is re-assigned, even if the old guest still has the card in their pocket.

**The concept.**
- A **lease** is a lock with an expiry, so a dead holder can't block forever.
- Expiry depends on **clocks**, so we use the **database's** clock (one clock, not one per instance).
- A paused holder can still act after expiry. A **fencing token** (incremented on every takeover) is checked by the **resource**, so the stale holder's writes fail.
- Duplicates on Kafka are still possible. Wrong marks are not.

**Where in the code.** `RelayLease` (DB-clock acquire and renew, token + 1 on takeover), `Fence`, `OutboxRepository.markPublished` (fenced). Metric `paystream_outbox_fenced_total`.

**"Ohh, so this is that":** the lease decides who *should* act; the token stops the one who *shouldn't*.

**Interview answer.** "A lease alone isn't safe: a process can pause past its expiry and resume believing it still holds it. So every write carries a monotonically increasing fencing token, and the database rejects writes with an old token. That's Kleppmann's argument against Redlock-style locks."

---

## 7. Ordering proofs with optimistic locking

**Paystream example.** A cancel and the expiry sweeper race on `pay_X` (version 0). Both run `UPDATE … SET version = 1 WHERE version = 0`. Only one succeeds. The loser's transaction rolls back **including its outbox insert**, so exactly one terminal event exists, carrying version 1. `PaymentEventsIT` runs this race on 10 payments.

**In simple words.** Two people try to edit the same page of a shared notebook, and each says "I'm editing version 0". The first one to save wins; the second is told "the page changed, start again", and their note to the office goes in the bin with their edit.

**The concept.**
- `aggregate_version` in the event comes from `@Version` **after a flush**, so it is the version that was just written. Without the flush it was the old one (mutation MB2).
- Consumers can then drop anything with `aggregate_version ≤ what I applied`.

**Where in the code.** `PaymentService.cancel` (`payments.flush()` before `outbox.append`); `ExpirySweeper` (flush the batch, then append).

**"Ohh, so this is that":** the version that wins the row also wins the event.

**Interview answer.** "Because the event is written in the same transaction as an optimistically locked update, the losing writer's event is rolled back with it. Events carry the post-update version, so consumers can discard stale or duplicate events by comparing versions."

---

## 8. Work queue vs broadcast (consumer groups)

**Paystream example.** Three gateways, `merchant.events` with 3 partitions, key `key_7QX2` on partition 1. In **one consumer group**, only the gateway that owns partition 1 hears `api_key.revoked`. The other two keep the key in their in-process cache (L1).

6c runs two listeners on every gateway:

| | L2 cleaner | L1 broadcast |
|---|---|---|
| Kafka mode | group `api-gateway` | no group, all partitions assigned |
| Who handles a message | one instance | every instance |
| Starts at | committed offset | end of the log |
| Commits | after the Redis `DEL` | never |

E2E: revoke → `401` in 134 ms. IT: **two** gateway instances both reject, with L1 TTL raised to 60 s, so it can't be the TTL.

**In simple words.** One noticeboard in the office (Redis) and a sticky note on every desk (L1). Fixing the noticeboard is one person's job, and if they're out it's still on their to-do list tomorrow. Every desk must fix its own sticky note, but a new desk has no old notes.

**The concept.** A **consumer group** = *competing consumers*: partitions are shared out, and each message is processed once per group. **Independent consumers** (different groups, or no group with manual assignment) = *publish-subscribe*: each gets everything. Kafka does both; the group id decides.

**Where in the code.** `services/api-gateway/.../auth/revocation/`: `KafkaRevocationConfig` (two containers), `RevocationL2Cleaner`, `RevocationBroadcastListener`. Mutation MC1 (give the broadcast a group) is caught.

**"Ohh, so this is that":** same group = share the work; no group = everyone gets a copy.

**Interview answer.** "Consumer groups load-balance, which is wrong for cache invalidation on N instances. We use a durable group for the shared Redis cache, which must not miss anything, and a group-less broadcast for each instance's local cache, which only needs messages from 'now on' because a fresh instance has an empty cache."

---

## 9. Blocking vs non-blocking retry, poison messages, DLT

**Paystream example.**
- **Redis paused:** the L2 cleaner retries 200 ms, 400 ms, 800 ms … capped at 5 s, **forever**. Its lag stays 1 until Redis is back (IT and E2E).
- **Undecodable bytes:** retrying can never help. The message goes to `paystream.merchant.events.v1.api-gateway.dlt` straight away, with `kafka_dlt-*` headers. The valid revocation behind it on the same partition is processed normally.

**In simple words.** If the post office is closed, you wait and try again: the letter is fine, the world isn't. If the letter is written in a language nobody reads, waiting won't help. Put it in a "needs a human" box and carry on with the rest.

**The concept.**

| | Blocking retry (ours) | Non-blocking retry topics |
|---|---|---|
| Order | kept | lost (later messages overtake) |
| A stuck message | blocks its partition | doesn't block |
| Good for | revocations, ledger, anything ordered | notifications, webhooks (Phase 10) |

- **Poison message**: one that will fail every time. Retrying it forever blocks everything behind it.
- **DLT**: a parking topic for poison, owned by the consumer, alerting on any increase.
- **Classify by allow-list:** retry only what you *know* is transient (`CacheUnavailableException`). Treat everything else, including bugs, as "park it", or one `NullPointerException` blocks a partition forever.

**Where in the code.** `KafkaRevocationConfig.l2ErrorHandler` (`defaultFalse()` + `addRetryableExceptions`); runbook: "A dead letter appeared". Mutations MC3, MC4 and MC5 are caught.

**"Ohh, so this is that":** wait out the weather, park the gibberish.

**Interview answer.** "We split failures into transient and poison. Transient ones get blocking exponential retry, which keeps per-key order. Poison goes to a dead-letter topic immediately with the exception in headers, and the partition moves on. The retryable set is an explicit allow-list so a code bug doesn't become an infinite retry."

---

## 10. Expand / contract deployments

**Paystream example.** Removing Redis pub/sub took three commits, deployed in this order:

```
1. gateways: + Kafka listeners, pub/sub listener kept      (expand: both signals work)
2. merchant-service: stops DEL + PUBLISH                   (switch)
3. gateways: − pub/sub listener                            (contract)
```

Deploy 2 before 1 and, between the two deploys, a revocation is published only on Kafka (nobody is listening) and never on pub/sub (no longer sent). The gateways keep the key until the L2 TTL (≤ 5 min).

**In simple words.** Moving house: first get the new address working and forward the mail, then tell everyone the new address, and only then close the old mailbox.

**The concept.** **Expand/contract** (also "parallel change"): add the new path alongside the old, migrate the producers, then remove the old path. Each step is deployable and reversible on its own. It's the same idea as zero-downtime DB migrations: add the column, backfill, switch reads, drop the column.

**Where in the code.** The three commits of PR 6c; `docs/phases/phase-06-outbox.md` §2.11, §14.1.

**"Ohh, so this is that":** never remove the old road until nobody drives on it.

**Interview answer.** "To replace an integration without downtime, I add the new consumer first, switch the producer second, and remove the old consumer last. Each step is a separate deploy, so a rolling deployment never has a producer talking to nobody."

---

## 11. Why the inbox waited for its first user

**Paystream example.** The blueprint's inbox makes a consumer's **database** side effect happen once. Phase 6's only consumer is the gateway, which has no database, and evicting a cache twice is the same as once. Building the inbox now would mean guessing its contract.

**In simple words.** Don't build a garage before you know what car is coming.

**The concept.** YAGNI with a twist: the **table** contract is designed (§4.3), but the **library** is built with its first consumer (payment-service, Phase 7), whose real needs (stale-reply checks, per-payment retry) shape it.

**Where in the code.** Nowhere yet, deliberately (P6-8).

**"Ohh, so this is that":** design the contract early, write the code when someone uses it.

**Interview answer.** "Our first consumer was naturally idempotent, so an inbox would have been code for an imaginary user. We fixed the table design and build the library with the first consumer that writes to a database."

---

## Self-check questions

Write your answers as **t0/t1/t2 timelines** where a question asks "what happens".

1. Kafka is down. A merchant creates a payment, then Kafka comes back. What is in `outbox_events` (pending/published, `publish_attempts`) at each step? When does the API return?
2. The relay leader sends rows 10–14. Kafka acks 10, 11, fails 12, acks 13, 14. Which rows are marked? What does the topic look like after the next round? Is that a problem, and for whom?
3. relay-1 (token 7) pauses for 15 s, and relay-2 takes over (token 8). Give the timeline up to relay-1 waking and trying to mark. What prevents damage, and what damage *can* still happen?
4. Why is the gateway's L1 listener allowed to start at the end of the log and never commit, while the L2 cleaner must do neither?
5. A gateway bug throws `NullPointerException` for one revocation. What happens with our classification, and what would have happened with "retry everything except known poison"?
6. You deploy merchant-service (step 2) before the gateways (step 1). A key is revoked 30 s later. How long does the leaked key keep working, and what bounds it?
7. (Design) A new `payment.refunded` consumer sends an email. Would you use blocking retry or retry topics? A DLT? What makes the email "once"?
