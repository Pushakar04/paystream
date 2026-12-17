# Phase 10: Concepts (webhooks: signed, retried, safe to call)

Every lesson has the same shape, so you can connect the idea to its name:

1. **Paystream example**: something that actually happens in our system.
2. **In simple words**: the idea without jargon.
3. **The concept**: the technical name and how it works.
4. **Where in the code**: the file to open.
5. **"Ohh, so this is that"**: one line to remember it by.
6. **Interview answer**: how to say it in 30 seconds.

Design: [`docs/phases/phase-10-webhooks.md`](../phases/phase-10-webhooks.md) (decisions P10-1..15 in §11; what was built in §12–§14). Background: blueprint §2.1 FR-10, §12.6, §14.1, §15, ADR-011, §19.2 (exit criteria).

---

## 1. At-least-once delivery: the receiver must be idempotent

**Paystream example.** Our worker POSTs `payment.captured`, and the merchant answers 200. Then our process is killed before it writes "SUCCEEDED". After the 30 s lease, the scheduler sends the event again. The merchant gets `evt_01MA…` twice. The sample receiver answers the second one `200 {"duplicate":true}` and does nothing else.

**In simple words.** If you can't be sure your letter arrived, you send it again. So the reader must recognise a letter they've already read.

**The concept.**
- **Exactly-once delivery** over a network is impossible: the sender can't tell "lost request" from "lost answer".
- Systems therefore offer **at-least-once delivery** plus **idempotent processing**: every message has a stable id, and the receiver records the ids it has processed.
- Inside Paystream we already do this with the **inbox** (Phase 8). Webhooks push the same duty onto the merchant: `Paystream-Event-Id` is the key.

**Where in the code.** `DeliveryScheduler.claim` (expired leases are sent again), `WebhookReceiver.webhook` (`processed.add(eventId)`), README "Receiving webhooks".

**"Ohh, so this is that":** it's our Kafka inbox, but on the merchant's side of the wire.

**Interview answer.** "Webhooks are at-least-once: a crash between the merchant's 200 and our write means a resend. Every request carries a stable event id, and the receiver must dedupe on it. Exactly-once would need a distributed transaction across companies, which doesn't exist."

---

## 2. HMAC signatures: prove who sent it and that nothing changed

**Paystream example.** A request arrives at `https://shop.example/webhooks` saying `payment.captured, ₹1,250`. Anyone on the internet can POST that. The merchant recomputes `HMAC-SHA256(secret, t + "." + raw body)` and compares it with the `v1` in `Paystream-Signature`. Only Paystream and the merchant know the secret. Changing one byte of the body changes the signature.

**In simple words.** A wax seal that only you and your friend can make, and that breaks if the letter is opened.

**The concept.**
- An **HMAC** is a keyed hash: it gives **authenticity** (only key holders can produce it) and **integrity** (any change breaks it).
- It's better than sending the secret in a header: the secret never travels, so a logged request doesn't leak it.
- It must be computed over the **raw bytes**. Parse-then-reserialize changes spacing or key order, and the signature no longer matches.

**Where in the code.** `delivery/Signer`, `SignerTest` (vectors computed in Python, not by our code), `WebhookReceiver.verify`.

**"Ohh, so this is that":** a password the message proves it knows, without saying it.

**Interview answer.** "Each webhook is signed with HMAC-SHA256 of timestamp plus raw body under a per-endpoint secret. The receiver recomputes it over the exact bytes received, so it knows the sender had the secret and the body wasn't altered. The secret itself is never transmitted."

---

## 3. Timestamps and replay windows

**Paystream example.** An attacker records a genuine `payment.captured` request from yesterday, signature included, and sends it again today. The signature is valid. But `t=` is a day old: the receiver refuses anything more than 300 s from now. The attacker can't change `t`, because `t` is part of what was signed. The E2E sends a 10-minute-old timestamp and gets 400.

**In simple words.** A ticket with the date printed on it, inside the seal.

**The concept.**
- A valid signature only proves the message was genuine *once*. A **replay** attack resends it.
- Putting a **timestamp inside the signed data** and enforcing a **window** limits replays to that window.
- Deduping by event id closes the rest.
- The window must allow for clock skew, so it can't be zero.

**Where in the code.** `Signer.header` (`t=` first), `WebhookReceiver.TOLERANCE_SECONDS`, `SampleReceiverTest.refusesOldAndFutureTimestampsButNotAtTheEdge`.

**"Ohh, so this is that":** that's why the JWT has `exp`.

**Interview answer.** "The timestamp is signed together with the body, and receivers reject anything older than five minutes. A captured request can't be replayed later, and it can't be re-timestamped without the secret. Within the window, event-id dedupe handles it."

---

## 4. Constant-time comparison

