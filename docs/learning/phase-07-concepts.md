# Phase 7: Concepts (sagas, unknown outcomes, talking to a bank)

Every lesson has the same shape, so you can connect the idea to its name:

1. **Paystream example**: something that actually happens in our system.
2. **In simple words**: the idea without jargon.
3. **The concept**: the technical name and how it works.
4. **Where in the code**: the file to open.
5. **"Ohh, so this is that"**: one line to remember it by.
6. **Interview answer**: how to say it in 30 seconds.

Design: [`docs/phases/phase-07-authorization-saga.md`](../phases/phase-07-authorization-saga.md) (decisions P7-1..14 in §11, what was built in §12–§15). Background: blueprint ADR-004 (saga vs 2PC) and ADR-008 (async confirm), listed in [`docs/00-system-design-blueprint.md`](../00-system-design-blueprint.md).

---

## 1. Saga: one business action, several local transactions

**Paystream example.** "Charge ₹1,250" is not one transaction. It is:

```
payment_db  TX  CREATED -> AUTHORIZATION_PENDING, outbox: authorization.authorize_payment
authz_db    TX1 attempt PENDING
            --  POST /authorize to the bank (no transaction open)
authz_db    TX2 attempt SUCCEEDED, outbox: authorization.approved
payment_db  TX  AUTHORIZED -> CAPTURE_PENDING, outbox: authorization.capture_payment
...         (same again for the capture)
```

Six commits, in two databases plus the bank's. There is no moment when "all of it" commits together.

**In simple words.** Booking a trip: flight, then hotel, then car. Each booking is final on its own. If the car fails, you don't "roll back" the flight. You *cancel* it, and that is a new action.

**The concept.** A **saga** is a sequence of local transactions, each of which publishes what the next step needs. Atomicity is replaced by **compensation**: for each step that can be undone, there is an undo step (§2 here). The alternative, a distributed transaction (2PC), needs every participant to support it. A bank's HTTP API never will, and 2PC holds locks across the network while it waits.

**Orchestration vs choreography.** In **choreography**, each service reacts to the previous one's events and nobody holds the whole picture. In **orchestration**, one component decides each next step. We **orchestrate** (P7-1): `PaymentSaga` is the one place that knows "approved + AUTOMATIC ⇒ capture next". With choreography, that rule would be spread across services, and "where is payment X stuck?" would need a search through logs.

**Where in the code.** `services/payment-service/.../saga/PaymentSaga.java` (the decisions), `SagaService.java` (one transaction per reply), table `saga_instances` (`V5__saga.sql`).

**"Ohh, so this is that":** a saga is a transaction you're not allowed to have, rebuilt from small ones plus undo steps.

**Interview answer.** "A payment touches our DB, the authorization service's DB and the acquirer, which can't share a transaction. So it's a saga: local transactions chained through the outbox and Kafka, with an orchestrator that owns the next-step rules and compensations for every step before the money moves."

---

## 2. Compensation vs retry, and the pivot

**Paystream example.** A `tok_capture_declined` payment with automatic capture:

```
t0  AUTHORIZED: the payer's card has a ₹1,250 hold
t1  capture declined by the bank
t2  ONE transaction: AUTHORIZED (payment.capture_failed) -> CANCELLED (capture_failed), command: void
t3  void succeeds: the hold is released
```

A captured payment, though, is never "voided". After the capture, money has moved: later steps (the ledger, Phase 8) are **retried until they succeed**, never undone.

**In simple words.** Before you hand over the cash you can still walk away (undo). After you hand it over, you finish the paperwork no matter how long it takes (retry).

**The concept.**
- A **compensating action** semantically undoes a step: the void undoes the authorization. It must be **idempotent** and **must eventually succeed**. It has no "give up" branch, only "alert a person while still trying" (P7-6).
- The **pivot transaction** is the point of no return. Here that is the capture. Steps before it are compensatable, steps after it are retriable.
- The merchant's view is **final immediately**: a cancelled payment is `CANCELLED` at once, and the void follows. There is no `VOID_PENDING` status, because nobody will ever "un-cancel" (§2.6).

