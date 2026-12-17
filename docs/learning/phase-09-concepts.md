# Phase 9: Concepts (refunds, reconciliation, resolving the unknown)

Every lesson has the same shape, so you can connect the idea to its name:

1. **Paystream example**: something that actually happens in our system.
2. **In simple words**: the idea without jargon.
3. **The concept**: the technical name and how it works.
4. **Where in the code**: the file to open.
5. **"Ohh, so this is that"**: one line to remember it by.
6. **Interview answer**: how to say it in 30 seconds.

Design: [`docs/phases/phase-09-refunds-reconciliation.md`](../phases/phase-09-refunds-reconciliation.md) (decisions P9-1..14 in §11; what was built in §12–§15). Background: blueprint §2.1 FR-6 and FR-11, §8.2 (`chk_pay_refunded`), §19.2 (exit criteria).

---

## 1. Reservations: money on its way out still counts

**Paystream example.** A payment captured ₹1,250. Two refunds of ₹1,000 arrive 3 ms apart. The first is sent to the bank but hasn't been answered, so `amount_refunded` is still 0. If the second only looked at `amount_refunded`, it would also pass, and we would refund ₹2,000 of a ₹1,250 payment. Instead the first one **reserves** its ₹1,000 in `amount_refund_pending`, and the second sees `refunded + pending + 1,000 > 1,250` and gets **422 `refund_exceeds_available`**.

**In simple words.** A cheque you've written but the bank hasn't cashed is still money you don't have. Count it now, not when it clears.

**The concept.** A **reservation** (or hold) moves an amount from "available" to "pending" when the operation starts, and to "done" (or back to "available") when it ends. The rule checked is over **committed + pending**, never committed alone. The database backs it with a CHECK (`chk_pay_refunded`: refunded + pending ≤ captured), so even a bug in the code can't commit an over-refund.

**Where in the code.** `Payment.reserveRefund`, `Payment.refundSucceeded` / `refundFailed`, migration `V7__refunds.sql`, `RefundPropertyTest`.

**"Ohh, so this is that":** it's a card's authorization hold, inside our own database.

**Interview answer.** "Each refund reserves its amount under the payment's row lock; the over-refund check is captured ≥ refunded + pending + new. Success moves the amount from pending to refunded, failure releases it. A CHECK constraint enforces the same rule in MySQL."

---

## 2. Pessimistic or optimistic locking: choose by contention

**Paystream example.** The E2E fires **10 refunds of ₹200 at once** at one ₹1,250 payment. Each request does `SELECT … FROM payments WHERE id = ? FOR UPDATE`. They queue on the row: the first 6 reserve ₹1,200, the last 4 see ₹50 left and get 422. Nobody retries and nobody deadlocks.

**In simple words.** If people often want the same pen, make them queue for it. If they rarely do, let everyone write and redo the rare clash.

**The concept.**
- **Pessimistic locking** takes the row lock before reading, so the others *wait*. It's good when the same row is hot and the transaction is short.
- **Optimistic locking** reads freely and checks a `version` on write, so the loser *retries* in application code. It's good when clashes are rare.

Refunds of one payment are exactly the hot-row case. Phase 7d had already found that optimistic locking plus a second write could deadlock.

**Where in the code.** `RefundService` (via `PaymentRepository.findByIdForUpdate`), `RefundApiIT`, E2E "concurrent partial refunds".

**"Ohh, so this is that":** a lock is a queue; a version is "try again".

**Interview answer.** "Refunds of a payment contend on one row, so I lock it: the second request waits milliseconds instead of failing and retrying. For rarely contended aggregates optimistic versions are cheaper; the choice follows the contention, not a style rule."

---

## 3. A process that is not a saga

**Paystream example.** A refund is one call to the bank and then waiting for the answer: send, await, inquire, and STUCK if needed. It never has to undo a previous step. So it has no `saga_instances` row. Its state (`step`, `next_action_at`, `step_attempt`) lives on the `refunds` row itself, driven by a pure `RefundProcess` and a `RefundScheduler`.

**In simple words.** Not every errand with a "wait for reply" is a multi-step trip. Don't buy a travel planner for a single letter.

**The concept.** A **saga** coordinates several steps that each need a **compensation** if a later step fails (authorize → capture, and void if the capture fails). A refund has one step and nothing to compensate. Modelling it as a saga type would add a table, a state machine and failure modes it doesn't have. It reuses the saga's *mechanisms* (outbox commands, request ids, inquiry backoff), not its *shape*.

**Where in the code.** `refund/RefundProcess`, `refund/RefundProcessor`, `refund/RefundScheduler`; decision P9-3.

