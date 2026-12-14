# Phase 5: Concepts (Kafka, event contracts, compatibility)

Every lesson has the same shape, so you can connect the idea to its name:

1. **Paystream example**: something that actually happens in our system.
2. **In simple words**: the idea without jargon.
3. **The concept**: the technical name and how it works.
4. **Where in the code**: the file to open.
5. **"Ohh, so this is that"**: one line to remember it by.
6. **Interview answer**: how to say it in 30 seconds.

Read the lessons in order. Paths are relative to `libs/paystream-event-contracts/src/main/java/com/paystream/events/` unless stated otherwise.

---

## 1. Event, command, message

**Paystream example.** Two Kafka messages Paystream will send:
- `payment.cancelled` says "payment `pay_A` **was** cancelled".
- `AuthorizePayment` (the saga phase) says "authorization-service, **please** authorize `pay_A`".

**In simple words.** A newspaper headline reports something that already happened. Anyone can read it, and the writer doesn't care who does. An order to a waiter asks one particular person to do something, and you expect an answer.

**The concept.**
- An **event** is a fact in the past tense. It has many possible readers, and the producer doesn't know them. It can't be refused, because it already happened.
- A **command** is a request in the imperative. It has one intended handler, and it can be rejected.
- Both travel as **messages**: Kafka doesn't know the difference. The difference is in the name and in who owns the contract. The producer owns an event's schema; the handler owns a command's.

**Where in the code.** `EventType.java` lists the events. Commands arrive with the saga phase.

**"Ohh, so this is that":** an event is a newspaper, a command is a phone call.

**Interview answer.** "Events are past-tense facts with any number of subscribers, owned by the producer. Commands are requests to one handler, which may refuse them. We name them differently (`payment.cancelled` vs `AuthorizePayment`) so nobody confuses 'tell' with 'ask'."

---

## 2. The envelope

**Paystream example.** The ledger receives an event. Before it looks at the amount, it needs to know:
- whether it has seen this event before (`event_id`);
- which payment it is about (`aggregate_id`);
- whether it is older than what it already applied (`aggregate_version`);
- whether it is test or live (`livemode`);
- which request started it (`correlation_id`).

**In simple words.** An envelope has the same boxes on every letter: sender, recipient, stamp, date. What's inside differs. The post office only reads the envelope.

**The concept.**
- Every Paystream event is the same **envelope** around a type-specific `data` payload.
- The envelope fields are what generic infrastructure needs: dedupe, ordering, routing, tracing, tenancy.
- `event_type` and `event_version` are also copied into Kafka **headers**, so a tool can route or skip a message without parsing it.

**Where in the code.** `EventEnvelope.java` (the constructor rejects an envelope that disagrees with its payload); `paystream-events/schemas/envelope/v1/r1.json`.

**"Ohh, so this is that":** the envelope is for machines, `data` is for the business.

**Interview answer.** "Every event has a standard envelope: a unique event id for idempotent consumers, the aggregate id and version for ordering and stale-event detection, tenant and mode, and correlation and causation ids for tracing. Type and version are duplicated in headers for cheap routing."

---

## 3. Partitions, keys and ordering

**Paystream example.** `payment.created` and then `payment.cancelled` for `pay_A`. If the ledger saw "cancelled" first, it would reject it as an illegal transition and the payment's history would be wrong.

**In simple words.** A supermarket with 12 checkout lanes. Customers in one lane are served in order, but nobody can say whether lane 3's customer finishes before lane 7's. If all of one family's shopping goes through the same lane, it stays in order.

**The concept.**
- A topic is split into **partitions**. Kafka orders messages **only within one partition**.
- The producer picks the partition from the **key**: hash(key) mod partitions. Same key, same partition, ordered.
- So the key must be **whatever needs ordering**: the payment for payment events, and the merchant for merchant events. A merchant's key events must stay in order relative to each other ("created, then revoked") even though they are different keys (§2.7).
- **Never add partitions to a keyed topic casually.** hash mod 12 ≠ hash mod 24, so keys move, and for a moment old and new messages for one key sit in different partitions.

