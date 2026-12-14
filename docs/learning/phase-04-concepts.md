# Phase 4: Concepts (idempotency, leases, unique keys as locks)

Every lesson has the same shape, so you can connect the idea to its name:

1. **Paystream example**: something that actually happens in our system.
2. **In simple words**: the idea without jargon.
3. **The concept**: the technical name and how it works.
4. **Where in the code**: the file to open.
5. **"Ohh, so this is that"**: one line to remember it by.
6. **Interview answer**: how to say it in 30 seconds.

Read the lessons in order; each one builds on the one before. Paths are relative to `services/payment-service/src/main/java/com/paystream/payment/` unless stated otherwise.

---

## 1. The lost response: why retries are unavoidable

**Paystream example.** Acme's server sends "create ₹1,250 for order 1001". Paystream creates `pay_A` and replies `201`, but the Wi-Fi drops the reply. Acme's server sees a timeout.

**In simple words.** You post a letter and never hear back. Did it get lost on the way there, or did the reply get lost on the way back? You can't tell. If it's important, you send it again.

**The concept.**
- From the client's side, **"failed" and "succeeded but the reply was lost" look identical**. This is a basic fact of networks (related to the *Two Generals* problem): no amount of extra messages fully removes the doubt.
- So clients **must** retry, and the server must make a retry safe.
- **At-most-once** (never retry): you might lose the payment. **At-least-once** (always retry): you might pay twice. **At-least-once delivery + idempotent processing = effectively once.** That's what Phase 4 builds.

**"Ohh, so this is that":** a timeout means "I don't know", never "it failed".

**Interview answer.** "A timeout doesn't tell the client whether the request ran, so clients retry, which means at-least-once delivery. We make processing idempotent, so at-least-once delivery has exactly-once effect."

---

## 2. Idempotency, and why POST isn't

**Paystream example.** `GET /v1/payments/pay_A` ten times changes nothing. `POST /v1/payments` ten times (before Phase 4) made ten payments.

**In simple words.** A lift button: pressing "3" five times still takes you to floor 3 once. That button is idempotent. A vending machine is not: pressing "buy" five times buys five drinks.

**The concept.**
- **Idempotent**: doing it N times has the same effect as doing it once. HTTP defines `GET`, `PUT` and `DELETE` as idempotent and `POST` as not.
- We make `POST` idempotent with a client-chosen **`Idempotency-Key`**: same key, same request → the work happens once, and every retry gets **the same answer**.
- The key is chosen by the **client**, because only the client knows that two requests are "the same attempt". The server can't tell a retry from a genuine second order for identical shoes.

**Where in the code.** `api/IdempotencyKeys.java` (the header), `idempotency/IdempotentExecutor.java` (the behaviour).

**"Ohh, so this is that":** the key turns the vending machine into a lift button.

---

## 3. A unique key is a lock that can't be lost

**Paystream example.** Redis is down. Two copies of "create, key `order-1`" arrive at the same instant (lessons 7 and 8 show the timelines).

**In simple words.** Both start writing a payment. At the end, each tries to file a receipt labelled `order-1`, and the filing cabinet physically has one slot per label. The second one waits for the first to finish, finds the slot taken, tears up its own payment, and hands back a copy of the first receipt.

**The concept.**
- The record goes into `idempotency_records` **in the same transaction** as the payment. Its primary key is `(merchant, mode, key)`.
- InnoDB checks a unique key even against **uncommitted** rows: the second insert **waits** for the first transaction, then fails with a duplicate key once it commits. The second transaction rolls back, payment included.
- After any failure, the executor looks again. If a same-key request committed, it replays that response (`lost_race`). That is how 50 identical requests become exactly 1 payment with MySQL alone.
- "In progress" never exists in MySQL. A row exists **only if** the work committed, so "the record exists" means "the response is final".

**Where in the code.** `V3__idempotency_records.sql`, `idempotency/IdempotencyRecordStore.java`, `IdempotencyApiIT.theLoserOfTheInsertRaceRollsBackItsWorkAndReplaysTheWinner`.

**"Ohh, so this is that":** the primary key *is* the lock, and the database can't forget it.

**Interview answer.** "The idempotency record is inserted in the business transaction with a unique key on (merchant, mode, key). Two transactions can't both commit it, so the work can't commit twice. The loser rolls back and replays the winner's stored response."

---