**"Ohh, so this is that":** "saga" means compensations; no compensations, no saga.

**Interview answer.** "Refunds reuse the saga's plumbing (the outbox command, a stable bank request id, inquiries with backoff) but they're a single-step process with their state on the refund row, because there's nothing to compensate."

---

## 4. After the pivot: retry or resolve, never undo

**Paystream example.** Once the bank has been asked to refund `pay_X:refund:1`, Paystream can't "un-ask". If the answer is lost, we **inquire** (`GET /status`). If the status endpoint is down too, the refund goes **STUCK**, still `pending` for the merchant. It is never re-sent as a new refund, and never failed on a guess.

**In simple words.** Once the letter is in the post, you can only phone and ask whether it arrived. You don't post a second copy "just in case".

**The concept.** The **pivot** is the point after which a step can't be compensated. Before it you may abort; after it the only moves are **forward recovery**: retry the same idempotent request, ask for its status, or wait for an authoritative source (the bank's file). Guessing "failed" when money actually moved creates a real-world loss.

**Where in the code.** `RefundProcess.onReply` (UNKNOWN → INQUIRE → STUCK), `PaymentSaga` (STUCK keeps accepting an answer to its last operation), phase-09 §2.3.

**"Ohh, so this is that":** after the point of no return, you only go forward.

**Interview answer.** "An acquirer call is the pivot. After it, an unknown outcome is never re-sent or guessed: we inquire with backoff, mark it STUCK with an alert, and reconciliation resolves it from the bank's own record."

---

## 5. Idempotency at the bank: a stable request id per operation

**Paystream example.** The first refund of `pay_X` is always `pay_X:refund:1`, the bank operation that refund will ever be. A redelivered command, an inquiry, the activity-file row and `reconciliation.outcome_resolved` all carry that same id. A failed refund is **not renumbered**; the merchant creates a new refund, which becomes `pay_X:refund:2`.

**In simple words.** Give every parcel a tracking number before you post it. Then "did 1234 arrive?" has one answer, however many times you ask.

**The concept.** An **idempotency key** chosen by the caller, deterministic from business identity (payment + operation + sequence), not random per attempt. The bank deduplicates on it (a second POST returns the first result), and every later fact about the operation can be **joined** on it, across services and files.

**Where in the code.** `AcquirerRequestIds`, simulator `Ledger` (replays the stored answer), decision P9-4.

**"Ohh, so this is that":** the request id is the operation's tracking number.

**Interview answer.** "Each bank operation's id is derived from the payment and a sequence, so retries are deduplicated by the acquirer and every later record (inquiries, files, resolutions) joins on it. We never renumber after a failure, which would turn one ambiguous refund into two possible refunds."

---

## 6. Reconciliation: explain every difference

**Paystream example.** Each run compares four stories about every operation:
- what the bank's file says it did;
- what authorization-service's replies told us;
- what payment-service says moved (`payment.captured`, `refund.succeeded`);
- what the ledger booked (`ledger.entry_posted`).

All agree: **matched**. A capture in our books but in no bank file after D+1: **MISSING_AT_BANK**. ₹1 different: **AMOUNT_MISMATCH**. In the E2E we add one paisa to a refund in the projection by hand. The next run reports it and sends `reconciliation.discrepancy_detected`. After we put it back, the following run closes it.

**In simple words.** Lay the bank statement next to your notebook and tick off every line. Each line that doesn't tick has a reason. Find it, write it down, and don't just shrug.

**The concept.** **Three-way (here four-way) matching** of independent records of the same facts. A difference is a **discrepancy** with a kind, a subject (the request id) and a lifecycle (OPEN → RESOLVED). It is re-evaluated each run, so a late event closes it without anyone tracking which run saw what. The upsert on `(kind, request_id)` makes runs idempotent.

**Where in the code.** `matching/Matcher` (pure), `run/ReconciliationRun`, `run/RunStore`, `ReconciliationIT`.

**"Ohh, so this is that":** reconciliation is a tick list, and an unticked line is a ticket.

**Interview answer.** "Reconciliation compares the acquirer's file with our replies, our payment events and our ledger, per bank request id. Every difference becomes a typed discrepancy that's re-checked on every run, so late data closes it automatically and real problems stay open and alert."

---

## 7. What a file can prove: settlement vs authorization data

**Paystream example.** The simulator's daily file lists every operation the bank recorded, with `APPROVED` / `SUCCEEDED` / `DECLINED`, the amount, the reference, and (since 9d) the authorization code, card brand and last 4. An operation the bank **never processed** is simply **absent**. A file can't say "not processed". Only the absence after D and D+1 says it.