**Where in the code.** `TopicSpec.keyFor`; `Topics.java`; `TopicsTest` pins the partition counts. Broker proof: `EventRoundTripIT.eventsOfOnePaymentArriveInOrder` (100 events, one partition, in order) and the E2E "same key, same partition".

**"Ohh, so this is that":** the key is the family, the partition is the lane.

**Interview answer.** "Kafka orders only within a partition, and the key chooses the partition. We key by the entity whose events must stay ordered: payment_id for payment events, merchant_id for merchant events. We size partitions up front, because adding partitions remaps keys."

---

## 4. Replication, ISR, `acks=all`, `min.insync.replicas`

**Paystream example.** The E2E script stops `paystream-kafka-3`. A `payment.cancelled` is still accepted with `acks=all`, and the topic reports 12 under-replicated partitions until the broker comes back.

**In simple words.** You keep three copies of an important document in three offices. "Saved" means at least two offices have confirmed. If one office burns down, you still have a copy. If two are closed, you refuse to accept new documents rather than keep just one copy.

**The concept.**
- **Replication factor 3**: each partition has a leader and two followers.
- **ISR** (in-sync replicas): the replicas that are caught up with the leader.
- **`acks=all`**: the producer gets "OK" only when every ISR member has the write.
- **`min.insync.replicas=2`**: if the ISR shrinks below 2, the broker **refuses** writes (`NotEnoughReplicas`).
- Together: an acknowledged event survives the loss of any one broker. Refusing writes when two brokers are down is correct, not a bug, because accepting a write that one more failure would lose is worse. The outbox will hold events in MySQL until Kafka can take them.

**Where in the code.** `application.yml` of each service (`spring.kafka.producer.acks: all`). Topics take RF and min ISR from the broker defaults (Compose: 3/2 full, 1/1 lite) unless `KAFKA_TOPIC_*` is set. See `KafkaTopicsConfig`. Proof: `scripts/e2e/phase-05.sh`, last section.

**"Ohh, so this is that":** `acks=all` + min ISR 2 means "saved" means "saved twice".

**Interview answer.** "RF 3, min.insync.replicas 2 and acks=all: a write is acknowledged only once two replicas have it, so losing any single broker loses no acknowledged data. With two brokers down, the producer is refused rather than silently under-replicated."

---

## 5. Producer idempotence (and what it does *not* give you)

**Paystream example.** The producer sends batch #7. The broker writes it, but the reply is lost, so the producer retries. Without idempotence, the batch is written twice. Our mutation test also showed that Kafka **refuses** `acks=1` together with idempotence: the producer won't even start.

**In simple words.** Every letter carries "sender 42, letter number 7". The post office throws away a second "letter 7 from sender 42".

**The concept.**
- `enable.idempotence=true` gives the producer an id, and each partition gets sequence numbers. The broker drops duplicates and out-of-order sequences.
- With `max.in.flight.requests.per.connection ≤ 5`, retries can't reorder messages either.
- **Scope:** one producer session, producer → broker only. It does **not** stop *our code* from sending the same event twice: the outbox relay can crash after sending and before marking the row. That's why consumers must be idempotent (the inbox, Phase 6).

**Where in the code.** `application.yml`: `enable.idempotence: true`, `max.in.flight.requests.per.connection: 5`. Test: `EventRoundTrip.assertContractedSettings`.

**"Ohh, so this is that":** idempotence removes the network's duplicates, not your application's.

**Interview answer.** "Producer idempotence uses producer ids and sequence numbers so broker-side retries don't duplicate or reorder messages within a partition. It's per producer session and doesn't cover application-level resends, so consumers still deduplicate by event id."

---

## 6. Consumer groups and offsets: commit after the database

**Paystream example (Phase 6).** The ledger reads `payment.captured`, writes journal lines to MySQL, and then tells Kafka "I'm done up to offset 812".

**In simple words.** A bookmark in a book. You move it after you've read the page. If you move it first and fall asleep, you skip a page forever.