**Paystream example.** A naive `expected.equals(candidate)` stops at the first differing character. By timing thousands of guesses, an attacker could learn the right signature one hex digit at a time. The sample uses `MessageDigest.isEqual`, which always compares every byte.

**In simple words.** A lock that takes the same time to say "no" whether your key is almost right or completely wrong.

**The concept.** A **timing side channel** leaks information through how long an operation takes. Secret comparisons (signatures, tokens, password hashes) must be **constant-time** in the length of the input.

**Where in the code.** `WebhookReceiver.verify`.

**"Ohh, so this is that":** the "how long did it take" leak, the same as with password checks.

**Interview answer.** "Signature checks must not short-circuit: an early exit lets an attacker measure how many leading bytes matched. Use the platform's constant-time compare (`MessageDigest.isEqual`, `hmac.compare_digest`)."

---

## 5. Secret rotation without downtime

**Paystream example.** The merchant rotates with `expire_previous_in: PT1H`. For an hour every request carries **two** signatures, `v1=<new>,v1=<old>`. Their servers still have the old secret, so they verify. They deploy the new secret, and that verifies too. After the hour only the new one is sent. In the E2E, a rotation with `PT0S` (the secret leaked) makes the old secret fail at once.

**In simple words.** When you change the locks, keep the old key working until everyone has the new one, unless the old key was stolen.

**The concept.**
- **Rotation with an overlap window** avoids the deploy race: "we switched, they haven't yet".
- The sender signs with both secrets, and the receiver accepts either.
- At most two secrets are live at any time.
- An **emergency rotation** sets the overlap to zero.

**Where in the code.** `EndpointService.rotate`, `DeliveryWorker.secrets`, `DeliveryIT.duringARotationBothSecretsSignThenOnlyTheNewOne`, E2E "secret rotation".

**"Ohh, so this is that":** it's a blue-green deploy, but for a key.

**Interview answer.** "Rotation returns a new secret and keeps the old one signing for a chosen overlap, so each request carries two signatures and receivers can switch at their own pace. For a leaked secret the overlap is zero."

---

## 6. Encrypt or hash a secret? It depends on who needs the plaintext

**Paystream example.**
- API keys (Phase 3) are stored as **hashes**: we only need to *check* a key the merchant sends us.
- Webhook secrets are stored **encrypted** (AES-256-GCM): we have to *sign* with them, so we need the plaintext back.
- The endpoint id is the GCM **AAD**, so a ciphertext copied onto another endpoint's row doesn't decrypt.

**In simple words.** You keep a fingerprint of someone you only need to recognise. You keep a locked copy of a key you have to use.

**The concept.**
- **Hashing** is one-way: good when you only verify.
- **Encryption** is reversible with a key held outside the database: needed when you must use the secret.
- **Authenticated encryption** (GCM) also detects tampering, and **AAD** binds the ciphertext to its context.

**Where in the code.** `secret/SecretCipher`, `SecretCipherTest`, design §2.10.

**"Ohh, so this is that":** verify → hash; use → encrypt.

**Interview answer.** "We hash what we only verify, like API keys. We encrypt what we must use, like webhook signing secrets: AES-GCM with the key outside the database and the endpoint id as AAD. So a database dump alone reveals nothing, and rows can't be swapped."

---

## 7. SSRF and DNS rebinding: check what you connect to

**Paystream example.** A stolen API key registers `https://hooks.evil.example`. At registration it resolves to a public IP, so it passes. A minute later it resolves to `169.254.169.254`, the cloud metadata service. If we had checked only at registration, our worker would POST into our own infrastructure. Instead the check runs **inside the HTTP client's DNS resolver**: the address checked is the address connected to. `DeliveryIT` changes the fake DNS between registration and send and gets `blocked_address`, with no connection made.

**In simple words.** Don't check the address on the envelope and then let the courier pick another house. Check the house at the door.

**The concept.**
- **Server-Side Request Forgery (SSRF)** makes a server call URLs chosen by an attacker.
- **DNS rebinding** exploits the gap between a check and its use (**TOCTOU**).
- The defences:
  - validate every resolved address at **connect time**;
  - never follow redirects;
  - don't go through a proxy that resolves names itself;
  - refuse private, loopback, link-local, CGNAT, ULA and the IPv4-mapped forms of these.

**Where in the code.** `endpoint/UrlPolicy`, `delivery/SafeDnsResolver`, `delivery/WebhookHttpClient`, `UrlPolicyPropertyTest`.

**"Ohh, so this is that":** a webhook URL is user input that our server dials.

**Interview answer.** "Webhook URLs are attacker-controlled, so I validate them twice: at registration for fast feedback, and inside the HTTP client's DNS resolver for safety. The address checked is the address connected to. Redirects aren't followed, and private and metadata ranges are blocked in every IPv6 form."