## 4. Leases, and why a lock that can be lost is only a hint

**Paystream example.** 50 copies of one request arrive. With Redis, one gets the lease; the others get `409 REQUEST_IN_PROGRESS` in about a millisecond, instead of 49 requests each holding one of our 10 database connections while they wait on the same row.

**In simple words.** A meeting room with a booking sheet. You write your name and "until 10:01". If you vanish, the booking expires by itself and the room isn't locked forever. But the sheet is a pencil note. If someone wipes it, two people might walk in. So the room *also* has a real lock (MySQL).

**The concept.**
- A **lease** is a lock with an expiry (`SET key value NX PX 60000`). A crashed holder can't block the key forever.
- **One command, not two.** `SETNX` followed by `EXPIRE` would leave a lock with no expiry if we crashed between them. `SET … NX PX` is atomic.
- Redis replication is **asynchronous**: after a failover, a lease written a moment ago may be gone. So the lease is an **optimisation**, never the guarantee.
- **Redis down → MySQL alone.** That's slower under concurrency but still correct (`IdempotencyRedisIT` pauses the container to prove it).

**Where in the code.** `idempotency/RedisIdempotencyLeases.java`.

**"Ohh, so this is that":** Redis decides who goes first; MySQL decides what happened.

---

## 5. Owner tokens and compare-and-delete

**Paystream example.** Request A takes the lease, then stalls for 70 s (a long GC pause). Its lease expires at 60 s, and request B takes the key. Then A fails and "releases" the key.

**In simple words.** If A just tears the booking off the wall, it tears off **B's** booking. A must first check that the name on the sheet is still its own.

**The concept.**
- Each lease value carries a random **token**: `IN_PROGRESS|<fingerprint>|<token>`.
- Release is a **Lua script**: `if value ends with my token then DEL`. Redis runs a script **atomically**. Doing `GET` and then `DEL` from Java would leave a gap where B's lease could appear between the two.
- This pattern (token + compare-and-delete) is the standard safe-unlock for distributed locks.

**Where in the code.** `RedisIdempotencyLeases.RELEASE_IF_OWNER`; `IdempotencyRedisIT.releaseOnlyDeletesTheCallersOwnLease`.

**"Ohh, so this is that":** never unlock a door without checking it's still your lock on it.

---

## 6. Fingerprints and canonical JSON

**Paystream example.** Acme reuses key `order-1001` by mistake for order 1002 (a different amount). Replaying order 1001's payment would be wrong. Running order 1002 would break the promise of the key. So we refuse: `422 IDEMPOTENCY_KEY_REUSED`.

**In simple words.** We keep a fingerprint of each request. Same key with a different fingerprint means "this isn't a retry; you've mixed up your labels".

**The concept.**
- Fingerprint = `SHA-256("POST" \n "/v1/payments" \n canonical JSON)`. Method and path are included, so a key from *create* can't be replayed for *cancel*.
- **Canonical**: properties sorted, no whitespace, `null` treated like absent. `{"a":1,"b":2}` and `{ "b": 2, "a": 1 }` are the same request.
- Method and path are written as **quoted** JSON strings. Plain `method + "\n" + path` is ambiguous: `"POST\n/a" + "b"` and `"POST" + "/a\nb"` produce the same text. A unit test found this.

**Where in the code.** `idempotency/RequestFingerprint.java`, `RequestFingerprintTest`.

**"Ohh, so this is that":** a fingerprint answers "is this the *same* request?", not "is it the same key?".

---

## 7. The race, step by step (Redis down)

