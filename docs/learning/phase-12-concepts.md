# Phase 12: Concepts (CQRS: a read side you can throw away and rebuild)

Every lesson has the same shape, so you can connect the idea to its name:

1. **Paystream example**: something that actually happens in our system.
2. **In simple words**: the idea without jargon.
3. **The concept**: the technical name and how it works.
4. **Where in the code**: the file to open.
5. **"Ohh, so this is that"**: one line to remember it by.
6. **Interview answer**: how to say it in 30 seconds.

Design: [`docs/phases/phase-12-cqrs-reporting.md`](../phases/phase-12-cqrs-reporting.md) (decisions P12-1..12 in §11; what was built in §12–§14). Background: blueprint FR-7, FR-9, §9.3, §19.2 row 12.

---

## 1. CQRS: separate the model you write from the model you read

**Paystream example.** payment-service is built to change one payment safely: a saga, version checks, an outbox. A merchant's dashboard asks something else: "my last 20 payments, newest first, only CAPTURED, with the fee", and "how many payments per day this month, in India's time". reporting-service answers those from its own tables, built from the events payment-service and ledger-service already publish.

**In simple words.** The kitchen cooks orders one at a time. The menu board on the wall is a summary someone keeps up to date. You read the board, not the kitchen's order slips.

**The concept.**
- **Command side** (writes): normalised, guarded, the source of truth.
- **Query side** (reads): tables shaped for each screen (`payment_read_model`, `merchant_stats_15m`), filled by a consumer.
- It is **not event sourcing** (ADR-007). payment-service still stores current state. The events are notifications we *also* keep, not the source of truth.
- **The cost:** a second copy of the data that is a little behind (lesson 3), and a way to rebuild it (lesson 10).

**Where in the code.** `services/reporting-service`: `messaging/ReportingListener` (in), `projection/Projector` (how a row changes), `query/` (the read API).

**"Ohh, so this is that":** a materialised view that lives in another service and is fed by events.

**Interview answer.** "CQRS splits the write model from read models shaped for queries. We kept the writes in payment-service and built a reporting service from its events. The price is eventual consistency and the duty to rebuild the read side. In exchange, a heavy report never touches the payment database's locks."

---

## 2. Do we even need a new service? (read replica vs projection)

**Paystream example.** The blueprint itself says a MySQL read replica would serve history at our scale (P12-1). We built a service anyway, because a summary needs **fees from the ledger and statuses from payments in one row**, and a replica of `payment_db` doesn't have the fees. A replica would still be the right answer for "the same query, but off the primary".

**In simple words.** If you only need a photocopy, use the photocopier. If you need the pages of two books merged into one summary, someone has to write it.

**The concept.**
- **Read replica:** the same schema, a little behind, no code. It serves queries the primary could answer.
- **Projection:** a new schema made from several sources, with code to maintain. It serves queries no single source can answer well.
- Challenge every new service: what does it give that a replica, an index or a cache wouldn't?

**Where in the code.** Phase doc §2.1.

**"Ohh, so this is that":** the replica copies one table; the projection joins two services.

**Interview answer.** "First I'd ask whether a read replica or an index is enough. We needed data from two services in one row, so a projection paid for itself. If we only needed to offload the same query, a replica is cheaper."

---

## 3. Eventual consistency, as the merchant sees it

**Paystream example.** At t0 a merchant creates a payment. At t0 + 50 ms, `GET /v1/payments/{id}` (payment-service) already says CAPTURED. The list (`GET /v1/payments`, reporting) shows it at about t0 + 300 ms, once the events have travelled outbox → Kafka → consumer. The E2E prints the lag it saw on your machine.

**In simple words.** The bank app shows your card payment at once, and in your monthly statement a moment later.

**The concept.**
- One entity: read it from the source (`/{id}` stays on payment-service, P12-6). That's **read-your-writes** for the thing you just changed.
- Lists and reports: from the projection, **seconds behind** at worst.
- Measure "behind" (lesson 12) instead of promising it.