**In simple words.** A bank statement shows what happened. It can't show what didn't, except by not listing it, and you only trust that once the statement period is surely complete.

**The concept.** Real acquirers send **settlement files** (money that moved) and **authorization reports** (approvals and declines), often on different schedules. We use one simplified activity file as both (P9-7, documented). **Positive evidence** (a row) resolves at once. **Negative evidence** (no row) needs a **completeness rule** first.

**Where in the code.** simulator `ActivityFiles`, recon `ingest/ActivityFileParser`, `Matcher` (absent only after D+1), recon `V3__file_details.sql`.

**"Ohh, so this is that":** a row is proof; a missing row is proof only after the deadline.

**Interview answer.** "A file proves what the bank did; absence proves 'not processed' only after the files for the day and the next day are in, because of cut-offs. In this project one simulated file plays both the settlement and the authorization report, and that simplification is documented."

---

## 8. The day boundary and late data

**Paystream example.** The bank records a capture at `23:59:59.9` (business date D). Our reply arrives at `00:00:00.1`, so our business date is D+1. If we judged "absent" as soon as D's file arrived, we'd raise a false MISSING_AT_BANK. So "absent" waits for the files for **D and D+1**, and a record in **any** file counts as present.

**In simple words.** A train that leaves at midnight is on two dates depending on whose watch you read. Wait one more day before calling it missing.

**The concept.** **Cut-off times** and clock skew mean two systems disagree on which day an event belongs to. You need a **lateness allowance** (watermark: "after D+1, D is complete") and matching on a key that doesn't contain the date (the request id).

**Where in the code.** `Matcher` (rule P9-8), `MatcherTest` (the midnight case), mutation M6 in phase-09 §14.3.

**"Ohh, so this is that":** it's a watermark: you only call something missing once it can no longer be late.

**Interview answer.** "Dates come from different clocks with a cut-off, so I match by request id across all files and only judge absence after the next day's file. That's a watermark with one day of allowed lateness, and a test pins the midnight case."

---

## 9. Ingest once: hash, trailer, atomic rename

**Paystream example.** The simulator writes `activity-2026-12-15.csv.part` all day. At close, it writes a trailer (`TRAILER,<count>,<amount_sum>`) and **renames** the file to `.csv`. Reconciliation:
- ignores `.part` files;
- refuses a file whose trailer doesn't match its rows (a truncated copy);
- records the `sha256`, with `business_date` UNIQUE, so the same file twice is ingested once and a *different* file for an ingested date is refused loudly.

**In simple words.** Don't read a letter while it's still being written. Count the pages against "page 3 of 3". Stamp it "read" so you don't pay the same bill twice.

**The concept.**
- **Atomic publish by rename**: within one directory a rename is atomic, so readers see all of the file or none of it.
- A **trailer / control total** catches truncation.
- **Content hash + natural key** make ingestion idempotent and detect conflicting re-sends.

**Where in the code.** `ActivityFiles.close`, `ingest/Ingestor`, `ingest/FileStore`, `ReconciliationIT` (F9-f, F9-g, F9-h).

**"Ohh, so this is that":** it's the outbox's "exactly once" for files: a key, a check, and one atomic step.

**Interview answer.** "Files are published by atomic rename, verified against a trailer with count and sum, and recorded by date and SHA-256, so a re-sent file is a no-op, a truncated one is refused whole, and a conflicting one raises an alarm instead of overwriting."

---

## 10. Projections instead of a shared database

**Paystream example.** Reconciliation needs payments, replies, money movements and ledger postings, but it **never reads `payment_db` or `ledger_db`**. It consumes their events into its own tables (`recon_db.our_operations`, `money_movements`, `ledger_postings`). In the E2E, the hand-made discrepancy is made in *that* projection: payment-service's data is untouched.

**In simple words.** Instead of reading your colleague's notebook over their shoulder, ask them to send you a copy of each new line, and keep your own notebook.

**The concept.** A **projection** (read model) is a consumer-owned table built from another service's events. It keeps **database-per-service** (schema changes stay private) at the cost of **eventual consistency** and idempotent, order-tolerant updates. Examples: "a final status is never overwritten by UNKNOWN" (mutation M7), and upserts with `ON DUPLICATE KEY UPDATE`.

**Where in the code.** `projection/Projections`, `projection/ProjectionStore`, `messaging/ProjectionListener`.

**"Ohh, so this is that":** a projection is my own copy of your facts, kept up to date by your events.

**Interview answer.** "Reconciliation builds its own projections from payment, authorization and ledger events, so it never couples to their schemas. Updates are idempotent and order-tolerant, and a late event simply closes a discrepancy on the next run."