**Where in the code.** `PaymentSaga.captureFailed`, `beginVoid`, `afterVoid`; `PaymentService.cancel` calls `SagaService.releaseHold` in the same transaction.

**"Ohh, so this is that":** before the pivot you undo, after it you push through.

**Interview answer.** "Every step before capture has a compensation, here a void, which is idempotent and retried forever with an alert. Capture is the pivot: after it we only retry forward. The user-visible state changes at once; the compensation is our internal debt."

---

## 3. Timeout ≠ failure: the unknown outcome

**Paystream example.** `tok_timeout_then_success`:

```
t0    POST /authorize  (read timeout 2 s)
t1    the bank approves and places the hold
t2    our timeout fires: we have NO answer
t3    the answer would have arrived (3 s), but nobody is listening
```

If we had treated t2 as "failed" and told the merchant to retry, the payer would get two holds.

**In simple words.** You post a letter and hear nothing back. That doesn't mean it was lost. It may be on the desk, answered, with the reply lost.

**The concept.** At the boundary, classify every outcome into exactly one of three (P7-5):
- **Succeeded or declined**: the bank said so.
- **FAILED, definitely not done**: we never connected (connect refused or connect timeout), or the bank rejected the request as malformed (4xx).
- **UNKNOWN, may or may not be done**: read timeout, connection reset, 5xx, an unreadable 200.

**Connect vs read timeout** is the key distinction. A connect timeout (500 ms) means the request never left, so it is safe to call it FAILED. A read timeout (2 s) means the request was sent, so the result is UNKNOWN. An UNKNOWN is **never** answered by POSTing again; it is answered by *asking* (§4).

**Where in the code.** `services/authorization-service/.../acquirer/OutcomeClassifier.java` (the table, unit-tested row by row); `payments.status = OUTCOME_UNKNOWN`, `CAPTURE_UNKNOWN`.

**"Ohh, so this is that":** a timeout tells you about your patience, not about the other side.

**Interview answer.** "We split failures by whether the request could have reached the bank. Connect errors are definite failures. Read timeouts and 5xx are unknown: the payment goes to OUTCOME_UNKNOWN, and we resolve it by inquiry, never by resending, because a resend can double-charge."

---

## 4. Status inquiry, and when "not found" is true

**Paystream example.** `tok_timeout_not_processed`: the bank never recorded the request.

```
t0   POST, read timeout -> UNKNOWN                       payment OUTCOME_UNKNOWN
t2   inquiry GET /status/pay_X:authorize:1 -> NOT_FOUND   (age 2 s)
     too young to trust: it may still be in the bank's queue -> still UNKNOWN (not_found_yet)
t63  inquiry -> NOT_FOUND (age 63 s >= 60 s)              -> FAILED not_processed
     payment DECLINED, failure_code acquirer_not_processed
```

**In simple words.** "We have no record of your order" five seconds after you ordered means "not typed in yet". After an hour, it means "never ordered".