**Where in the code.** Gateway `RoutesConfig`: route `reporting` (list, reports) before route `payments` (everything else).

**"Ohh, so this is that":** the receipt is instant, the statement is batched.

**Interview answer.** "Single-entity reads go to the source of truth, so users see their own writes. Lists and analytics come from the projection, which is eventually consistent, and we measure how far behind it is."

---

## 4. Inbox and archive in one table

**Paystream example.** Kafka delivers `payment.captured` twice: a rebalance happened after the database commit and before the offset commit. `event_log` has a unique `event_id`, so the second INSERT fails. The transaction applies nothing, and the duplicate is skipped (F12-a).

**In simple words.** A guest book at the door. If your name is already in it, you don't get a second welcome drink.

**The concept.**
- **Inbox:** "have I processed this message?" (unique key, in the same transaction as the effect).
- **Archive:** keep every event's bytes, so you can replay them later (lesson 10). Kafka keeps them only 7 days (P12-2).
- Same row, two jobs: `event_log` is append-only for the app (grants: no UPDATE, no DELETE). The facts can't be edited by the code that reads them.

**Where in the code.** `archive/EventArchive.append`, `projection/EventApplier`, `deploy/docker-compose/mysql/init/04-reporting-grants.sql`.

**"Ohh, so this is that":** an idempotency key for consumers, kept forever.

**Interview answer.** "Each event is inserted into an archive with a unique event id, in the same transaction as the projection change. A redelivery hits the unique key and changes nothing. And the archive is our replay log beyond Kafka's retention."

---

## 5. Order doesn't matter: version guards and merges

**Paystream example.** `ledger.entry_posted` (the fee) arrives before `payment.created`: they are on different topics. The row starts as a **stub** with just the fee. When `payment.created` arrives, it fills in the rest and keeps the fee (F12-c). And a `payment.captured` replayed from the dead-letter topic **after** a refund doesn't turn PARTIALLY_REFUNDED back into CAPTURED (F12-b).

**In simple words.** Each field has a rule for "who wins": the newest version for status, the biggest number for "refunded so far", and a sum for fees.

**The concept.**
- **Version guard:** apply a status only if its `aggregate_version` is newer than the one stored.
- **Merge functions that commute:** max, sum per entry, "fill if empty". Any order gives the same row.
- Proven with a **property test** (jqwik): every shuffle of a generated history gives the same row as the true order.

**Where in the code.** `Projector.apply`, `ProjectorOrderPropertyTest`.

**"Ohh, so this is that":** a CRDT-style merge on one row.

**Interview answer.** "Events from two topics arrive in any order and sometimes twice. Each column has a merge rule: newest version wins for status, max for cumulative amounts, sum per unique ledger entry for fees. A property test shuffles real histories and checks the result never changes."

---

## 6. Business time, and whose "day"

**Paystream example.** A payment captured at 18:40 UTC on 1 Dec is at 00:10 on **2 Dec** in India. Its merchant's daily summary must count it on 2 Dec (F12-g). We store counts in **15-minute UTC buckets** and add them into the requested time zone's days at query time.

**In simple words.** Count in quarter hours on a world clock. When someone asks for "my Tuesday", add up the quarter hours that make up their Tuesday.

**The concept.**
- **Business time** (`occurred_at`), not arrival time: a replay or a late event lands on the day it happened.
- Every UTC offset in use is a whole number of quarter hours (+05:30, +05:45), so a bucket never straddles two local days. Pre-1972 Liberia (−00:44:30) doesn't fit, and we refuse it rather than be slightly wrong.
- A DST day is 23 or 25 hours: `LocalDate.atStartOfDay(zone)` gets that right.

**Where in the code.** `query/LocalDays`, `query/SummaryReport`, `LocalDaysTest`.

**"Ohh, so this is that":** store in UTC quarter hours, present in local days.

**Interview answer.** "We bucket by event time in 15-minute UTC buckets, because every modern offset is a multiple of 15 minutes. A day in any zone is then an exact sum of buckets, so one table serves every merchant's time zone without a rebuild."