---

## 11. Resolving the unknown (9d): an answer nobody asked for

**Paystream example.**

```
t0  POST /authorize pay_S:authorize:1 → the bank approves and records it, the answer is lost (timeout)
t1  saga: OUTCOME_UNKNOWN, inquiry 1..4 → GET /status 503 (outage) → saga STUCK
t2  the day's file closes; reconciliation reads "pay_S:authorize:1 APPROVED 125000 A1B2C3 visa 4242"
t3  reconciliation → reconciliation.outcome_resolved {request pay_S:authorize:1, SUCCEEDED, ...}
t4  payment-service (group payment-service-resolutions): the saga waits for exactly that request id
    → treat it as an approval → AUTHORIZED → capture command → CAPTURED
t5  the same event redelivered → inbox says "seen" → nothing
```

**In simple words.** You never got the reply to your letter, but the bank's monthly statement shows it was cashed. You don't need the reply any more: the statement answers the question you were still asking.

**The concept.** A reply is matched by **causation id** (the command it answers). A resolution answers **no command**, so it is matched by **business correlation**: the bank request id the saga or refund is still waiting for. It applies only while the process waits for that operation (RUNNING or STUCK); otherwise it is **stale**. The saga reuses its reply decisions by saying the resolution in reply words (`Resolutions.answer`, `Via.INQUIRY` in memory only). Refunds record `resolved_via = RECONCILIATION`. A separate **consumer group and inbox key** keeps a slow reconciliation replay from delaying live replies, and gives it its own dead-letter topic.

**Where in the code.** `resolution/Resolutions`, `resolution/ResolutionListener`, `resolution/ResolutionConfig`, `PaymentSaga.onResolution`, `RefundProcess.onResolution`, `ResolutionIT`, recon `run/ResolutionEvents`.

**"Ohh, so this is that":** a resolution is an inquiry answer that came from the file, matched by tracking number instead of by question.

**Interview answer.** "When inquiries can't answer, reconciliation finds the bank's record in the next file and publishes an outcome. payment-service applies it only if the process is still waiting for that exact request id; duplicates are dropped by an inbox and stale ones are counted. It's the same decision code as a live reply, so there's one set of rules for 'the bank approved'."

---

## 12. A negative balance is information, not an error

**Paystream example.** The refund entry debits `merchant_payable` and **doesn't return the 2 % fee** (P9-6). A merchant whose balance was already paid out (payouts are outside this roadmap, phase-08 §2.9) and who then refunds sees their payable go **below zero**. The ledger allows it: the merchant owes us.

**In simple words.** An overdrawn account isn't a broken bank. It's a fact: someone owes money.

**The concept.** A **constraint** belongs where a rule is truly invariant (Σdebits = Σcredits). A payable going negative is a legitimate business state, so it's reported and acted on (collections, netting against future captures), not rejected. Rejecting it would make the books lie about a refund that already happened at the bank.

**Where in the code.** ledger `PostingRules.refund`, phase-09 §2.6.

**"Ohh, so this is that":** the books record what happened; policy decides what to do about it.

**Interview answer.** "Ledger invariants are about balance, not sign. A refund after payout makes the merchant payable negative, which is a receivable from the merchant, recorded truthfully and handled by netting, not refused."

---

## Self-check questions

Write your answers as **t0/t1/t2 timelines** where a question asks "what happens".

1. Two refunds of ₹800 on a ₹1,250 capture arrive 1 ms apart. Draw the timeline with `FOR UPDATE`. Now remove `amount_refund_pending` and keep the lock: what goes wrong, and which constraint stops it?
2. Why is a refund not a saga type, while a capture is part of one? What would a "compensation" for a refund even be?
3. The bank's status endpoint is down for six hours. Trace one refund from POST to `succeeded`, naming every state on the `refunds` row and the event that moves it.
4. A capture is recorded at the bank at 23:59:59.9 and our reply arrives at 00:00:00.1. Which business dates do the two sides use? With only D's file ingested, what does the matcher say? With D+1's?
5. The same file is dropped into the directory twice. Then a corrected file for the same date arrives. What happens each time, and why is "refuse loudly" better than "take the newest"?
6. `reconciliation.outcome_resolved` (SUCCEEDED) arrives for `pay_X:authorize:1`, but the saga already gave up and the payment is DECLINED. What does payment-service do, and why is that not "stale"?
7. Why does the resolution consumer have its own consumer group instead of joining `payment-service-saga`? Name two things that would go wrong with one group.
8. (Design) Reconciliation reads all history every run. At 10 million operations a day, what breaks first? Sketch a windowed design that still closes discrepancies made by late events.