**The concept.**
- A **consumer group** shares a topic's partitions among its instances. The **offset** is the group's bookmark per partition.
- Auto-commit moves the bookmark on a timer, possibly **before** the work is done. A crash then loses messages.
- So: `enable.auto.commit=false`, and commit **after** the DB transaction commits. A crash between the two means the message is redelivered: **at-least-once**. Redelivery is harmless because the consumer is idempotent (inbox table, Phase 6).
- `auto.offset.reset=earliest`: a brand-new group starts from the oldest message rather than silently skipping everything already there.

**Where in the code.** `application.yml` `spring.kafka.consumer.*` and `listener.ack-mode: record`.

**"Ohh, so this is that":** move the bookmark after reading the page, and make re-reading a page harmless.

**Interview answer.** "Disable auto-commit and commit offsets only after the database commit. A crash in between causes a redelivery, never a loss. Redelivery is made harmless by an idempotent consumer keyed on event id."

---

## 7. Backward, forward, full compatibility (with timelines)

**Paystream example.** payment-service v13 adds a field to `payment.cancelled`.
- **t1:** the ledger, still on last week's build, reads a v13 message. The old reader meets a new writer: **forward compatibility**.
- **t2:** the ledger deploys and resumes at its offset, reading messages written yesterday by v12. The new reader meets an old writer: **backward compatibility**.
- **t3:** someone replays 7 days of the topic to rebuild a report. The new reader meets many old writers.