---

## 8. Leases, not locks, across slow I/O (and fencing)

**Paystream example.** The scheduler claims a delivery (`IN_FLIGHT`, `attempts = 3`, lease 30 s) and **commits** before the POST. No row lock is held during the merchant's 10 s. If the worker freezes, the lease expires and attempt 4 is sent. When the frozen worker wakes up and writes "attempt 3 failed", the guard `WHERE attempts = 3` matches nothing, so its stale result is ignored.

**In simple words.** Borrow the meeting room for 30 minutes instead of locking the door: if you vanish, the booking simply runs out.

**The concept.**
- A **lease** is a lock with an expiry, stored as data. It survives crashes without anyone having to unlock it.
- A **fencing token** (here the attempt number) lets the resource reject writes from a holder whose lease has expired.
- Keeping database transactions out of network calls keeps locks and connections short.

**Where in the code.** `DeliveryScheduler.claim`, `DeliveryStore.record` (guarded UPDATE), `DeliveryClaimIT.anExpiredLeaseIsRecordedAndTheDeliveryIsSentAgain`.

**"Ohh, so this is that":** it's the optimistic `version` column, used as a ticket number.

**Interview answer.** "I never hold a transaction across the merchant's HTTP call. A short transaction claims the row with a lease and an attempt number, the POST runs outside it, and the result write is fenced by that attempt number. A crashed worker's row comes back when the lease expires, and its late write is rejected."

---

## 9. `FOR UPDATE SKIP LOCKED`: a database table as a work queue

**Paystream example.** Two notification-service instances run the claim at the same moment. Each does `SELECT … WHERE status='PENDING' AND next_attempt_at <= ? ORDER BY next_attempt_at LIMIT 50 FOR UPDATE SKIP LOCKED`. The first locks 20 rows; the second **skips** them instead of waiting. `DeliveryClaimIT` shows two concurrent claims of 20 rows end up disjoint and complete.

**In simple words.** At a deli counter, if someone is already serving a ticket, take the next ticket instead of standing behind them.

**The concept.**
- `SKIP LOCKED` makes concurrent consumers take different rows, so a table works as a queue with no extra infrastructure.
- Correctness comes from the status re-check under the lock. `SKIP LOCKED` gives **throughput**: nobody waits on someone else's batch.

**Where in the code.** `DeliveryStore.lockDue`, `lockExpiredLeases`; ADR-011 (retries scheduled in the DB).

**"Ohh, so this is that":** a job queue in a table: Kafka for "what happened", the DB for "what's due when".

**Interview answer.** "Retries are rows with a due time, so I claim them with `FOR UPDATE SKIP LOCKED` in short transactions. Multiple instances share the work without coordination, and the schedule survives restarts. Kafka has no 'deliver at 14:32' feature, which is why the schedule lives in the DB."

---

## 10. Backoff schedules and jitter

**Paystream example.** The blueprint says "30 s × 2ⁿ, about 72 h" but lists waits that add up to 46.4 h. We chose an explicit table: 30 s, 2 m, 10 m, 30 m, 1 h, 3 h, 6 h, 12 h, 24 h, 24 h. That is 11 attempts over 70.7 h, each wait ±10 %. `DeliveryIT` runs that exact table with a test clock: every attempt is due on time, none is claimed one second early, and the delivery is DEAD after the 11th.

**In simple words.** Knock, wait a bit, knock, wait longer. And don't let everyone knock at exactly the same second when the shop reopens.

**The concept.**
- **Backoff** spaces retries out so a struggling receiver can recover.
- **Jitter** spreads retries in time to avoid a **thundering herd** when the receiver comes back.
- An explicit table is easier to reason about, test and document than a formula, and it caps the total time.

**Where in the code.** `delivery/RetrySchedule`, `RetryScheduleTest`, `DeliveryIT.aFailingEndpointFollowsTheScheduleThenGoesDeadThenIsDisabled`.

**"Ohh, so this is that":** the inquiry backoff of Phase 7, stretched over days.

**Interview answer.** "Eleven attempts over about three days, from an explicit table with ±10 % jitter. After that the delivery is DEAD and can be redelivered by hand. An endpoint failing for 72 h is disabled, so we stop spending resources on it."

---

## 11. Bulkheads: one slow merchant can't take everyone down

**Paystream example.** One merchant's server sleeps 10 s on every request, and it has 200 deliveries due. Without a limit, all workers would be stuck on it. With a **per-host limit of 5**, its 6th delivery is given back to the queue without spending an attempt, and other merchants' webhooks go out at once. `DeliveryIT.oneSlowHostCannotTakeMoreThanItsShare` shows exactly that.

**In simple words.** A ship's hull is split into compartments, so one leak floods one room, not the ship.