---

## 7. Keyset pagination, not OFFSET

**Paystream example.** A merchant pages through 250 payments, 20 at a time, while new payments arrive. With `OFFSET 20`, every new payment pushes the list down by one, so page 2 repeats the last row of page 1. With `starting_after=pay_X`, page 2 starts right after `pay_X`'s position `(created_at, payment_id)`, wherever new rows land (F12-f).

**In simple words.** "Show me the next 20 after this one" instead of "skip the first 20".

**The concept.**
- `WHERE (created_at, payment_id) < (?, ?) ORDER BY created_at DESC, payment_id DESC LIMIT 21`.
- The `payment_id` **tie-break** matters: five payments in the same microsecond would otherwise be split across pages or lost.
- Fetch `limit + 1` rows: the extra one tells you `has_more` without a COUNT.
- OFFSET also gets slower with every page (it reads and throws away the skipped rows). Keyset reads only the page.

**Where in the code.** `query/PaymentListStore`, `query/PaymentHistory`, `PaymentListIT`.

**"Ohh, so this is that":** a bookmark, not a page number.

**Interview answer.** "We use keyset pagination on (created_at, id) with the id as tie-breaker. It's stable when rows are inserted while paging, and every page costs the same. OFFSET skips or repeats rows and slows down as you go deeper."

---

## 8. EXPLAIN tests and when to name the index

**Paystream example.** For the unfiltered list, MySQL 8.4 chose the *status* index, then sorted every row of the merchant in memory (`Using filesort`). The `EXPLAIN` test caught it. The query now says `FORCE INDEX (idx_prm_list)`, and the test fails if a plan ever sorts.

**In simple words.** Don't just trust the GPS. Check the route it picked.

**The concept.**
- The optimizer picks a plan from **statistics** that change as the data grows. A plan that is good today may not be tomorrow.
- `EXPLAIN` shows the index (`key`) and whether it sorts (`Extra: Using filesort`). A test can assert both.
- Index hints are a last resort. Use one when the right index is known and stable, and keep the test that would notice if it became wrong.

**Where in the code.** `PaymentListStore.sql`, `PaymentListIT.theListReadsTheIndexInOrderWithoutAFilesort`.

**"Ohh, so this is that":** a unit test for the query plan.

**Interview answer.** "We assert query plans in integration tests with EXPLAIN: right index, no filesort. That test found MySQL picking a worse index for our list, so the query names its index, and the test guards it."

---

## 9. Idempotent counters

**Paystream example.** `created_count = created_count + 1` applied twice counts a payment twice. It runs only after the archive INSERT succeeded, in the same transaction, so a duplicate never reaches it (lesson 4). A rebuild replays each archived event exactly once (lesson 10).

**In simple words.** Only the person who signed the guest book gets counted.

**The concept.** Counters aren't idempotent by themselves. They become idempotent when they are guarded by an inbox in the **same transaction**.

**Where in the code.** `ProjectionStore.project` (stats upsert), `EventApplier`.

**"Ohh, so this is that":** `+1` is safe only behind a unique key.

**Interview answer.** "Increments aren't idempotent, so we only increment in the transaction that first inserted the event id. A duplicate fails the insert and never increments."

---

## 10. Rebuild and verify: a projection is a cache with a recipe

**Paystream example.** An operator runs `POST :8187/actuator/projections {"action":"verify"}`. reporting replays all of `event_log` into `payment_read_model_rebuild` and `merchant_stats_15m_rebuild`, and compares them with the live tables: a SHA-256 per table, and the differing rows by key, column by column. The answer: "ok, 0 differences" (F12-i). After a projector fix, `rebuild` replays while consumers keep running, then swaps with one `RENAME TABLE` (F12-k).

**In simple words.** If you can't throw the cake away and bake the same cake from the recipe, the recipe is wrong, or the cake was changed by hand.