**In simple words.** A form gets a new optional box. People with old printouts can still read new forms (they ignore the box they don't have). People with the new printout can still read old forms (the new box is just empty). Making a box **mandatory**, or renaming one, breaks one side or the other.

**The concept.**
- Within one `event_version` we allow only **full-compatible** changes: add **optional** fields, add enum values (if readers accept unknown ones), and edit descriptions.
- Anything else needs a new `event_version`, published **alongside** the old one until every consumer has moved over. Changing the key needs a new topic.
- Released schema files are **immutable**. A compatible change is a new **revision** file (`r2.json`), so the old one still exists to test against.

**Where in the code.**
- Rules: design §2.6.
- Checker: `src/test/.../SchemaEvolution.java`, with every rule tested in `SchemaEvolutionTest`.
- Both directions: `CompatibilityTest` (including `addingAnOptionalFieldWorksInBothDirections`).
- Immutability: `schemas.lock` + `SchemaLockTest`.

**"Ohh, so this is that":** in a log, the reader can be older *or* newer than the writer, so you need both directions.

**Interview answer.** "Because a topic retains messages and services deploy independently, readers can be older or newer than writers. We require full compatibility within a version: only optional additions. Breaking changes get a new event version, dual-published during migration. Released schemas are immutable files with a hash lock, and CI checks each new revision against the previous one."

---

## 8. Tolerant reader (and why it's the opposite of Phase 3)

**Paystream example.** A new status, `PARTIALLY_CAPTURED`, arrives at a consumer that doesn't know it. The consumer reads it as `UNKNOWN` and carries on. It doesn't crash and it doesn't stop the partition.

**In simple words.** Be strict about what strangers hand you at the door. Be relaxed about extra notes your own colleagues scribble on a memo.

**The concept.**
- Internal event readers ignore unknown fields and map unknown enum values to `UNKNOWN`. An unknown type or a higher version is **skipped, counted and committed**: `DecodeResult.Unknown`.
- Phase 3's public API is the opposite: it rejects unknown fields (`"amout"`) with 400, because that input is untrusted and a typo there would silently lose money.
- Still strict here: wrong types (`"125000"` as text), duplicate keys, missing required fields, bad IDs. Those are `Malformed`.

**Where in the code.** `EventCodec.java` (mapper settings), `DecodeResult.java`; tests in `CompatibilityTest` and `EventCodecTest`.

**"Ohh, so this is that":** strict at the edge, tolerant inside, but never sloppy about types.

**Interview answer.** "Our consumers are tolerant readers: unknown fields are ignored, unknown enum values become UNKNOWN, and unknown event types are skipped. That's what lets producers evolve without coordinated deploys. Our public API is strict, because its input is untrusted."

---

## 9. Schema-first vs code-first, and why JSON and not Avro

**Paystream example.** Someone renames `cancelledAt` to `canceledAt` in the Java record. With schemas generated from code, the schema would quietly change too and everything would look green. With a hand-written schema, the build fails: our mutation M1 broke 9 tests.

**In simple words.** The contract is the signed paper, not whatever the lawyer happens to say today.

**The concept.**
- **Schema-first**: a hand-written JSON Schema is the contract. The Java record must match it, and golden samples prove both.
- **JSON + JSON Schema** (decision P5-1): readable in Kafka UI and in logs, and no extra infrastructure. The compatibility guarantee comes from build-time tests.
- **Avro + Schema Registry**: compact binary and compatibility checked by the registry at publish time. The cost is a stateful service to run, secure and back up. Worth it at high volume, or with many teams in many repositories. Not here.

**Where in the code.** `paystream-events/schemas/**`, `paystream-events/samples/**`; `SchemaSampleAgreementTest`, `CodecRoundTripTest`.

**"Ohh, so this is that":** the schema is the contract; code is just one implementation of it.

**Interview answer.** "We're schema-first with JSON Schema: hand-written schemas, records and frozen golden samples kept in agreement by tests, and compatibility enforced in CI. Avro with a registry is the better choice at higher volume or across many repositories; for us it would add infrastructure without adding a guarantee."

---

## 10. Compaction vs deletion: the revocation trap

**Paystream example.** Acme revokes `key_A` and then creates `key_B`. Both events have the key `mer_acme`. On a **compacted** topic, the log cleaner keeps only the last message per key (`created key_B`). A new gateway that rebuilds its state from the topic never learns that `key_A` was revoked.

**In simple words.** Compaction is "keep only the latest letter from each sender". Perfect if each letter is the sender's complete current address. Dangerous if the letters are about different things.

**The concept.**
- `cleanup.policy=compact` is for **changelogs**, where the last value per key is the whole truth (for example, "current settings of merchant X").
- `merchant.events` is a stream of **different facts** that share a key, so it uses `delete` with 7-day retention. The blueprint said "compacted"; Phase 5 fixed that (decision P5-7).

**Where in the code.** `Topics.MERCHANT_EVENTS`, `TopicsTest.merchantEventsAreDeletedNotCompacted`; E2E checks `cleanup.policy=delete`.

**"Ohh, so this is that":** compaction keeps the latest *state*, so it's only safe when each message is a whole state.

**Interview answer.** "Compaction keeps the last record per key, so it only fits topics where each record is the full current state of that key. An event stream where one key carries different facts must use time-based deletion, or you silently lose facts like a key revocation."

---

## 11. The dual-write problem (why the outbox is next)

**Paystream example.** payment-service commits `AUTHORIZATION_PENDING`, then the pod is killed before it sends `AuthorizePayment` to Kafka. The payment waits forever and the bank was never asked. Sending first and committing second fails the other way: the card is charged for a payment that rolled back.

**In simple words.** Two notebooks, and you must write in both. If you're interrupted between the two, they disagree, and nothing tells you.

**The concept.**
- MySQL and Kafka have no shared transaction, so "write the DB, then publish" is a **dual write**.
- The **transactional outbox** writes the event into an `outbox` table **in the same MySQL transaction** as the state change. A relay copies it to Kafka later and retries until it succeeds. Result: both happen or neither, and delivery is at-least-once.
- That's why Phase 5 builds contracts and plumbing but publishes nothing from business code, and why the roadmap now puts the outbox (Phase 6) **before** the saga (7) and the ledger (8): decision P5-10.

**Where in the code.** Nothing yet, on purpose. Design §2.9. Phase 6 builds it.

**"Ohh, so this is that":** one transaction, one notebook; the relay copies it to the second notebook later.

**Interview answer.** "Writing to the database and publishing to Kafka can't be atomic, so one can succeed without the other. We use a transactional outbox: the event is written in the same DB transaction and relayed to Kafka with retries, giving at-least-once delivery, and consumers deduplicate."

---

## 12. Contract tests in a monorepo (the trap)

**Paystream example.** payment-service and the ledger both depend on `paystream-event-contracts`. Rename a field, and both compile against the new name. The build is green. Then, during a rolling deploy, old ledger pods read new messages and fail.

**In simple words.** Testing that two people speak the same language by checking they both use today's dictionary misses the person who'll read your letter next week with last week's dictionary.

**The concept.** Compare the current code with **frozen artefacts from earlier releases** (locked schemas and golden samples), never code with code. That gives you what consumer-driven contract tools (Pact) give across repositories, with no extra infrastructure. Consumers can load the same samples from the jar (`ContractFiles.samples()`) in their own tests.

**Where in the code.** `ContractFiles.java`, `CompatibilityTest`, `SchemaLockTest`.

**"Ohh, so this is that":** compatibility is between *versions*, so test against the old version's files.

**Interview answer.** "In a monorepo both sides compile against the same contract version, so compile-time checks can't catch a breaking change. We test the current code against frozen, hash-locked schemas and samples from every earlier release, which catches rolling-deploy and replay breakage."

---

## Self-check (answer with t0/t1/t2 timelines, not headlines)

1. The ledger is down for two hours, then restarts. Walk through what happens to the `payment.captured` events published meanwhile: offsets, redelivery, and what makes a duplicate harmless.
2. payment-service wants to change `amount` from minor units (`125000`) to a decimal string (`"1250.00"`). Why is that the most dangerous kind of change? What exactly would you release, in which order, and when can the old shape be retired?
3. Two brokers of three are down and the producer is refused with `NotEnoughReplicas`. Why is that the right behaviour? What should happen to the event the business logic wanted to publish (now, and after Phase 6)?
4. Someone suggests keying `payment.events` by `merchant_id` "so a merchant's events are together". What breaks, and what gets better?
5. A consumer with a strict enum (no `UNKNOWN`) is deployed. payment-service adds the status `PARTIALLY_CAPTURED`. Describe t0 to t3, and what the partition looks like by t3.

<details>
<summary>Model answers (try first)</summary>

1. **t0** the ledger's group last committed offset 812 on partition 5. **t1** payment-service keeps publishing; the messages stay in Kafka (7-day retention). **t2** the ledger restarts, the group resumes at 813, and it reads the backlog in order per partition. If it crashed after posting 900 but before committing 900, then at **t3** it re-reads 900. The inbox insert (PK on `event_id`) in the same DB transaction fails, so the ledger skips the duplicate and commits the offset. Two hours of lag is fine; seven days would not be (retention), which is why lag is alerted on.
2. The field keeps its name but changes its meaning. The lucky case: an old reader fails to parse `"1250.00"` (text where it expects a number) and the partition stalls. The unlucky case: someone keeps a number but changes the unit, writing `1250` for ₹1,250.00. An old reader books ₹12.50, with no error anywhere. Silent wrong money. Release `payment.cancelled` **v2** with the new shape, and **dual-publish** v1 and v2 from the same outbox row. Consumers move to v2 one by one (an unknown v2 is skipped by old readers). When no consumer reads v1, and the topic retention has passed since the last reader moved, stop publishing v1. Never "fix" v1 in place.
3. With RF 3 and min ISR 2, two brokers down means only one copy exists. Accepting the write would make "acknowledged" mean "one disk away from lost". Refusing is honest. **Now (Phase 5)** nothing publishes from business code. **After Phase 6** the event is already safe in the `outbox` table (same transaction as the state change). The relay keeps retrying and publishes when the brokers return. No data loss and no dual write.
4. All of a big merchant's events would land in **one** partition: a hot partition, and no parallelism within that merchant. The order between different payments of one merchant (rarely needed) would get better. The per-payment order still holds (same merchant implies same partition), so correctness survives, but throughput and lag for large merchants get worse. Ordering is needed per payment, so the key is `payment_id`.
5. **t0** the new status is deployed. **t1** the first `PARTIALLY_CAPTURED` event arrives, the strict consumer throws, and its blocking retry retries the same record. **t2** retries are exhausted: the message goes to the DLT (Phase 6) or, without a DLT, the consumer stops. **t3** every later event on that partition waits behind it: lag grows for one-twelfth of all payments. With `UNKNOWN`, t1 just maps the value and continues. That's why open enums are a rule, not a style choice.

</details>