**The concept.** A **bulkhead** isolates resources per downstream (a semaphore per host, a pool per dependency). It complements timeouts (each call is bounded) and circuit breakers (stop calling a failing downstream; Phase 11).

**Where in the code.** `delivery/HostLimiter`, `DeliveryWorker.deliver` (`store.unclaim`).

**"Ohh, so this is that":** a separate queue per customer at the same counter.

**Interview answer.** "Each host gets at most five concurrent deliveries. If none is free, the claim goes back without counting as an attempt. Combined with a hard 10 s timeout, a slow merchant only slows itself."

---

## 12. A public contract is not your internal event

**Paystream example.**
- Internally, `payment.captured` carries `producer`, `correlation_id`, `causation_id` and the acquirer's request id.
- The merchant gets `{id, object:"event", type, created, livemode, data:{object:{id, status, amount, currency, amount_captured, captured_at}, object_version}}`.
- `PublicWebhookContractsTest` fails if a known internal field name ever appears in a public schema or sample.

**In simple words.** The kitchen's order slip is not the customer's receipt.

**The concept.**
- Internal events are an implementation detail we should be free to change.
- A **public contract** is an API, with its own schemas, versions and compatibility rules.
- A mapping layer (an **anti-corruption layer** seen from the outside) translates between the two.

**Where in the code.** `paystream-events/public/…` (locked in `schemas.lock`), `event/PublicEvents`, `PublicEventsTest` (samples written independently in Python).

**"Ohh, so this is that":** a REST API's DTO, for events.

**Interview answer.** "Webhooks expose a separate, versioned public schema, mapped from internal events. Internal fields never leak, and a contract test enforces that. Changing an internal event doesn't break merchants."

---

## 13. Out-of-order delivery and `object_version`

**Paystream example.** `payment.authorized` failed its first attempt and waits 30 s; `payment.captured` succeeds at once. The merchant sees "captured" first, then "authorized". If they blindly applied the last message, their order would go back to "authorized". Each event carries `data.object_version` (4 for captured, 2 for authorized), so they keep the highest.

**In simple words.** Letters can overtake each other in the post. Number them.

**The concept.** Independent retries make **ordering impossible to guarantee** across events. Receivers should either apply only newer versions (**monotonic versions**) or treat events as hints and fetch the current state (`GET /v1/payments/{id}`).

**Where in the code.** `PublicEvents` (`object_version` = aggregate version), README "Receiving webhooks".

**"Ohh, so this is that":** optimistic versioning, this time on the receiver's side.

**Interview answer.** "Webhooks are unordered because each one is retried independently. Every event carries the object's version, so a receiver ignores anything older than what it has, or simply re-reads the object."

---

## 14. Testing time: an injectable clock

**Paystream example.** The exit criterion is "a failing endpoint follows the retry schedule": 70 hours. `DeliveryIT` runs it in a few seconds. The application gets a `MutableClock`, every query compares with the `now` we pass in (never MySQL's `NOW()`), and the test moves time to one second before each retry is due, then one second past it.

**In simple words.** To test an alarm clock, you don't wait until 7 am: you set the clock.

**The concept.** Treat time as a **dependency**: inject `java.time.Clock`. Code that reads time directly (system time, the database's `NOW()`) can't be tested at boundaries like "not one second early" without waiting.

**Where in the code.** `support/MutableClock`, `DeliveryScheduler.runOnce`, `DeliveryStore` (every `now` is a parameter).

**"Ohh, so this is that":** the same as mocking a repository, but for time.

**Interview answer.** "All scheduling decisions take the application clock, including inside SQL as a parameter. Tests drive a mutable clock through the full production schedule and check the boundaries exactly."

---

## Self-check questions

1. A merchant's server answered 200, then our worker crashed before recording it. Walk through what happens next, with times, and what the merchant must do.
2. Why must the signature be checked over the raw bytes? Give an example of a change that breaks it while keeping the JSON "the same".
3. Why is the timestamp inside the signed data, and not just a separate header?
4. Why are webhook secrets encrypted, but API keys hashed? What does the AAD add?
5. Our check at registration passed. Explain how DNS rebinding still reaches `169.254.169.254`, and why checking in the HTTP client's resolver closes the gap.
6. A frozen worker wakes up after its lease expired and tries to write "failed". What stops it, and why wouldn't `status = 'IN_FLIGHT'` alone be enough?
7. Without `SKIP LOCKED`, would two schedulers ever send the same delivery twice? What would actually change?
8. Why does a redelivery not restart the 3-day schedule? What would go wrong if it did?
9. A host is at its limit of 5. Why is the claim given back without spending an attempt, and what would happen to a slow merchant if it were spent?
10. `payment.captured` (version 4) arrives before `payment.authorized` (version 2). What should the receiver do with the second one?