**The concept.**
- **Shadow tables:** `CREATE TABLE … LIKE live`, so a new column is included automatically.
- **Verify:** replay and compare, without changing the live tables.
- **Rebuild:** replay, then an **atomic swap**: `RENAME TABLE live TO old, rebuild TO live` for both tables in one statement, so readers see all old or all new.
- **Two recovery paths, same result:** from the archive (any age), and from Kafka into an empty database with a new consumer group (while events are under 7 days old). F12-j checks they produce the same checksum.

**Where in the code.** `ops/ProjectionMaintenance`, `ops/Replayer`, `ops/TableChecksum`, `ops/ProjectionsEndpoint`; `RebuildIT`, `KafkaReplayIT`.

**"Ohh, so this is that":** a blue/green deployment for a table.

**Interview answer.** "Our projections are rebuildable: we replay an append-only archive into shadow tables, compare checksums, and swap atomically with RENAME TABLE. Verify runs the same replay and only compares, so we can prove the live tables are a pure function of the events."

---

## 11. Stopping every consumer: a lock row, not `pause()`

**Paystream example.** With two reporting instances, `pause()` on instance A leaves instance B writing the live tables. A verify would then report false differences, and a swap would lose B's events. Instead, every consumer transaction starts with `SELECT … FROM projection_lock FOR SHARE`. Verify and the rebuild's last step take the same row `FOR UPDATE`, which waits for transactions in flight and holds back new ones on **every** instance.

Inside that, two traps:
- **AUTO_INCREMENT gaps.** Transaction X takes seq 100 and commits after seq 101 is visible. "Replay ≤ 101, later replay > 101" would lose 100. So the replay notes the gaps it saw and replays them under the lock (`ReplayerIT`).
- **DDL commits.** `RENAME TABLE` ends its own connection's transaction. So the lock lives on **another** connection, held until the swap is done.

**In simple words.** A "kitchen closed for cleaning" sign on the shared door works for every cook. A word to one cook doesn't.

**The concept.**
- Shared/exclusive row locks as a **cluster-wide barrier**: consumers share, maintenance excludes.
- "Max id so far" is not a safe cursor over an AUTO_INCREMENT table while writers are active (the same bug class as the 11c outbox relay).
- `GET_LOCK` (a named lock) allows one maintenance run at a time. Release it explicitly: the pool keeps the MySQL session alive.

**Where in the code.** `projection/ProjectionLock`, `V3__projection_lock.sql`, `Replayer` (gaps), `RebuildIT.eventsWaitWhileTheLockIsHeldAndTheirAgeShowsIt`.

**"Ohh, so this is that":** a readers–writer lock, stored in the database so every instance sees it.

**Interview answer.** "Pausing a Kafka consumer is per instance, so for a consistent cut across instances we use a database lock row that each projection transaction shares and maintenance takes exclusively. We also don't trust max(id) as a high-water mark: we track the gaps and replay them once in-flight transactions are done."

---

## 12. Lag: in records and in seconds

**Paystream example.** `kafka_consumer_fetch_manager_records_lag_max` says "300 events not read yet". `paystream_projection_event_age_seconds` says "the events applied just now happened 4 s ago". `paystream_projection_last_applied_timestamp_seconds` says when we last applied anything. While a verify holds the lock, events wait and their age grows (F12-l).

**In simple words.** "How many letters are in the mailbox" and "how old the letter I'm reading is" are different questions. The merchant cares about the second.

**The concept.**
- **Records lag:** from Kafka, a queue length. 300 records can be 1 s or 1 h of work.
- **Event age:** now − `occurred_at` at apply time. That is the staleness the user feels. A histogram gives p50/p99.
- **Last applied:** detects "nothing is moving" when no events arrive (age can't tell you that).

**Where in the code.** `messaging/ProjectionMetrics`; scraped at `:8187/actuator/prometheus`.

**"Ohh, so this is that":** queue length vs waiting time at the post office.

**Interview answer.** "We expose both: Kafka records lag for backlog, and event age, a histogram of now minus event time, for staleness in seconds, plus a last-applied gauge to catch a stuck consumer. Alerts on staleness come in Phase 18."