**The concept.** An **inquiry** is a read-only question about one operation, keyed by the same id. It is safe to repeat. "Not found" is only conclusive after a grace period (`not-found-after`), because the bank may still be processing. The saga inquires on a backoff (2 s, 10 s, 60 s, 5 min). When the budget is spent, it goes **STUCK**: the payment stays `OUTCOME_UNKNOWN` and a person (or Phase 9's reconciliation) decides. It never guesses.

**Where in the code.** `AttemptService.resolveNotFound`, `PaymentSaga.stillUnknown`, `SagaScheduler` (sends due inquiries).

**"Ohh, so this is that":** when you don't know, ask; when the answer is "nothing yet", ask again later; when you still don't know, escalate.

**Interview answer.** "Unknown outcomes are resolved by inquiry with backoff. A NOT_FOUND is trusted only after a grace period, because the acquirer may be lagging. If the inquiry budget runs out, the saga goes STUCK and alerts: wrong automation is worse than waiting for a human."

---

## 5. Idempotency keys towards a third party, and when to change them

**Paystream example 1.** Every try of the *same* operation carries the same `acquirer_request_id` = `pay_X:authorize:1`. A redelivered command, a crash between TX1 and TX2 (the 7d chaos E2E), an inquiry: the bank sees the same id and can never do it twice. The E2E checks it: `authorize:1` received **once**, even with `kill -9` in the middle of the POST.

**Paystream example 2 (a bug found in 7d).** authorization-service POSTs a request id **at most once**: a row that exists is answered from the row or inquired, never re-POSTed. The 7c saga retried a failed void with the same `void:1`:

```
t0   void:1 POST -> connect refused -> FAILED acquirer_unreachable (final row)
t2   saga: retry void:1 -> row is final -> re-reply FAILED      (nothing sent to the bank)
t12  saga: retry void:1 -> re-reply FAILED ... forever: the hold is never released
```

The fix: **same key while the outcome is unknown** (it may have landed, so ask). **A new key, `void:2`, once a try definitely did not happen** (a fresh POST). Voiding twice is harmless at the bank: a voided authorization stays voided.

**In simple words.** A cheque number stops the bank cashing the same cheque twice. If the cheque was torn up before reaching the bank, you write a *new* cheque. Re-presenting the torn one will never work.

**The concept.** An **idempotency key** names *one attempt at one effect*. Reuse it for retries of that attempt. Mint a new one only when the previous attempt is **known** not to have happened, and only if the effect itself is safe to repeat (void: yes; capture: only through an explicit merchant action, `capture:n+1`).

**Where in the code.** `AcquirerRequestIds` (`<payment>:<operation>:<n>`); `PaymentSaga.afterVoid` (`retryAs`); `AttemptService.execute` (one POST per id).

**"Ohh, so this is that":** same key = "the same try again"; new key = "a new try". Pick by what you *know* happened.

**Interview answer.** "Each operation at the acquirer has a deterministic idempotency key, reused across resends and inquiries, so it can't run twice. We only mint the next key when the previous attempt definitely failed, and only for operations that are idempotent in effect, like a void."

---

## 6. Command id vs operation key (correlation vs idempotency)

**Paystream example.** One capture, three messages:

```
command c1  CapturePayment     acquirer_request_id pay_X:capture:1
reply       unknown            causation_id c1
command c2  InquireStatus      acquirer_request_id pay_X:capture:1   (same operation)
reply       captured           causation_id c2
```

The saga waits for **c2**. A late reply to c1 is from a conversation we have moved on from.

**In simple words.** The order number (operation key) says *what* is being bought. The ticket number on each phone call (command id) says *which call* an answer belongs to.

**The concept.** The blueprint used one id for both jobs, and that breaks either deduplication or correlation (§2.3). Two ids, two jobs:
- **operation key** = the idempotency key at the bank (§5);
- **command id** = the command's `event_id`, new on every send, echoed by the reply as `causation_id`. The saga stores `current_command_id` and ignores replies to any other.

**Where in the code.** `PaymentSaga.onReply` (correlation check first), `SagaInstance.currentCommandId`.

**"Ohh, so this is that":** idempotency key = "which effect"; correlation id = "which question".

**Interview answer.** "We separate the operation key, which the acquirer deduplicates on, from the command id, which correlates replies. Inquiries reuse the key but get new command ids, so the saga can tell the current answer from a stale one."

---

## 7. Inbox, stale and out-of-order replies

**Paystream example.** Two different problems, two defences (P7-4):
- The relay sends a reply twice (at-least-once, Phase 6). The **inbox** (`processed_events`, primary key `(group, event_id)`) is written in the business transaction, so the second copy is skipped.
- During a rebalance, authorization-service answers command c1 twice: UNKNOWN from the instance that timed out, then APPROVED from the one that inquired. Both are different messages, so the inbox lets both through, and the **correlation check** decides. Until the saga sends its own inquiry, it accepts the final answer to c1 whichever order they come in. An UNKNOWN after a final answer is stale.

**In simple words.** The inbox stops *the same letter twice*. The command id stops *yesterday's letter*.

**The concept.** **Effectively-once processing** = at-least-once delivery + an idempotent consumer. The inbox makes *any* handler idempotent by remembering message ids in the same transaction as the effect. Out-of-order or superseded messages are a separate problem and need domain knowledge (here: "is this the command I'm waiting for?").

**Where in the code.** `libs/paystream-inbox` (`Inbox.firstTime`), `SagaService.onReply`, `PaymentSagaTest.TwoRepliesToOneCommand`.

**"Ohh, so this is that":** dedup by message id; ignore by conversation.

**Interview answer.** "Duplicates are removed by an inbox table written in the same transaction as the state change. Stale or reordered replies are filtered by correlating the reply's causation id with the saga's current command. They're different failure modes, so they get different mechanisms."

---

## 8. Why a timer must not resend commands on a durable log

**Paystream example.** The 7d chaos E2E: authorization-service is killed and stays down while 3 payments are confirmed.

```
t0    3 authorize commands in Kafka, nobody consuming
t5    overdue-after (5 s in the E2E) passes: paystream_saga_overdue = 4, and NOTHING is sent
t40   authorization-service is back; Kafka hands it the same 4 commands
t41   4 POSTs, 4 approvals, 4 captures: each operation once at the bank
```

With timed resends, t5, t10 and t15 would each have added 4 more commands to the queue. They would all be delivered on restart: 16 commands for 4 payments.

**In simple words.** If the post office is closed, posting the letter again every hour doesn't help. It fills the box with copies.

**The concept.** A durable log already guarantees delivery once the consumer is back. A timeout on such a channel means "**the other side is slow or down**", not "the message was lost". So deadlines only **flag overdue** (a metric and an alert). The scheduler sends only *delayed decisions*: inquiries and void retries (P7-3).

**Where in the code.** `SagaScheduler` claims only `next_action = 'SEND'`; `next_action = 'AWAIT'` rows are counted (`paystream.saga.overdue`), never resent. `SagaSchedulerIT.anOverdueCommandIsCountedNeverResent`.

**"Ohh, so this is that":** on a log, silence means "wait and alert", not "send again".

**Interview answer.** "Our commands go through an outbox and Kafka, which already retry delivery. Resending on a timer only multiplies work when the consumer recovers. So deadlines raise an overdue alert, and the only scheduled sends are inquiries and compensation retries."

---

## 9. Semantic locks and row locks (and a deadlock we found)

**Paystream example 1, the semantic lock.** Cancel of an `AUTHORIZATION_PENDING` payment is a 409: the outcome is in flight, so cancel after it lands. The *status* is the lock, held across many transactions and possibly minutes.

**Paystream example 2, the row lock (a bug found in 7d).** Cancel and capture of the same AUTHORIZED payment at the same moment:

```
TX A (cancel)                         TX B (capture)
INSERT history (FK: S-lock payment)   INSERT history (FK: S-lock payment)
UPDATE payments ... waits for B's S   UPDATE payments ... waits for A's S
                    -> deadlock: MySQL kills one, the API answered 500
```

Hibernate flushes INSERTs before UPDATEs, and the history row's foreign key takes a **shared** lock on the payment. Fix: merchant writes load the payment with `SELECT … FOR UPDATE` first. The second request waits a few milliseconds, then reads `CANCELLED` and gets an honest 409. The race IT asserts "one wins, no 500, and **no conflict had to be retried**". That last assertion is what fails if the lock is removed.

**In simple words.** A "reserved" sign on a table works for the whole evening (semantic lock). The waiter's hand on the chair works for a second (row lock). You need both, and two waiters grabbing the same chair at once need a rule for who goes first.

**The concept.**
- A **semantic lock** is an application-level state that blocks conflicting actions in a saga, because database locks can't span its transactions.
- A **pessimistic row lock** (`FOR UPDATE`) serialises writers on one row within a transaction. The optimistic `version` stays as the safety net.
- **Deadlocks** come from locks taken in different orders. Here the order was hidden: an implicit FK lock, then an explicit UPDATE. Lock the parent row first, in one fixed order (payments, then saga_instances).

**Where in the code.** `PaymentRepository.findByIdForUpdate`, `PaymentService.loadForUpdate`; `AuthorizedLifecycleIT.cancelAndCaptureAtTheSameTimeExactlyOneWins`.

**"Ohh, so this is that":** statuses lock across transactions, rows lock within one, and foreign keys lock things you didn't write.

**Interview answer.** "Sagas need semantic locks: a pending status blocks a cancel. Inside one transaction we also lock the payment row before writing, because the history insert's foreign key took a shared lock first and two concurrent writers deadlocked. Our race test proved it, and it now also asserts that no retry was needed."

---

## 10. Deadlines as data

**Paystream example.** Every saga row carries its own alarm: `next_action` (SEND or AWAIT) and `next_action_at`. Every second the scheduler runs `… WHERE status = 'RUNNING' AND next_action = 'SEND' AND next_action_at <= now ORDER BY next_action_at LIMIT 1 FOR UPDATE SKIP LOCKED`. An authorization's 7-day validity is just `payments.expires_at`, handled by the same sweeper that expires unconfirmed payments (P7-11).

**In simple words.** Instead of setting a hundred kitchen timers, you write each deadline on its order slip and glance at the pile every second.

**The concept.** Storing deadlines in the database (instead of in-memory timers or delayed messages) makes them survive restarts, gives every instance the same view, and makes them queryable ("what's overdue?"). `SKIP LOCKED` lets several instances share the work without a leader. That is fine here because sagas are independent of each other, unlike the ordered outbox of Phase 6.

**Where in the code.** `SagaRepository.claimDue`, `SagaScheduler`, `ExpirySweeper` (one claim per waiting status, so the `(status, expires_at)` index gives the order with no sort).

**"Ohh, so this is that":** a deadline is a column plus a poller.

**Interview answer.** "Timeouts are stored as next-action timestamps on the saga row, polled with SKIP LOCKED by every instance. Restarts lose nothing, scaling out needs no leader, and an overdue query is just SQL."

---

## 11. Testing a state machine as a pure function

**Paystream example.** `PaymentSaga` has no Spring, no database and no clock. `PaymentSagaTest` (41 tests) drives a real `Payment` and `SagaInstance` through every (step, reply, current-or-stale) case in milliseconds: duplicate replies, the rebalance race, the inquiry budget, the void retry rule, late approvals. The ITs then check only the shell: transactions, outbox, inbox, Kafka, locks.

**In simple words.** Test the rulebook on paper first, then test that the clerk follows it.

**The concept.** **Functional core, imperative shell**: decisions are a pure function `(state, input) -> (new state, effects)`, and I/O lives in a thin wrapper. Pure functions are exhaustively testable and **mutation testing** is cheap. Each phase-7 PR breaks the code on purpose (drop the causation check, resend an awaited authorize, keep the old void key, remove the row lock) and shows that a test fails.

**Where in the code.** `PaymentSaga` + `Decision` (core), `SagaService` (shell), `PaymentSagaTest` vs `SagaFlowIT`/`AuthorizedLifecycleIT`.

**"Ohh, so this is that":** put the `if`s where no I/O can reach them, and test them there.

**Interview answer.** "The saga's decisions are a pure function returning the payment changes and the next command; a small service applies them in one transaction. That gave us a table-driven unit test of every state × reply, and mutation checks that prove the tests bite."

---

## Self-check questions

Write your answers as **t0/t1/t2 timelines** where a question asks "what happens".

1. The bank approves `pay_A` at t1, but our read timeout fired at t0.9. Walk through everything until `pay_A` is CAPTURED. How many POSTs does the bank see, and which ids do they carry?
2. Why is "connect timeout" a FAILED but "read timeout" an UNKNOWN? Give one way the bank could have charged the payer in each case, or explain why it can't.
3. A void to a bank that is down: walk through `void:1`, `void:2`, … with the 7c code and with the 7d fix. Why is reusing `void:1` right after an UNKNOWN, but wrong after a FAILED?
4. authorization-service is down for 10 minutes while 1,000 payments are confirmed. What does `paystream_saga_overdue` show over time? How many commands are in Kafka when it comes back, with our design and with "resend every 30 s"?
5. A reply to command c1 arrives after the saga already sent inquiry c2. Which defence ignores it: the inbox or the correlation check? Why can't the other one?
6. Cancel and capture arrive together for one AUTHORIZED payment. Without `FOR UPDATE`, draw the lock timeline that ends in a deadlock. With it, what does each request return?
7. (Design) Phase 9 adds refunds. Is a refund a compensation or a forward step? Which side of the pivot is it on, and what does that say about how it must be retried?