| t | Request A (key K) | Request B (same K, same body) |
|---|---|---|
| t0 | Looks up K in MySQL: nothing | |
| t1 | `BEGIN` · inserts payment `pay_A` · inserts record K (not committed) | Looks up K: nothing (A's row is uncommitted, so invisible) |
| t2 | | `BEGIN` · inserts payment `pay_B` · inserts record K → **waits** on A's key |
| t3 | `COMMIT` → client gets `201 pay_A` | |
| t4 | | Duplicate key → **ROLLBACK** (`pay_B` disappears) |
| t5 | | Looks up K: committed, same fingerprint → `201 pay_A`, `Idempotency-Replayed: true` |

With Redis up, B would usually be stopped at t1 with `409 REQUEST_IN_PROGRESS` instead. Either way: **one payment, and both clients end with `pay_A`**.

---

## 8. Why authorization comes before the idempotency lookup

**Paystream example.** An API key created `pay_A` with key `order-1`. A dashboard user (who can read payments but not create them) sends `POST /v1/payments` with the same key.

| Order | What the user gets |
|---|---|
| Lookup first, then authorize | The lookup finds `order-1` and **replays** `201 pay_A`. A caller who may not create payments receives a "created" response, and the 403 never runs |
| **Authorize first** (what we do) | `403 FORBIDDEN`. The lookup never runs |

**The concept.** A replay *is* a response to the request, so the request must be allowed **before** we look for an answer to it. Scope by merchant (another merchant's key is a different key) is the second half of the same rule.

**Where in the code.** `PaymentService.create` (`caller.requireApiKey()` is the first line); `IdempotencyApiIT.aCallerWhoMayNotCreateNeverGetsAReplay`.

---

## 9. Fail open or fail closed? It depends on the backstop

| Redis down → | Behaviour | Why |
|---|---|---|
| Gateway API-key cache (Phase 2) | Ask merchant-service (keys in the local cache keep working); if that's down too, **503** (closed) | Nothing else can confirm a key |
| Gateway rate limiter (Phase 2) | Let requests through (open) | A missing limit is better than a blocked payment |
| **Idempotency (Phase 4)** | **MySQL alone** (neither; still correct) | MySQL holds the real guarantee |

**"Ohh, so this is that":** ask "if this check is skipped, what else catches the problem?" If something does, you can fall back; if nothing does, you must refuse.

---

## 10. Replay, not re-render

**Paystream example.** `pay_A` was created (`CREATED`) and later cancelled. Acme's server retries the original create. It gets `201` with `"status": "CREATED"`, byte-for-byte the first response, even though the payment is now `CANCELLED`.

**In simple words.** A receipt shows what you bought then, not what's in your cupboard now.

**The concept.**
- The stored response is a record of **what that request did**. Re-rendering the current state would make the same retry give different answers over time, which is the opposite of idempotency. For the current state, call `GET`.
- **Byte-for-byte** needed one fix: MySQL's `JSON` column type *normalises* documents (reorders keys, adds spaces), so we store `TEXT` with a `CHECK (JSON_VALID(...))`.

---

## 11. Two kinds of idempotency

| | API (Phase 4) | Consumer (Phase 6, inbox) |
|---|---|---|
| Duplicate comes from | A client retrying HTTP | Kafka redelivering an event |
| Key chosen by | The client | Us (`event_id`) |
| Answer to a duplicate | Replay the stored response | Do nothing |

---

## Self-check (answer as a t0/t1/t2 timeline where it fits)

1. Request A holds key K uncommitted, and request B with K has already inserted its payment row. Show why B's payment disappears, and what B's client receives.
2. Why must `requireApiKey()` run *before* the idempotency lookup? Give a concrete misuse if it ran after.
3. Why is release a Lua script and not `GET` followed by `DEL`?
4. Redis is paused during a burst of 50 identical creates. Why do all 50 get `201`, and none get `409`?
5. A client retries a create 8 days later with the same key. What happens, and is that a bug?

<details>
<summary>Model answers (try first)</summary>

1. Lesson 7, t1–t5. B's insert of K waits on A's uncommitted key. After A commits, B gets a duplicate key, and its whole transaction rolls back, **including `pay_B`**, because they were one transaction. B looks again, finds A's record with the same fingerprint, and its client gets **`201 pay_A`** with `Idempotency-Replayed: true`.
2. Lesson 8. Lookup-first would replay `201 pay_A` to a dashboard user who may not create payments: a "created" response that the permission check never saw. A replay is an answer to the request, so the request must be authorized first.
3. Lesson 5. Between `GET` (it's my token) and `DEL`, my lease can expire and another request can take the key; then my `DEL` deletes *its* lease. A Lua script runs atomically, so nothing can happen between the check and the delete.
4. With Redis unreachable, no request holds a lease, so no one can be told "in progress". All 50 go to MySQL. One commits, and the others wait on the primary key, roll back and replay it. The answer is always `201` with the same id.
5. The MySQL record was purged after 7 days and Redis forgot it after 24 h, so the key is new and a **second payment is created**. Not a bug: retention is a documented contract (Stripe also expires keys). Clients must not retry a request after a week; they should `GET` it instead.

</details>
