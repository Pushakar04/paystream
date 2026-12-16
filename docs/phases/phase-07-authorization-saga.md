# Phase 7: Authorization and saga orchestration

| | |
|---|---|
| **Status** | Design APPROVED (P7-1..14, §11). **7a** merged (#24, §12). **7b** merged (#25, §13). **7c** merged (#26, §14). **7d** (manual capture, cancel/expiry → void, late approvals, chaos E2E) in review (§15). Phase 7 complete when 7d merges |
| **Branch** | `phase/07-authorization-saga` |
| **Blueprint sections** | §6 (authorization-service, acquirer-simulator), §8.2 (`saga_instances`), §8.4 (`authorization_db`), §9.1/9.3 (commands and replies), §11 (state machine, saga), §12.1 (success), §12.4 (timeout → unknown → inquiry), §14.1 (timeouts), §19.2 row 7 |
| **Exit criteria (blueprint §19.2)** | E2E: **success**, **decline**, **timeout → UNKNOWN → inquiry resolves**. Tests for **duplicate** and **out-of-order** replies |
| **Planned PRs** | **7a** contracts + inbox library + acquirer-simulator · **7b** authorization-service · **7c** orchestrator: confirm, authorize, auto-capture, unknown → inquiry · **7d** manual capture, cancel → void, authorization expiry, late approvals, chaos E2E, learning doc (P7-14) |
| **Headline challenges** | (1) The blueprint **re-sends commands on timeout**. Over an outbox and a durable log that only piles up duplicates (§2.4). (2) It uses **one id for two jobs**: "which message is this reply for?" and "which money operation is this at the bank?" (§2.3). (3) Its state machine and its saga diagram **disagree** on what a failed capture does (§2.7). (4) Cancelling an authorized payment needs a **void that can itself time out** (§2.6). (5) An inquiry that says **NOT_FOUND** two seconds after a timeout can be wrong (§2.5) |

---

## 1. Business problem

Until now a payment can be created, cancelled or expire, but **no money moves**. Phase 7 makes `confirm` real: Paystream asks a (simulated) acquirer bank to **authorize** the amount on the payer's card, then **captures** it.

The hard part is not the happy path. It's the phone call that hangs up halfway:

### 1.1 The double-charge timeline (why this phase exists)

Acme Shoes confirms `pay_A` for ₹1,250.

```
t0     Paystream → acquirer: POST /authorize (₹1,250, card tok_visa)
t0+1s  acquirer: approves, puts a ₹1,250 hold on the payer's card, starts replying
t0+2s  Paystream: read timeout. No answer.
```

What is the truth at `t0+2s`? **Nobody at Paystream knows.** The hold may exist or not. Three tempting reactions, and what each costs:

| Reaction | What happens if the acquirer had approved |
|---|---|
| "Timeout = declined" | We tell Acme "declined". The payer retries with a new payment → **two holds**, and the first one is never captured or released (until it expires days later) |
| "Retry the authorization" with a **new** request | The acquirer sees a second, different request → **second hold**, maybe a **double charge** |
| "Retry with the **same** request id" | Safe only if the acquirer deduplicates by our id. Ours does (§3) |
| **"Mark it UNKNOWN, then ask the acquirer what happened"** | Correct: an *inquiry* by the same request id returns APPROVED, and we continue to capture |

> **Simple words.** You phone the bank to move money and the line drops. You don't phone again and say "move money" (it might happen twice). You phone and ask, "did my last request go through? Its reference was rq1."
>
> **Concept.** An **unknown outcome**. A timeout means "don't know", never "no". The fix is an **idempotency key towards the third party** plus a **status inquiry**.
>
> **Ohh, so this is that:** timeout ≠ failure.

### 1.2 Who does what (scope)

| In Phase 7 | Not in Phase 7 (and why) |
|---|---|
| `POST /v1/payments/{id}/confirm`, `confirm: true` on create | Refunds: Phase 9 (separate aggregate) |
| Authorization, automatic and manual capture (one capture ≤ authorized) | Ledger posting and "saga complete on `ledger.entry_posted`": Phase 8 adds that step |
| Cancel after authorization → **void** | Reconciliation resolving long-unknown outcomes: Phase 9 |
| Authorization expiry (7 days) → void | Circuit breakers, bulkheads (Resilience4j): Phase 11. Phase 7 has **timeouts** only (P7-9) |
| Unknown outcome → status inquiry with backoff | Admin "resolve" endpoint: needs admin identity, Phase 13 (runbook SQL meanwhile) |
| acquirer-simulator, authorization-service, inbox library | Webhooks for these events: Phase 10 |

---

## 2. System design

### 2.1 The picture

```mermaid
flowchart LR
    M["Merchant backend"] -->|"POST /confirm, /capture, /cancel"| GW["api-gateway"]
    GW --> PS
    subgraph PS["payment-service (orchestrator)"]
        API["PaymentService"] -->|"same TX"| PDB[("payment_db<br/>payments · saga_instances<br/>outbox · processed_events")]
        RC["ReplyConsumer<br/>(inbox + saga)"] -->|"same TX"| PDB
        SCH["SagaScheduler<br/>(delayed commands, overdue)"] -->|"same TX"| PDB
    end
    PDB -.->|"relay"| CMD[["authorization.commands.v1<br/>key payment_id"]]
    CMD --> AS
    subgraph AS["authorization-service (acquirer boundary)"]
        CC["CommandConsumer"] -->|"attempt row"| ADB[("authorization_db<br/>authorization_attempts<br/>outbox")]
        CC -->|"HTTP, timeouts,<br/>request id"| SIM
    end
    SIM["acquirer-simulator<br/>(the 'bank', external)"]
    ADB -.->|"relay"| REP[["authorization.replies.v1<br/>key payment_id"]]
    REP --> RC
    PDB -.->|"relay"| PE[["payment.events.v1"]]
    PE -.->|"Phase 8+"| LATER["ledger · notifications · reporting"]
```

- **payment-service owns the payment and the saga.** It decides what happens next. Blueprint §11.3 explains why this is orchestration rather than choreography; we keep that.
- **authorization-service owns the conversation with the acquirer.** It's an anti-corruption layer: the acquirer's vocabulary, timeouts and quirks stop at its boundary. It's also the only component with acquirer credentials. That's a smaller security and PCI surface, and it scales separately from the API.
- **Commands and replies go through the outbox (Phase 6).** "Payment is now AUTHORIZATION_PENDING" and "send AuthorizePayment" commit together. A direct HTTP call from payment-service to the acquirer would be the dual write again.

> **Challenge: is authorization-service worth being a separate service?** One fewer service would be simpler. What tips it: (a) acquirer calls block for up to 2 s, and they should never consume the threads that serve merchants' API calls; (b) it holds the acquirer credentials; (c) a second acquirer (routing) would only change this service. It is **not** split further: one service, one database, no "acquirer-router" or "inquiry-service".

### 2.2 The saga: steps, not just statuses

The payment's `status` is the business truth that merchants see. The saga row holds the **mechanics**: which command is in flight, when to act next, how many tries.

```mermaid
stateDiagram-v2
    [*] --> AUTHORIZE : confirm
    AUTHORIZE --> CAPTURE : approved and AUTOMATIC
    AUTHORIZE --> WAITING : approved and MANUAL
    AUTHORIZE --> DONE : declined / failed
    AUTHORIZE --> INQUIRE : outcome unknown
    INQUIRE --> INQUIRE : still unknown (backoff)
    INQUIRE --> CAPTURE : approved and AUTOMATIC
    INQUIRE --> WAITING : approved and MANUAL
    INQUIRE --> DONE : not processed (age ≥ 60 s) → DECLINED
    INQUIRE --> STUCK : inquiry budget spent
    WAITING --> CAPTURE : merchant captures
    WAITING --> VOID : merchant cancels / 7-day expiry
    CAPTURE --> DONE : captured
    CAPTURE --> INQUIRE : capture outcome unknown
    CAPTURE --> VOID : capture failed and AUTOMATIC
    CAPTURE --> WAITING : capture failed and MANUAL
    VOID --> DONE : voided
    VOID --> VOID : unknown / error (retry forever, alert)
    DONE --> [*]
```

`INQUIRE` remembers which operation it inquires about (authorize, capture or void). Every arrow is **one transaction**:

```
inbox insert → load payment + saga (optimistic locks) → check the reply matches (§2.3)
→ payment transition + status history + payment.* event → saga step change → next command in the outbox
```

Phase 8 inserts a `LEDGER` step between `CAPTURE` and `DONE`. The shape above is built so that is an insertion, not a rewrite.

### 2.3 Challenge: one id for two jobs (command id vs operation key)

The blueprint gives every command a `command_id` and says a resend reuses it, "so the acquirer dedupes". That single id is asked to do **two different jobs**:

| Job | Question it answers | Must be… |
|---|---|---|
| **Correlation** | "Is this reply about the command I'm waiting for, or a leftover?" | **new for every message we send** |
| **Bank idempotency** | "Is this the same money operation the acquirer already saw?" | **the same for every send and every inquiry about one operation** |

Where one id breaks: we send `InquireStatus` (still unknown), wait 10 s, send it again. Both replies say "still unknown". With one shared id, both look current, and the second one burns another inquiry from the budget. With a new id per send, the first one is a leftover and is ignored.

**Proposal (P7-2):**
- `command_id` = the command message's own **`event_id`**. A reply carries it as its **`causation_id`**: that is exactly what the envelope's `causation_id` means (Phase 5), so no new field is needed. The saga stores `current_command_id`. A reply whose `causation_id` ≠ `current_command_id` is stale: count it, acknowledge it, ignore it.
- `acquirer_request_id` = **`<payment_id>:<operation>:<n>`**, where `n` only increases when a **new** attempt at the operation is allowed (only for capture, after a definitive failure, by the merchant). Every resend and every inquiry about that operation reuses it. authorization-service stores it `UNIQUE`; the simulator deduplicates by it.

> **Simple words.** Your parcel has a **tracking number** (the operation: it never changes) and every call to the courier has a **call reference** (new each time). "The reply to call #3" and "parcel XYZ" are different questions.
>
> **Ohh, so this is that:** correlation id ≠ idempotency key.

### 2.4 Challenge: don't re-send commands on a timer

Blueprint §11.2: the sweeper "re-sends the same command … up to N attempts" when a step's deadline passes. That's right for a **lossy** transport (UDP, an HTTP call that may never have arrived). Ours isn't lossy:
- the command is in the outbox, then in Kafka (replicated, `acks=all`);
- the reply is written through authorization-service's outbox.

So if no reply arrives, the only causes are:

| Why no reply yet | Does a resend help? |
|---|---|
| authorization-service is down or lagging | **No**: the original is still in the queue. A resend adds a duplicate behind it, and with 1,000 waiting payments it doubles the backlog exactly when the system is struggling |
| The acquirer is slow (its call is inside the 2 s timeout) | No: the reply is coming |
| The command went to authorization-service's dead-letter topic (a bug) | No: the resend dies the same way |

**Proposal (P7-3):** no timed resends.
- A step past its deadline is flagged **overdue** (metric + alert, runbook).
- The **SagaScheduler** sends only commands that must be **delayed** by design: the next inquiry (backoff 2 s, 10 s, 60 s, 5 min) and the next void retry.

Those are new decisions (new `command_id`), not resends.

> **Ohh, so this is that:** retry on a timer is for lossy pipes. Ours is a durable log, so "late" means "queued", not "lost".

### 2.5 The acquirer boundary: classify every outcome (P7-5)

authorization-service turns every HTTP result into exactly one of four outcomes. This is the most important table in the phase:

| What happened on the wire | Did the acquirer process it? | Outcome | Reply |
|---|---|---|---|
| `200` APPROVED / CAPTURED / VOIDED | yes | **SUCCEEDED** | `AuthorizationApproved` / `CaptureSucceeded` / `VoidSucceeded` |
| `200` DECLINED (e.g. `insufficient_funds`) | yes, said no | **DECLINED** | `AuthorizationDeclined` / `CaptureFailed` |
| `4xx` validation error (our bug, bad request) | no | **FAILED** (definitive) | `OperationFailed` |
| **connect** refused / connect timeout | no (TCP never opened, the request was never sent) | **FAILED** | `OperationFailed` |
| **read** timeout, connection reset after sending, `5xx`, unparseable body | **maybe** | **UNKNOWN** | `OperationOutcomeUnknown` |

Rules that follow from it:
- **Never re-POST** an operation whose outcome is UNKNOWN. Only `GET /status/{acquirer_request_id}`.
- **NOT_FOUND is trusted only when old enough.** An inquiry 2 s after a timeout can return NOT_FOUND while the original request is still queued inside the bank. We conclude "not processed" only when NOT_FOUND **and** the request is ≥ 60 s old (`not-found-after`). Before that, NOT_FOUND counts as "still unknown".
- A **redelivered command** for an `acquirer_request_id` that already has an attempt row is never sent twice:
  - `SUCCEEDED` / `DECLINED` / `FAILED`: reply again from the stored result (a duplicate reply is harmless, §2.8);
  - `PENDING` (crashed mid-call) or `UNKNOWN`: inquire instead.

> **Simple words.** Hanging up *before* the bank picked up means the bank never heard you. Hanging up *after* you spoke means it might have.
>
> **Concept.** **Connect timeout vs read timeout.** The first is safe to call a failure; the second is an unknown outcome.

### 2.6 Cancel after authorization: compensation that must not fail (P7-6)

Blueprint state machine: `AUTHORIZED → CANCELLED : void`. But a void is a call to the bank, and it can time out too. Two options:

| Option | Merchant sees | Problem |
|---|---|---|
| New status `VOID_PENDING` until the bank confirms | `VOID_PENDING`, then `CANCELLED` | One more status in the public API, and every client must handle it. It also suggests the cancel could still "fail", and it can't: we will never capture |
| **`CANCELLED` immediately; the void is a saga step that is retried until it succeeds** | `CANCELLED` | The hold on the payer's card lasts until the void lands (seconds, or longer if the bank is down). Visible as saga step `VOID` + alert |

**Proposal: the second.** The merchant's decision is final the moment we commit it. Releasing the hold is **compensation**, and a compensation must be:
- **idempotent**: the same `acquirer_request_id` for every try;
- **retried until it succeeds**: backoff capped at 5 min, alert after 4 tries, never "give up".

> **As built (7d, §15.2 item 1):** "the same `acquirer_request_id` for every try" holds while a try's outcome is **unknown**. A try that **definitely did not happen** (never sent, never processed) moves to `void:n+1`: authorization-service POSTs a request id at most once, so reusing it would only ever get the same FAILED re-reply.

The same step is used for:
- authorization **expiry** (7 days without capture → `EXPIRED` + void);
- a **late approval**: an `AuthorizationApproved` (or `CaptureSucceeded`) for a payment we already marked `DECLINED`/`FAILED`/`EXPIRED`/`CANCELLED`. This is a real discrepancy (the payer has a hold we don't want), so: log + metric + void.

> **Simple words.** You cancel a restaurant booking. The restaurant may not have updated its book yet, but *you* are not coming. Your assistant keeps phoning until they confirm. Nobody "un-cancels".
>
> **Concept.** In a saga, a **compensating action must eventually succeed**: retry it forever with backoff and alert. A compensation that can fail leaves the system in a state nobody designed.

### 2.7 Challenge: what does a failed capture do?

The blueprint contradicts itself:
- §11.1 state machine: `CAPTURE_PENDING → AUTHORIZED : capture failed definitively (retryable by merchant)`.
- §11.2 saga diagram: `capture failed definitively → Compensation: VOID → CANCELLED`.

Both are right, for different merchants (P7-7):

| `capture_method` | Who asked for the capture? | After a definitive capture failure |
|---|---|---|
| `MANUAL` | the merchant, explicitly | back to `AUTHORIZED` (event `payment.capture_failed`). The merchant may try again (new `acquirer_request_id`, `n+1`) or cancel; otherwise it expires in 7 days |
| `AUTOMATIC` | nobody, it was automatic | `AUTHORIZED` (`payment.capture_failed`), then immediately `CANCELLED` (reason `capture_failed`) + void, in the same transaction. A merchant who never captures manually shouldn't find a payment stuck in `AUTHORIZED` |

**Capture is the pivot.** Before a successful capture, every failure is **compensated** (void). After it, money has moved. Later steps (ledger in Phase 8) are **retried until they succeed**, never reversed.

### 2.8 Duplicate and out-of-order replies (exit criterion)

Two independent defences, because they solve different problems (P7-4):

| Defence | Catches | Mechanism |
|---|---|---|
| **Inbox** (`processed_events`, new library) | the **same message twice** (relay resend, consumer crash before commit, rebalance) | `INSERT (consumer_group, event_id)` in the business transaction. Duplicate key → skip, acknowledge |
| **Correlation check** | a **different, out-of-date message**: the reply to an old inquiry, a re-reply after a redelivered command | `reply.causation_id == saga.current_command_id`, otherwise stale: count `paystream.saga.replies.stale`, acknowledge |
| **Terminal states absorb** | anything after `DECLINED`/`FAILED`/`CANCELLED`/`EXPIRED`/`CAPTURED` | no transition. **Exception:** a success reply on a payment we gave up on triggers the void of §2.6 |

**Why authorization-service needs no inbox.** Its side effect already has a natural unique key: `authorization_attempts.acquirer_request_id`. A duplicate command finds the row and acts by its status (§2.5). A generic inbox would only add a second table that says the same thing.

> **Ohh, so this is that:** the inbox stops *the same letter twice*; the command id stops *yesterday's letter*.

### 2.9 Consumer failure policy (same rule as Phase 6c)

Both consumers (payment-service: replies; authorization-service: commands) use blocking retry per partition, so a payment's messages stay in order:

| Failure | Handling |
|---|---|
| MySQL unavailable, lock wait timeout, deadlock, optimistic-lock conflict (e.g. the merchant cancelled concurrently) | **retried**, exponential 200 ms → 5 s, unbounded, lag alert |
| anything else (undecodable, unknown command, a bug) | **DLT** at once, offset committed, `paystream.consumer.dlt` alert. The saga then becomes **overdue** (§2.4) and the runbook says what to do |

The **acquirer** being down is *not* a consumer failure. It is a business outcome (FAILED or UNKNOWN) that authorization-service replies with. The consumer never blocks a partition waiting for the bank.

### 2.10 Deadlines and the scheduler

`saga_instances.next_action_at` is the one "alarm clock" per saga:

| Step | `next_action_at` | When it fires |
|---|---|---|
| `AUTHORIZE`, `CAPTURE`, `VOID` (command in flight) | sent + 30 s (`overdue-after`) | flag overdue (metric, log). Nothing is sent |
| `INQUIRE` | per backoff: +2 s, +10 s, +60 s, +5 min | send the next `InquireStatus` (new `command_id`). After the last: saga `STUCK`, payment stays `OUTCOME_UNKNOWN`/`CAPTURE_UNKNOWN`, alert. Phase 9 reconciliation resolves |
| `VOID` after an unknown/failed reply | backoff 2 s → 5 min cap | send `VoidAuthorization` again (same `acquirer_request_id`) |
| `WAITING` | `null` | the authorization expiry runs on `payments.expires_at` (P7-11) |

The scheduler claims due sagas with `SELECT … WHERE status IN ('RUNNING') AND next_action_at <= now ORDER BY next_action_at LIMIT 100 FOR UPDATE SKIP LOCKED`.

Here `SKIP LOCKED` is correct (Phase 6 lesson 5 said "parallel and unordered"): each saga is independent, and within one saga the row lock plus the optimistic version serialise the scheduler against the reply consumer.

**Expiry reuses `expires_at` (P7-11).** Phase 3's sweeper expires `CREATED` payments whose `expires_at` has passed (30 min). At authorization we set `expires_at = authorized_at + 7 days`, and the same sweeper also expires `AUTHORIZED` payments, adding the void. Same index `(status, expires_at)`, one sweeper, and `expires_at` keeps one meaning: "when the state we're waiting in runs out".

### 2.11 Observability

| Metric | Meaning | Alert (wired in Phase 18) |
|---|---|---|
| `paystream.saga.transitions{step,outcome}` | counter per saga arrow | — |
| `paystream.saga.overdue{step}` | gauge: sagas past their deadline with a command in flight | > 0 for 2 min |
| `paystream.saga.stuck` | gauge: `STUCK` sagas | > 0 |
| `paystream.saga.replies.stale` / `.duplicate` | counters | — (tests assert them) |
| `paystream.saga.discrepancy{kind}` | late approval on a terminal payment | > 0 |
| `paystream.acquirer.calls{operation,outcome}`, `paystream.acquirer.latency` | per call, timer with histogram | UNKNOWN rate > 1 % for 5 min |
| `paystream.payment.confirm_to_terminal` | timer: confirm → AUTHORIZED/DECLINED/FAILED | (reported, not alerted; Phase 15 measures) |

---

## 3. Technology choices

| Need | Choice | Why / alternatives |
|---|---|---|
| Acquirer simulator | **Spring Boot (servlet) app** in `simulators/acquirer-simulator`, in-memory state | Same stack, so nothing new to learn. WireMock would fake HTTP but not the *semantics* (dedupe by request id, inquiry finds what authorize did, "processed but slow"). In-memory is enough until settlement files (Phase 9) need persistence |
| HTTP client to the acquirer | Spring `RestClient` on the JDK `HttpClient`, **connect 500 ms, read 2 s** | Blocking is right in a Kafka listener thread. No reactive stack needed |
| Resilience | **Timeouts only** (P7-9) | A circuit breaker changes availability, not correctness. Phase 11 adds Resilience4j (CB, bulkhead) with measured thresholds |
| Inbox | new **`libs/paystream-inbox`** (JdbcTemplate, ~3 classes) | Phase 6 §4.3 contract. First real user |
| Saga persistence | `saga_instances` table, explicit columns | The blueprint's `context JSON` is dropped: every field is known, typed and indexed |
| Orchestration framework (Axon, Temporal, Camunda) | **none** | One saga type with 5 steps. A workflow engine is a new runtime to operate and learn, for a state machine we can test as a `Map` (P7-1). Revisit if saga types multiply |

---

## 4. Database design

### 4.1 payment_db `V5__saga.sql`

```sql
CREATE TABLE saga_instances (
  id                  BINARY(16)   NOT NULL,        -- = the payment id (one payment saga per payment)
  saga_type           VARCHAR(24)  NOT NULL,        -- PAYMENT (Phase 9 adds REFUND, keyed by refund id)
  status              VARCHAR(16)  NOT NULL,        -- RUNNING | WAITING | COMPLETED | STUCK
  current_step        VARCHAR(24)  NOT NULL,        -- AUTHORIZE | CAPTURE | VOID | INQUIRE | WAITING | DONE
  inquiry_operation   VARCHAR(16)  NULL,            -- AUTHORIZE | CAPTURE | VOID while current_step = INQUIRE
  current_command_id  BINARY(16)   NULL,            -- event_id of the command we wait a reply for (§2.3)
  operation_key       VARCHAR(80)  NULL,            -- acquirer_request_id of the operation in flight
  capture_attempt     INT          NOT NULL DEFAULT 0,  -- n in <payment>:capture:<n>
  step_attempt        INT          NOT NULL DEFAULT 0,  -- inquiries / void retries sent for this operation
  next_action_at      DATETIME(6)  NULL,            -- §2.10
  stuck_reason        VARCHAR(64)  NULL,
  created_at          DATETIME(6)  NOT NULL,
  updated_at          DATETIME(6)  NOT NULL,
  version             INT          NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  KEY idx_saga_due (status, next_action_at),
  CONSTRAINT fk_saga_payment FOREIGN KEY (id) REFERENCES payments (id),
  CONSTRAINT chk_saga_status CHECK (status IN ('RUNNING', 'WAITING', 'COMPLETED', 'STUCK'))
) ENGINE=InnoDB;
```

Plus `processed_events` (canonical inbox DDL from `libs/paystream-inbox`, copied verbatim like the outbox) and `payments.authorization_code VARCHAR(16) NULL`. Everything else the payment needs already exists since Phase 3: `amount_authorized`, `amount_captured`, `card_brand`, `card_last4`, `acquirer_reference`, `failure_code`, `authorized_at`, `captured_at`, the `CHECK` constraints and `idx_pay_status_expires`.

**Lock order** (to avoid deadlocks): every transaction that touches both locks `payments` first, then `saga_instances`.

> **As built (7c):** the table gained `next_action` (SEND / AWAIT), `capture_amount`, more CHECKs, and `idx_saga_due` covers `next_action`. `inquiry_operation` is AUTHORIZE or CAPTURE only (a void is retried, never inquired). The migration is the source of truth; see §14.2 for why.

### 4.2 authorization_db `V1__authorization.sql` (new service)

```sql
CREATE TABLE authorization_attempts (
  id                   BINARY(16)   NOT NULL,
  acquirer_request_id  VARCHAR(80)  NOT NULL,       -- our idempotency key towards the acquirer (§2.3)
  payment_id           BINARY(16)   NOT NULL,
  merchant_id          BINARY(16)   NOT NULL,
  operation            VARCHAR(16)  NOT NULL,       -- AUTHORIZE | CAPTURE | VOID
  amount               BIGINT       NULL,           -- NULL for VOID
  currency             CHAR(3)      NOT NULL,
  status               VARCHAR(16)  NOT NULL,       -- PENDING | SUCCEEDED | DECLINED | FAILED | UNKNOWN
  outcome_code         VARCHAR(48)  NULL,           -- decline / failure code from the acquirer
  acquirer_reference   VARCHAR(64)  NULL,
  authorization_code   VARCHAR(16)  NULL,
  card_brand           VARCHAR(16)  NULL,
  card_last4           CHAR(4)      NULL,
  first_sent_at        DATETIME(6)  NULL,           -- for the NOT_FOUND age rule (§2.5)
  completed_at         DATETIME(6)  NULL,
  created_at           DATETIME(6)  NOT NULL,
  updated_at           DATETIME(6)  NOT NULL,
  version              INT          NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_attempt_request (acquirer_request_id),
  KEY idx_attempt_payment (payment_id, id),
  KEY idx_attempt_status_created (status, created_at),   -- find PENDING / UNKNOWN (runbook, Phase 9)
  CONSTRAINT chk_attempt_operation CHECK (operation IN ('AUTHORIZE', 'CAPTURE', 'VOID')),
  CONSTRAINT chk_attempt_status CHECK (status IN ('PENDING', 'SUCCEEDED', 'DECLINED', 'FAILED', 'UNKNOWN'))
) ENGINE=InnoDB;
```

> **As built (7b):** `currency` is nullable (a void has none), `first_sent_at` is NOT NULL, and two columns were added: `result_amount` and `resolved_via`. Reasons in §13.2.

Plus the canonical outbox DDL. The token is **not** stored here: it lives on the payment, travels in the command, and is passed to the acquirer.

**Two short transactions around the HTTP call**, never one long one:

```
TX1  INSERT attempt (PENDING, first_sent_at = now)   ← unique key: a duplicate finds the existing row
     (no transaction open)  HTTP to the acquirer, ≤ 2.5 s
TX2  UPDATE attempt → outcome; INSERT reply into the outbox
     then commit the Kafka offset
```

A crash between TX1 and TX2 leaves `PENDING`. The redelivered command sees it and **inquires** (§2.5).

The `authorization_db` schema and its two users already exist (Phase 1 init script).

---

## 5. Contracts

### 5.1 API (payment-service, through the gateway)

| Endpoint | Idempotency-Key | From status | Response |
|---|---|---|---|
| `POST /v1/payments` with `"confirm": true` | required | — | **202** `AUTHORIZATION_PENDING` (instead of 201 `CREATED`) |
| `POST /v1/payments/{id}/confirm` | required | `CREATED`, and `now < expires_at` | **202** `AUTHORIZATION_PENDING`. 422 `PAYMENT_EXPIRED` if past `expires_at`, even if the sweeper hasn't run yet (Phase 3 promise). 409 otherwise |
| `POST /v1/payments/{id}/capture` `{ "amount"?: n }` | required | `AUTHORIZED`, `MANUAL` | **202** `CAPTURE_PENDING`. `amount` ≤ `amount_authorized`, default all. One capture per payment; the rest of the hold is released by the acquirer. 409 for `AUTOMATIC` (`CAPTURE_NOT_ALLOWED`) |
| `POST /v1/payments/{id}/cancel` | required | `CREATED` (as today) **or `AUTHORIZED`** | 200 `CANCELLED`. From `AUTHORIZED` a void follows asynchronously (§2.6) |
| `GET /v1/payments/{id}` | — | — | adds `amount_authorized`, `amount_captured`, `authorized_at`, `captured_at`, `failure_code`, `payment_method.brand/last4` once known |

**Why 202, not 200.** The result comes later (Kafka round trip and the bank), so the merchant polls `GET` or, from Phase 10, receives a webhook. `confirm` never waits for the bank (blueprint ADR-008).

Cancel from `AUTHORIZATION_PENDING`, `OUTCOME_UNKNOWN`, `CAPTURE_PENDING` or `CAPTURE_UNKNOWN` → 409. The outcome is in flight, and the merchant can cancel once it lands.

### 5.2 Topics (added to `Topics.java`, provisioned by their producers)

| Topic | Key | Partitions | Retention | Producer → consumer (group) |
|---|---|---|---|---|
| `paystream.authorization.commands.v1` | `payment_id` | 12 | 3 d | payment-service → authorization-service (`authorization-service`) |
| `paystream.authorization.replies.v1` | `payment_id` | 12 | 7 d | authorization-service → payment-service (`payment-service-saga`) |

### 5.3 Messages (same envelope and codec as Phase 5, schema + compatibility tests per type)

**Commands** (`aggregate_type` = `payment`, `aggregate_id` = payment id, producer payment-service):

| Type | `data` |
|---|---|
| `AuthorizePayment` v1 | `acquirer_request_id`, `amount`, `currency`, `payment_method {type, token}`, `merchant_id`, `livemode` |
| `CapturePayment` v1 | `acquirer_request_id`, `authorization_request_id`, `amount`, `currency` |
| `VoidAuthorization` v1 | `acquirer_request_id`, `authorization_request_id` |
| `InquireStatus` v1 | `acquirer_request_id`, `operation` |

**Replies** (producer authorization-service, `causation_id` = the command's `event_id`):

| Type | `data` |
|---|---|
| `AuthorizationApproved` v1 | `acquirer_request_id`, `amount_authorized`, `authorization_code`, `acquirer_reference`, `card {brand, last4}`, `via` (`REQUEST` \| `INQUIRY`) |
| `AuthorizationDeclined` v1 | `acquirer_request_id`, `decline_code`, `via` |
| `CaptureSucceeded` v1 | `acquirer_request_id`, `amount_captured`, `acquirer_reference`, `via` |
| `CaptureFailed` v1 | `acquirer_request_id`, `failure_code`, `via` |
| `VoidSucceeded` v1 | `acquirer_request_id`, `via` |
| `OperationFailed` v1 | `acquirer_request_id`, `operation`, `failure_code` (`acquirer_unreachable`, `acquirer_rejected_request`, `not_processed`) |
| `OperationOutcomeUnknown` v1 | `acquirer_request_id`, `operation`, `reason` (`timeout`, `acquirer_5xx`, …) |

Names follow blueprint §9.3 (PascalCase for commands and replies, `noun.verb_past` for domain events: Phase 5 lesson 1).

> **Correction found in 7a (§12.2):** the PascalCase names above are the *Java* names. On the wire, `event_type` must match the **released** envelope schema `^[a-z][a-z_]*\.[a-z][a-z_]*$`, so the wire names are `authorization.authorize_payment`, `authorization.capture_payment`, `authorization.void_authorization`, `authorization.inquire_status` (commands) and `authorization.approved`, `.declined`, `.capture_succeeded`, `.capture_failed`, `.void_succeeded`, `.operation_failed`, `.operation_outcome_unknown` (replies). Every command and reply also carries `payment_id`, and `AuthorizePayment` does **not** repeat `merchant_id`/`livemode` (they are in the envelope). `RefundPayment` and the refund replies come in Phase 9. The blueprint's `AuthorizationOutcomeUnknown` is merged into `OperationOutcomeUnknown {operation}`: one type, three operations.

**Payment events: one per status transition (P7-7).** Added, v1 each:
- `payment.authorization_pending`, `payment.authorized`, `payment.declined`, `payment.failed`, `payment.outcome_unknown`;
- `payment.capture_pending`, `payment.captured`, `payment.capture_unknown`, `payment.capture_failed`.

`payment.cancelled` and `payment.expired` can now leave `AUTHORIZED` as well as `CREATED`. A consumer may need to know which, e.g. "was there a hold to release?". Their v1 payloads don't say, so both get an **optional `previous_status`** field. That is a new schema revision (`r2`), additive, and passes the Phase 5 compatibility check. `cancellation_reason` gains `capture_failed` (§2.7). The enum is open since Phase 5, so older readers see `unknown` rather than failing.

The blueprint catalogue lacks `capture_pending`, `capture_unknown` and `failed`. The rule "every transition emits an event" (blueprint §11.1) requires them.

### 5.4 Configuration

```yaml
paystream:
  saga:                         # payment-service
    overdue-after: 30s
    inquiry-backoff: 2s, 10s, 60s, 5m     # then STUCK
    void-backoff: 2s, 10s, 60s, 5m        # then every 5m, forever
    authorization-validity: 7d
    scheduler-interval: 1s
  acquirer:                     # authorization-service
    base-url: ${ACQUIRER_URL}
    api-key: ${ACQUIRER_API_KEY}          # the simulator checks it; Secrets Manager in AWS
    connect-timeout: 500ms
    read-timeout: 2s
    not-found-after: 60s
```

Tests shorten these. The E2E runs with `inquiry-backoff: 1s, 2s, 4s` and `not-found-after: 3s`.

---

## 6. Flows

### 6.1 Success, automatic capture

```mermaid
sequenceDiagram
    autonumber
    participant M as Merchant
    participant P as payment-service
    participant K as Kafka
    participant A as authorization-service
    participant X as acquirer-simulator
    M->>P: POST /v1/payments/pay_A/confirm (Idempotency-Key)
    P->>P: TX: AUTHORIZATION_PENDING, saga AUTHORIZE (cmd c1, rq pay_A:authorize:1), outbox AuthorizePayment + payment.authorization_pending
    P-->>M: 202 AUTHORIZATION_PENDING
    K->>A: AuthorizePayment c1
    A->>A: TX1 attempt rq PENDING
    A->>X: POST /authorize (Idempotency-Key rq, 2 s timeout)
    X-->>A: 200 APPROVED, auth code, brand, last4
    A->>A: TX2 attempt SUCCEEDED, outbox AuthorizationApproved (causation c1)
    K->>P: AuthorizationApproved
    P->>P: TX: inbox, causation = c1 ok, AUTHORIZED, then CAPTURE_PENDING, saga CAPTURE (cmd c2, rq pay_A:capture:1), outbox CapturePayment + 2 events
    K->>A: CapturePayment c2
    A->>X: POST /capture
    X-->>A: 200 CAPTURED
    A->>A: TX attempt SUCCEEDED, outbox CaptureSucceeded (causation c2)
    K->>P: CaptureSucceeded
    P->>P: TX: inbox, CAPTURED, saga DONE, outbox payment.captured
```

Approval and the capture request are one transaction for `AUTOMATIC`: `AUTHORIZED → CAPTURE_PENDING` happen together, with both status-history rows and both events.

### 6.2 Timeout → UNKNOWN → inquiry resolves (exit criterion)

```mermaid
sequenceDiagram
    autonumber
    participant P as payment-service
    participant K as Kafka
    participant A as authorization-service
    participant X as acquirer-simulator
    K->>A: AuthorizePayment c1 (rq1)
    A->>X: POST /authorize rq1
    Note over X: approves at once, answers after 5 s (tok_timeout_then_success)
    X--xA: read timeout (2 s)
    A->>A: attempt UNKNOWN, outbox OperationOutcomeUnknown (causation c1)
    K->>P: OutcomeUnknown
    P->>P: TX: OUTCOME_UNKNOWN, saga INQUIRE(AUTHORIZE), next_action_at = now + 2 s
    Note over P: SagaScheduler fires at +2 s
    P->>P: TX: saga cmd c2, outbox InquireStatus rq1
    K->>A: InquireStatus c2
    A->>X: GET /status/rq1
    X-->>A: APPROVED
    A->>A: TX attempt SUCCEEDED, outbox AuthorizationApproved via INQUIRY (causation c2)
    K->>P: AuthorizationApproved (c2 = current, ok)
    P->>P: TX: AUTHORIZED, continues to capture as in 6.1
```

If the acquirer never processed rq1 (`tok_timeout_not_processed`): inquiries return NOT_FOUND. The first ones count as "still unknown" (age < 60 s). The first inquiry after 60 s gets `OperationFailed(not_processed)` and the payment becomes `DECLINED` with `failure_code = acquirer_not_processed`. If the inquiry budget runs out first (the acquirer is unreachable), the saga becomes `STUCK` (§2.10).

### 6.3 Cancel an authorized payment → void

```mermaid
sequenceDiagram
    autonumber
    participant M as Merchant
    participant P as payment-service
    participant K as Kafka
    participant A as authorization-service
    participant X as acquirer-simulator
    M->>P: POST /v1/payments/pay_B/cancel (AUTHORIZED, MANUAL)
    P->>P: TX: CANCELLED, saga VOID (cmd c5, rq pay_B:void:1), outbox VoidAuthorization + payment.cancelled
    P-->>M: 200 CANCELLED
    K->>A: VoidAuthorization c5
    A->>X: POST /void rq
    X--xA: 503
    A->>A: attempt UNKNOWN, outbox OperationOutcomeUnknown (VOID)
    K->>P: unknown
    P->>P: saga stays VOID, next_action_at = now + 2 s
    P->>P: scheduler: cmd c6, VoidAuthorization (same rq)
    K->>A: VoidAuthorization c6
    A->>X: POST /void rq (same request id, the acquirer dedupes)
    X-->>A: 200 VOIDED
    A->>A: outbox VoidSucceeded (causation c6)
    K->>P: VoidSucceeded, saga DONE
```

For an unknown void, the scheduler re-sends the **void** (same `acquirer_request_id`) instead of inquiring. A void is idempotent at the acquirer, and "make it so" is what we want either way.

> **As built (7d, §15.2 item 1):** steps 13–14 differ. authorization-service never POSTs a request id twice: for c6 it finds the UNKNOWN row and **inquires** (`GET /status`). The 503 left nothing at the bank, so once the request is older than `not-found-after` the answer is FAILED `not_processed`, and the saga's next try is `pay_B:void:2`, a fresh POST, which the bank voids. The E2E checks it with `tok_void_unavailable_once`: `void:1` POSTed once, `void:2` POSTed once.

---

## 7. Code structure

```
libs/paystream-inbox/                      Inbox.firstTime(group, eventId) (MANDATORY TX), InboxPurgeJob, canonical DDL
libs/paystream-event-contracts/            + 2 topics, 4 commands, 7 replies, 9 payment events (schemas + compat tests)

simulators/acquirer-simulator/             AcquirerController (/authorize /capture /void /status/{id}),
                                           Ledger (in-memory, dedupe by request id), TokenBehaviours, API-key filter

services/authorization-service/            (new, port 8083, management 8183)
  application/CommandHandler               dispatch by command type → AttemptService
  application/AttemptService               TX1 / HTTP / TX2 (§4.2), duplicate handling (§2.5)
  acquirer/AcquirerClient                  RestClient, timeouts, outcome classification (the §2.5 table, one method)
  application/events/Replies               attempt → reply envelope
  infrastructure/CommandConsumerConfig     group authorization-service, error policy §2.9

services/payment-service/
  application/ConfirmPayment, CapturePayment, (cancel extended)
  saga/PaymentSaga                         pure decision function: (payment, saga, reply) → transitions + next command
  saga/SagaRepository, SagaInstance
  saga/ReplyConsumer                       inbox → correlation check → PaymentSaga → persist (one TX)
  saga/SagaScheduler                       due sagas: next inquiry / void retry / overdue / STUCK
  application/events/Commands              saga decisions → command envelopes
  ExpirySweeper                            + AUTHORIZED past expires_at → EXPIRED + void
```

`PaymentSaga` is a **pure function** with no Spring and no database: given the current payment, saga and an incoming reply or timer, it returns what to change and what to send. Almost every rule in §2 becomes a plain unit test. The consumer and the scheduler only load, call it, and save.

---

## 8. Test plan

| Layer | Test | Proves |
|---|---|---|
| unit | `PaymentSaga` table test: every (step, reply type, current/stale) combination → expected transition or "ignore" | §2.2, §2.8 |
| unit | `AcquirerClient` classification: connect refused / connect timeout → FAILED; read timeout / reset / 5xx / bad JSON → UNKNOWN; 4xx → FAILED; 200 DECLINED → DECLINED | §2.5 |
| unit | NOT_FOUND younger than `not-found-after` → still unknown; older → not processed | §2.5 |
| unit | inquiry backoff schedule ends in STUCK; void backoff never ends | §2.10 |
| contracts | every new type has a schema, round-trips, and passes the compatibility check | §5.3 |
| IT (inbox) | same event twice → second skipped; concurrent duplicates → one wins; outside TX → refused; purge | P7-4 |
| IT (simulator) | dedupe by request id; inquiry finds the authorization; `timeout_then_success` approves before answering | §3 |
| IT (authorization-service, MySQL + Kafka + simulator) | each command → one attempt + one reply; redelivered command → no second POST (the simulator counts calls); crash after TX1 → inquiry, not POST | §2.5, §4.2 |
| IT (payment-service, MySQL + Kafka, replies produced by the test) | confirm → command in outbox; approved → capture command; **duplicate reply** → one transition; **stale reply** (old `causation_id`) → ignored; **out-of-order** (capture reply before authorize reply) → ignored, then correct; late approval on DECLINED → void | exit criterion |
| IT (payment-service) | concurrent cancel and approval reply on one payment: one wins, the other retries/409, final state consistent, at most one void | races |
| IT | scheduler on two instances: each due saga acted on once | SKIP LOCKED |
| E2E `phase-07.sh` | success (auto), manual capture, decline, timeout → UNKNOWN → inquiry → CAPTURED, not processed → DECLINED, cancel after auth → void seen at the simulator, kill -9 authorization-service mid-flight → payment still completes, confirm past `expires_at` → 422 | **exit criteria** |
| E2E | Phase 2–6 scripts still pass | no regressions |
| mutation | e.g. treat read timeout as FAILED; drop the causation check; re-POST on PENDING; scheduler resends AUTHORIZE; auto-capture failure left AUTHORIZED; void gives up | tests bite |

---

## 9. Failure scenarios

| # | Scenario | Expected | Covered by |
|---|---|---|---|
| F7-a | Acquirer read timeout, it had approved | UNKNOWN → inquiry → AUTHORIZED → captured; **one** hold | E2E, IT |
| F7-b | Acquirer read timeout, it never got the request | UNKNOWN → NOT_FOUND after 60 s → DECLINED (`acquirer_not_processed`) | E2E |
| F7-c | Acquirer down (connect refused) | FAILED at once, merchant may retry with a new payment | IT |
| F7-d | authorization-service killed between TX1 and TX2 | redelivery finds PENDING → inquiry → correct outcome, no second POST | IT, E2E |
| F7-e | authorization-service down for minutes | commands wait in Kafka; sagas **overdue** (alert); all complete after restart, no duplicate commands | E2E |
| F7-f | Duplicate reply | inbox skips it | IT |
| F7-g | Stale reply (old inquiry) | causation check ignores it | IT |
| F7-h | Merchant cancels while the approval is being processed | **As built (7d):** can't happen, the semantic lock answers 409 while AUTHORIZATION_PENDING. The real race is cancel vs capture on an AUTHORIZED payment: the payment row is locked first (`FOR UPDATE`), one wins, the other gets 409, exactly one command follows (§15.2 item 2) | IT (`AuthorizedLifecycleIT`) |
| F7-i | Void times out / acquirer down | payment stays CANCELLED, void retried forever, alert after 4; a void that definitely failed is retried as `void:n+1` (§15.2 item 1) | unit, E2E |
| F7-j | Inquiry budget spent (acquirer down for > 5 min) | `OUTCOME_UNKNOWN` + saga STUCK + alert; runbook; Phase 9 resolves | IT |
| F7-k | Reply undecodable / handler bug | DLT, saga overdue alert, runbook | IT |
| F7-l | MySQL down in payment-service | API 5xx; reply consumer retries unbounded; nothing lost | IT |
| F7-m | Late approval for a DECLINED payment | discrepancy metric + void; payment stays DECLINED | IT |

---

## 10. Learning topics (→ [`docs/learning/phase-07-concepts.md`](../learning/phase-07-concepts.md), written with 7d)

Saga, and orchestration vs choreography · compensation vs retry, and the pivot transaction · unknown outcomes ("timeout ≠ failure") · connect vs read timeout · idempotency keys *towards* third parties · status inquiry · correlation id vs idempotency key · inbox and effectively-once · stale and out-of-order messages · why timed resends are wrong on a durable log · semantic locks (`AUTHORIZATION_PENDING` blocks cancel) · deadlines as data (`next_action_at`) · testing a state machine as a pure function.

---

## 11. Decisions (approved)

| # | Decision | Recommendation |
|---|---|---|
| **P7-1** | No workflow engine: the saga is a pure decision function + `saga_instances`. Scope: authorize, auto/manual capture, void, inquiry; ledger step in Phase 8, refunds in Phase 9, recon resolution in Phase 9 | **Yes** (§1.2, §3) |
| **P7-2** | `command_id` = command's `event_id`, new per send, echoed as reply `causation_id`. `acquirer_request_id` = `<payment>:<operation>:<n>`, stable across resends and inquiries (blueprint fix) | **Yes** (§2.3) |
| **P7-3** | No timed command resends. Deadlines flag **overdue**; the scheduler sends only delayed decisions (inquiries, void retries) (blueprint fix) | **Yes** (§2.4) |
| **P7-4** | Inbox library built now, first user: payment-service replies, *plus* the correlation check. authorization-service uses its natural key, no inbox | **Yes** (§2.8) |
| **P7-5** | Outcome classification at the acquirer boundary (connect failure / 4xx → FAILED; read timeout / 5xx → UNKNOWN; never re-POST after UNKNOWN; NOT_FOUND trusted only after 60 s) | **Yes** (§2.5) |
| **P7-6** | Cancel/expiry/late approval after authorization → final status now, **void retried until it succeeds** (no `VOID_PENDING` status) | **Yes** (§2.6) |
| **P7-7** | Failed capture: MANUAL → back to AUTHORIZED; AUTOMATIC → CANCELLED + void (resolves the blueprint contradiction). One `payment.*` event per status transition (9 new types) | **Yes** (§2.7, §5.3) |
| **P7-8** | Consumer failures: transient DB errors retried unbounded, everything else → DLT (same allow-list as 6c) | **Yes** (§2.9) |
| **P7-9** | Phase 7 resilience = timeouts only (connect 500 ms, read 2 s); Resilience4j in Phase 11 | **Yes** (§3) |
| **P7-10** | acquirer-simulator: Spring Boot app, in-memory, token-driven behaviours, API-key auth; persistence + settlement files in Phase 9 | **Yes** (§3) |
| **P7-11** | `expires_at` = deadline of the current waiting state (CREATED 30 min, AUTHORIZED 7 days); one sweeper | **Yes** (§2.10) |
| **P7-12** | One capture per payment, amount ≤ authorized (partial allowed, multi-capture not) | **Yes** (§5.1) |
| **P7-13** | `confirm` is never synchronous with the bank: always 202 (ADR-008, no "wait 1.5 s" hybrid yet) | **Yes** (§5.1) |
| **P7-14** | PR split 7a contracts + inbox + simulator · 7b authorization-service · 7c orchestrator core (confirm, authorize, auto-capture, unknown → inquiry) · 7d manual capture, cancel → void, expiry, late approvals, chaos E2E, learning doc | **Yes** |

### Simulator tokens (deterministic behaviour, blueprint §2.5 assumption 2)

| Token | Authorize | Capture / void |
|---|---|---|
| `tok_visa`, `tok_mastercard`, `tok_success` | APPROVED (brand from the token, last4 `4242`/`4444`) | succeed |
| `tok_decline_insufficient_funds`, `tok_decline_do_not_honor` | DECLINED with that code | — |
| `tok_timeout_then_success` | **approves**, answers after 5 s | succeed |
| `tok_timeout_not_processed` | answers after 5 s, **records nothing** | — |
| `tok_error_after_processing` | approves, answers `500` | succeed |
| `tok_capture_declined` | APPROVED | capture DECLINED (`authorization_expired`) |
| `tok_capture_timeout` | APPROVED | capture **succeeds**, answers after 5 s |
| `tok_void_unavailable_once` | APPROVED | first void `503`, then succeeds |

Latency for every other call is configurable, 100–800 ms by default (blueprint NFR assumption). The E2E uses 20–50 ms to stay fast.

**No benchmark claims.** The blueprint's "p95 < 3 s confirm → terminal" is a target. Phase 7 reports what its E2E observes as functional timings only. Phase 15 measures it.

---

## 12. Implementation notes (PR 7a: contracts, inbox library, acquirer-simulator)

### 12.1 What was built

| Part | Where | Notes |
|---|---|---|
| 2 topics | `Topics.AUTHORIZATION_COMMANDS` (12 p, 3 d), `AUTHORIZATION_REPLIES` (12 p, 7 d) | Pinned by `TopicsTest`, which also checks both have the same partition count as payment events. Nobody provisions them yet: authorization-service (7b) and payment-service (7c) will |
| 4 commands, 7 replies | `com.paystream.events.authorization` | One record + r1 schema + samples + lock lines each. `PaymentMethod` and `Card` are nested records |
| 9 payment events | `com.paystream.events.payment` | `payment.authorization_pending` … `payment.capture_failed`, v1 each |
| r2 of `payment.cancelled`, `payment.expired` | `schemas/…/v1/r2.json` + samples | Optional `previous_status`, left out of the JSON when null; `cancellation_reason` gains `capture_failed`. payment-service writes `previous_status` from now on (today always `CREATED`) |
| `acquirer_request_id` | `AcquirerRequestIds` | `<payment_id>:<operation>:<attempt>`. Each record checks that the id belongs to its payment and its operation. A newer operation that this build doesn't know (`refund`) is accepted when reading |
| Inbox | `libs/paystream-inbox` | `Inbox.firstTime(group, eventId)`: INSERT into `processed_events`, duplicate key → `false`. Refused outside a transaction. `InboxPurgeJob` (14 d by default; 7 d or less is refused at startup). Canonical DDL `paystream-inbox/mysql/inbox.sql` |
| Acquirer simulator | `simulators/acquirer-simulator` (port 8090) | `/authorize`, `/capture`, `/void`, `GET /status/{id}`; `/_sim/calls/{id}` and `/_sim/reset` for tests. Uses no Paystream library on purpose: it stands for an external bank |

### 12.2 Changes from the design (and why)

1. **Wire names are lower case.** The design's PascalCase names would have failed the released envelope schema's `event_type` pattern (§5.3 note). Loosening that pattern needs a new envelope revision, and every consumer validating against r1 would reject the new messages. Lower-case names cost nothing. Lesson: check new names against the contracts already released, not just the blueprint.
2. **`payment_id` in every command and reply.** Every payload names its aggregate (`aggregateId()`). The design table left it implicit.
3. **No `merchant_id`/`livemode` in `AuthorizePayment`.** The envelope already carries both and validates them. Two copies could disagree.
4. **`currency` added to `authorization.approved` and `authorization.capture_succeeded`.** An amount without its currency is a classic bug. The saga can now check both against the payment.
5. **The payment token on the commands topic is a recorded exception.** authorization-service has no access to payment_db, so the token has to travel. `NoPersonalDataTest` now checks nested fields, and it allows exactly `payment_method.token` and `acquirer_reference`, with reasons. A separate test fails if a type that carries a token is placed on any topic other than the commands topic. `PaymentMethod.toString()` hides the token. Only simulated tokens exist: 13+ digits in a row are refused (the same rule as the API).
6. **The simulator is strict about money:** `12.5` or `"1000"` as an amount is a 400. Jackson's default would have truncated 12.5 to 12; a test caught it.

### 12.3 Evidence

- Contracts module: **377 tests**, 0 failures (compatibility of every released sample, r1 → r2 evolution check, round trips of all 26 types, schema ↔ record agreement, lock).
- Inbox: **14 tests** (11 ITs on MySQL 8.4: duplicate, other group, rollback leaves no record, transaction survives a duplicate, outside a TX refused, both concurrent-duplicate races, purge by age, purge in batches). Mutations: *no transaction check* → caught; *purge ignores age* → caught.
- Simulator: **24 tests** (15 ledger unit tests, 9 ITs over real HTTP with a 500 ms client read timeout: approve and repeat, decline, conflict, timeout-then-success found by inquiry, not-processed → 404, error-after-processing, capture/void, strict amounts, 10 concurrent duplicates → one authorization).
- payment-service: `PaymentEventsIT` asserts `previous_status = CREATED` on cancel and expiry.
- Simulator jar started with `--spring.profiles.active=local`: authorize → APPROVED; `GET /status/{id}` returns the identical record; no key → 401.

### 12.4 Known limitations (by design, for later PRs)

- Nothing produces or consumes the new topics yet (7b, 7c). The contracts come first so that both sides build against one reviewed definition.
- The simulator keeps everything in memory, without bounds or persistence (Phase 9 adds settlement files).
- Nested objects (`payment_method`, `card`) can't gain fields in a revision: the evolution checker compares them as a whole, so any change shows up as "definition changed". This is stricter than necessary, and safe.

---

## 13. Implementation notes (PR 7b: authorization-service)

### 13.1 What was built

| Part | Where | Notes |
|---|---|---|
| Service | `services/authorization-service` (8083, management 8183) | Consumes `paystream.authorization.commands.v1` as group `authorization-service`. Replies through the outbox to `paystream.authorization.replies.v1`. No REST API of its own |
| Attempts table | `V1__authorization_attempts.sql`, `V2__outbox.sql` (canonical copy) | One row per money operation. UNIQUE `acquirer_request_id` is the idempotency guarantee (P7-4: no inbox here) |
| Outcome classifier | `acquirer/OutcomeClassifier` | §2.5 as a pure function: never connected → FAILED `acquirer_unreachable`; 4xx on a POST → FAILED `acquirer_rejected_request`; read timeout / reset / 5xx / unreadable 200 → UNKNOWN. An inquiry's own failures are always UNKNOWN |
| Acquirer client | `acquirer/AcquirerClient` | JDK `HttpClient`, connect 500 ms, read 2 s (P7-9). Metrics `paystream.acquirer.latency` (histogram) and `paystream.acquirer.calls{operation,outcome}`. The token is sent and never logged |
| Command handling | `application/AttemptService` | **TX1** insert PENDING → POST (no transaction open) → **TX2** record outcome + outbox reply. A row that already exists is never POSTed again: final → re-reply from the row; PENDING/UNKNOWN → `GET /status` |
| NOT_FOUND age rule | `AttemptService.resolveNotFound` | NOT_FOUND on a request younger than `not-found-after` (60 s) → UNKNOWN `not_found_yet`; older → FAILED `not_processed`. Age comes from MySQL's clock (`first_sent_at` vs `NOW(6)`) |
| Consumer failures | `infrastructure/KafkaConfig` | P7-8: transient DB errors retry forever (200 ms → 5 s); anything else (undecodable, unknown type, reused request id) → DLT `paystream.authorization.commands.v1.authorization-service.dlt`, same partition, counter `paystream.consumer.dlt` |
| Contracts r2 | `authorization.operation_outcome_unknown` r2 | `reason` gains `not_found_yet` and `acquirer_unreachable`, both used only for inquiries |

### 13.2 Changes from the design (and why)

1. **Two new UNKNOWN reasons (contract r2).** The design had no words for "the bank says NOT_FOUND, but it is too early to believe it" or "the inquiry could not reach the bank". Reusing `timeout` would have hidden what happened. These are compatible additions: new r2 + sample + lock lines, r1 untouched.
2. **`currency` is nullable.** A void command carries no currency, and making one up would be a lie in the data. A CHECK enforces "VOID ⇔ no amount and no currency".
3. **`result_amount` and `resolved_via` added.** A re-reply must be built from the row alone: the approved/captured amount and REQUEST/INQUIRY have to be stored. Without them a redelivered command could not be answered without calling the bank.
4. **`first_sent_at` is NOT NULL.** It is set in TX1, just before the POST, so every row has one, and the age rule never sees a NULL.
5. **A declined void has no reply type.** The simulator declines a void of a captured authorization (`already_captured`). There is no `VoidDeclined` event, so it is replied as `authorization.operation_failed(acquirer_rejected_request)`, and the row keeps the real code. **7d must alert on it and not retry**: this only happens if the saga sent a void it should not have.
6. **An inquiry with no row means "never sent".** TX1 always commits before the POST, so no row ⇒ no POST ⇒ `operation_failed(not_processed)`, without calling the bank.
7. **A final status is never overwritten.** TX2 locks the row (`FOR UPDATE`) and only records an outcome over PENDING/UNKNOWN. If two instances race during a rebalance, the second replies with what the first recorded.
8. **`max.poll.records` = 10.** A command can take up to ~2.5 s (connect + read). 500 records per poll could exceed `max.poll.interval.ms` and trigger a rebalance storm.

**Note for 7c:** during a rebalance one command can produce two replies (an UNKNOWN from the instance that timed out, and the final answer from the one that inquired), both with the same `causation_id`, in either order. The saga must accept the final one whichever comes first, and ignore an UNKNOWN that arrives after a final one (§2.8).

### 13.3 Evidence

- Contracts module: **381 tests** (377 + the r2 sample and evolution checks).
- authorization-service: **40 tests**, 0 failures.
  - 28 unit: `OutcomeClassifierTest` (19, the §2.5 table row by row), `AcquirerClientTest` (5, against a real local HTTP server: closed port, slow answer, dropped connection, 500/400/bad JSON/404 NOT_FOUND), `ErrorHandlerTest` (2: rejected → DLT on the same partition; lock timeout / no connection retried 20 times, never dead-lettered), `OutboxConventionsTest` (2).
  - 12 ITs (`AuthorizationFlowIT`, MySQL 8.4 + Kafka + the simulator jar as a separate process): approve with envelope echo, decline, redelivered command (1 POST), timeout → UNKNOWN → inquiry approves, not-processed only after 3 s, 5xx → UNKNOWN → inquiry, crash between TX1 and TX2 → inquiry (1 POST), capture then void declined, void then capture declined, inquiry for an id never sent, poison message → DLT and the partition moves on, reused request id with another amount → DLT.
- Mutations: *read timeout treated as FAILED* → caught by 2 tests; *re-POST when a PENDING row exists* → caught by the crash IT (2 POSTs at the bank).

### 13.4 Known limitations (by design, for later PRs)

- Nobody sends commands yet: payment-service's saga is 7c. The ITs play payment-service.
- No startup scan of PENDING rows. A PENDING row is only resolved when its command is redelivered or the saga inquires (7c's deadlines). Phase 9's reconciliation is the backstop.
- A transient DB error retries forever and blocks its partition (P7-8, same as Phase 6c). Visible through consumer lag; alerting is Phase 10.
- Not smoke-run against `make up` in this PR; the ITs run the same jar wiring against real MySQL, Kafka and the simulator.

## 14. Implementation notes (PR 7c: saga orchestrator in payment-service)

### 14.1 What was built

| Part | Where | Notes |
|---|---|---|
| Schema | `V5__saga.sql`, `V6__inbox.sql` (canonical copy) | `saga_instances` (§4.1, as built) and `payments.authorization_code` |
| Confirm API | `PaymentController`, `PaymentService.confirm` | `POST /v1/payments/{id}/confirm` and `"confirm": true` on create → **202** `AUTHORIZATION_PENDING`. In one transaction: status change, `payment.authorization_pending` and the `authorization.authorize` command in the outbox, saga row. Past `expires_at` → 422 `PAYMENT_EXPIRED` |
| Decision logic | `saga/PaymentSaga` | A **pure function**: (payment, saga, reply or alarm) → `Decision(APPLIED/STALE, payment changes, next command)`. No I/O, so every §2.8 case is a unit test |
| Transaction shell | `saga/SagaService` | One transaction per reply or alarm: inbox (`processed_events`) → lock payment, then saga → decide → apply changes (one outbox event each, own `aggregate_version`) → save saga → command to the outbox |
| Reply consumer | `saga/ReplyListener`, `SagaConfig` | Group `payment-service-saga` on `paystream.authorization.replies.v1`. P7-8: transient DB errors retry forever (200 ms → 5 s), anything else → DLT `paystream.authorization.replies.v1.payment-service-saga.dlt` (12 partitions, 30 d) |
| Scheduler | `saga/SagaScheduler` | Every 1 s claims due sagas one per transaction (`next_action = 'SEND' AND next_action_at <= now … FOR UPDATE SKIP LOCKED`), so several instances share the work. Only sends inquiries and void retries; a command waiting for its reply is **never** re-sent (P7-3) |
| Steps in 7c | | AUTHORIZE → (AUTOMATIC) CAPTURE → DONE; MANUAL stops in WAITING. UNKNOWN → INQUIRE (inquiries after `2s, 10s, 60s, 5m`, then STUCK `inquiry_budget_spent`). Failed auto-capture → CANCELLED (`capture_failed`) + VOID, retried with the last backoff forever (P7-6, P7-7) |
| Metrics | | `paystream.saga.transitions{from,to,reply}`, `paystream.saga.commands{type}`, `paystream.saga.replies.duplicate`, `.stale`, `paystream.saga.scheduler.failures`, gauges `paystream.saga.overdue`, `paystream.saga.stuck`; `paystream.payments.transitions{to}` |
| E2E | `scripts/e2e/phase-07.sh` (`make e2e`) | Starts its own simulator, authorization-service and payment-service with short timings; 26 checks (§14.3) |

### 14.2 Changes from the design (and why)

1. **`next_action` (SEND / AWAIT) added.** In step INQUIRE one `next_action_at` had two meanings: "send the next inquiry then" and "its reply is due then". The scheduler must act on the first and only *count* the second (P7-3). A column says which, so the claim query never touches a command that is waiting for its reply. `idx_saga_due` includes it.
2. **`capture_amount` added.** `payment.capture_unknown` and the capture inquiry need the amount in flight; without it the saga would re-derive it from the payment, which a partial capture would make wrong.
3. **On UNKNOWN the command id is kept until the inquiry is sent.** During a rebalance the final answer to the original command can arrive *after* an UNKNOWN for it (§13.2 note). Until the inquiry goes out, that late final answer is accepted; after that, only the inquiry's reply counts. STUCK also keeps the last command, so a late answer still resolves a stuck saga.
4. **`operation_failed` while OUTCOME_UNKNOWN → DECLINED.** The state machine (Phase 3) allows only DECLINED from OUTCOME_UNKNOWN. `not_processed` becomes `failure_code = acquirer_not_processed`; other codes keep their wire name (`acquirer_unreachable`, `acquirer_rejected_request`).
5. **The VOID step is in 7c, not 7d.** A failed automatic capture (P7-7) is a 7c flow, and its compensation is the void. 7d reuses the step for merchant cancel of an AUTHORIZED payment. A declined void (`acquirer_rejected_request`) → STUCK `void_rejected` (§13.2 item 5): it means we sent a void we should not have.
6. **`inquiry_operation` is AUTHORIZE or CAPTURE.** A void is retried with the same request id (idempotent at the bank), never inquired.
7. **Poison saga in the scheduler.** A saga that throws while being acted on is pushed back 1 minute and counted (`paystream.saga.scheduler.failures`), so one broken row cannot block the others.
8. **`capture_failed` is a system-only cancellation reason.** `CancellationReason.fromApiValue` rejects it, so a merchant cannot set it.
9. **Confirm returns `Location`** on create-and-confirm, like a plain create.

### 14.3 Evidence

- payment-service: **248 unit tests + 80 ITs**, 0 failures. New:
  - `PaymentSagaTest` (27): every reply × step, duplicate and out-of-order replies, the rebalance race (final after UNKNOWN, UNKNOWN after final), inquiry budget → STUCK, void retry, wrong causation → stale.
  - `PaymentTest` (+7), `InboxMigrationTest` (V6 = library DDL byte for byte).
  - `ConfirmIT` (9): 202 both ways with the command in the same transaction, idempotent replay sends nothing twice, confirm twice → 409, past `expires_at` → 422 before the sweeper ran, CANCELLED can't be confirmed, AUTHORIZATION_PENDING can't be cancelled, another merchant's payment → 404, no Idempotency-Key → 400.
  - `SagaFlowIT` (6, real Kafka): approve → capture → CAPTURED, duplicate reply applied once, a reply to no current command ignored while the flow continues, UNKNOWN → inquiry finds the approval, failed auto-capture → CANCELLED + void, undecodable reply → DLT and the next reply still applies.
  - `SagaSchedulerIT` (3): parallel schedulers act on each due saga exactly once, an overdue command is counted but never re-sent, a broken saga is pushed back while the others run.
- Mutations, each caught: *ignore the causation check* (4 unit tests), *scheduler also claims AWAIT and re-sends authorize* (2 ITs), *failed auto-capture leaves the payment AUTHORIZED* (5 unit tests).
- **E2E** `scripts/e2e/phase-07.sh` against `make up-lite` + merchant-service + gateway: **26 checks passed** (success with one authorize and one capture at the bank; decline; timeout → OUTCOME_UNKNOWN → CAPTURED without a second authorize; never processed → DECLINED `acquirer_not_processed`; separate confirm; MANUAL stays AUTHORIZED; 422 after `expires_at`; capture declined → CANCELLED + one void; nothing stuck; outbox drained). Negative control: the same script with the reply consumer off fails 13 checks. Timings it prints are one laptop run, not a benchmark.
- Blueprint §19.2 exit criteria covered so far: success, decline, timeout → UNKNOWN → inquiry resolves (E2E); duplicate and out-of-order replies (unit + IT).

### 14.4 Known limitations (by design, for 7d or later)

- No merchant capture API, no cancel → void of an AUTHORIZED payment, no expiry of AUTHORIZED payments (7d).
- A late *approval* on a payment that is already DECLINED/CANCELLED is ignored as stale. 7d records the discrepancy and voids it (§2.8).
- Overdue replies are only a gauge (`paystream.saga.overdue`); alerting is Phase 10. A command lost after commit is impossible (outbox), but a stuck authorization-service partition shows up only there.
- STUCK needs a human; there is no admin endpoint yet (Phase 9 reconciliation / Phase 15 ops).
- Commands sent by the scheduler (inquiries, void retries) have no `correlation_id`: there is no request to correlate with. Their `causation_id` still points at the reply that caused them.
- Chaos E2E (kill a service mid-saga, Kafka down) is 7d.

## 15. Implementation notes (PR 7d: the rest of the payment's life, chaos)

### 15.1 What was built

| Part | Where | Notes |
|---|---|---|
| Manual capture | `POST /v1/payments/{id}/capture` `{ "amount"?: n }` → `PaymentService.capture` → `SagaService.capture` | MANUAL only (409 `CAPTURE_NOT_ALLOWED`, a new error code), `AUTHORIZED` (409), before `expires_at` (422 `PAYMENT_EXPIRED`), `0 < amount ≤ amount_authorized` (422 `AMOUNT_EXCEEDS_CAPTURABLE`); amount omitted = all. 202 `CAPTURE_PENDING`; the transition's actor is the merchant's API key. After a failed capture the next one is `capture:n+1` (P7-7, P7-12) |
| Cancel → void | `Payment.cancel` (now also from `AUTHORIZED`) → `SagaService.releaseHold` | `CANCELLED` and the void command in the cancel's transaction (P7-6). From `CREATED` nothing changes |
| Expiry → void | `ExpirySweeper` claims `CREATED` and `AUTHORIZED` past `expires_at`, one status per query | `EXPIRED` (`previous_status AUTHORIZED`) + void, same transaction (P7-11) |
| Late successes | `PaymentSaga.lateSuccess`, checked before the correlation check | Approval for a `DECLINED`/`FAILED` payment → `paystream.saga.discrepancy{kind=late_authorization}` + void (F7-m). Capture success for a payment that isn't capturing → `{kind=late_capture}` + error log, no action (money moved; refunds are Phase 9) |
| Void retry rule | `PaymentSaga.afterVoid`, `SagaInstance.retryAs` | Unknown → same request id again (authorization-service inquires). Failed (unreachable, not processed) → `void:n+1`. Rejected → STUCK `void_rejected` |
| Row lock for merchant writes | `PaymentRepository.findByIdForUpdate`, `PaymentService.loadForUpdate` | confirm, capture and cancel lock the payment first; lock failures (deadlock, lock timeout) are retried like optimistic conflicts |
| Metric | `paystream.payment.confirm_to_terminal{outcome}` (histogram) | §2.11: confirm → AUTHORIZED/DECLINED/FAILED. Reported, not alerted; functional timing, not a benchmark |
| E2E | `scripts/e2e/phase-07.sh` | 46 checks (7c's 26 + 7d's 20), incl. chaos (§15.3) |
| Learning doc | `docs/learning/phase-07-concepts.md` | 11 lessons + self-check questions (§10) |

### 15.2 Changes from the design (and why)

1. **A void that definitely failed is retried with a new request id (`void:n+1`). Found while writing the 7d E2E; it was a 7c bug.**
   - *The bug:* authorization-service POSTs each request id at most once (7b, its core safety rule). A void that failed for sure (connect refused, or `not_processed` after a 503) has a **final FAILED** row. The 7c saga re-sent `void:1`, and every retry got the same FAILED re-reply without reaching the bank. The hold was **never released**, even after the bank came back. That breaks P7-6.
   - *The fix:* unknown outcome → the same id (it may have landed; authorization-service inquires). Definite failure → `void:n+1`, a fresh POST.
   - *Why it is safe:* voiding is idempotent **per authorization** at the acquirer (the simulator returns VOIDED again). A bank that refuses a second void answers `acquirer_rejected_request`, which makes the saga STUCK `void_rejected` for a person.
   - *Why not change authorization-service:* "one POST per request id" is what makes it safe for authorize and capture. Carving out a void exception would weaken it; the saga already owns "what to try next", as with `capture:n+1`.
2. **Merchant writes lock the payment row (`SELECT … FOR UPDATE`). Found by the 7d race IT; it existed since Phase 3.** Two concurrent writes to one payment (cancel + capture, or two cancels with different idempotency keys) deadlocked. Hibernate flushes the history INSERT first, whose foreign key takes a *shared* lock on the payment, and then both transactions try to UPDATE it. MySQL killed one, and the API answered **500**. With the lock, the second request waits and gets an honest 409. The race test also asserts that no optimistic conflict had to be retried, so it fails if the lock is removed (mutation checked).
3. **F7-h as designed can't happen.** Cancel is 409 while `AUTHORIZATION_PENDING` (semantic lock, §5.1), so "cancel wins, then a late approval" is unreachable through the API. The real race is cancel vs capture, tested instead.
4. **F7-m is defence in depth in Phase 7.** With 7b's "a final row is never overwritten" and the correlation check, no normal flow produces an approval for a DECLINED payment. The handler exists for sources that don't exist yet (Phase 9 reconciliation, an operator replaying a reply) and is tested with synthetic replies. A **late capture** is not voided (impossible after capture). It is counted and logged for a person.
5. **`CAPTURE_NOT_ALLOWED` is checked before the status.** An AUTOMATIC payment is never AUTHORIZED when a merchant could call capture (it moves to CAPTURE_PENDING in the same transaction), so a status check first would always answer the less useful `INVALID_STATE_TRANSITION`.
6. **The sweeper claims one status per query** (`CREATED`, then `AUTHORIZED`) instead of `status IN (…)`, so `idx_pay_status_expires` gives the order without a filesort.
7. **A late capture needs a payment that was authorized.** The first cut of the LATE_CAPTURE rule ("a capture success for a payment that isn't capturing") also matched the out-of-order case F7-g: a capture success arriving while the payment is still `AUTHORIZATION_PENDING`. That would have counted a discrepancy for a reply the saga never asked for. The full build caught it (7c's `SagaFlowIT`). Now LATE_CAPTURE also requires `amount_authorized > 0` and a `<payment>:capture:n` request id; anything else falls through to the correlation check and is stale.

### 15.3 Evidence

- payment-service: **266 unit tests + 87 ITs**, 0 failures. New in 7d:
  - `PaymentSagaTest` 41 (+14): merchant capture (capture:1, capture:2 after a failure, not while busy), release hold (cancel, expiry, not while busy), late successes (approval on DECLINED → void, a second one while voiding is stale, CANCELLED is stale, late capture → no command, a capture success before any authorization is stale, current capture is no discrepancy), void retry rule (unknown → same id forever; failed → void:n+1; a duplicate of the failed reply is stale).
  - `PaymentTest` 16 (+4): capture rules in order, cancel/expire return "hold to release", in-flight payments can't be cancelled or expired.
  - `AuthorizedLifecycleIT` 7: partial manual capture end to end (actor API_KEY), capture without an amount + idempotent replay (one command), capture rules over HTTP (409/422/400/404, expired before the sweeper ran), cancel → void → saga completed, expiry → EXPIRED + void with `previous_status AUTHORIZED`, late approval on DECLINED → discrepancy + void and the inbox drops its duplicate, cancel vs capture race × 10 rounds.
- Mutations, each caught: *failed void re-sent with the same id* (2 unit tests), *no row lock* (race IT: conflicts had to be retried; before the retry fix, a 500).
- Full build `./mvnw clean verify`: **1037 tests, 0 failures** (7c: 1012). The first run caught item 7 of §15.2: 7c's `SagaFlowIT` out-of-order test did its job.
- **E2E** `scripts/e2e/phase-07.sh`, against `make up-lite` + merchant-service + gateway: **46 checks passed**. The 7d part:
  - partial manual capture (`capture:1` once);
  - `CAPTURE_NOT_ALLOWED`;
  - cancel → `void:1` once → saga COMPLETED;
  - `tok_void_unavailable_once` → `void:1` POSTed once, then `void:2` once → COMPLETED;
  - expiry → EXPIRED + `void:1`;
  - **chaos:**
    - authorization-service `kill -9`ed while the bank held a POST (TX1 committed, TX2 never ran);
    - 3 more payments confirmed while it was down;
    - after 7 s, `paystream_saga_overdue = 4`, and still exactly one authorize command per payment;
    - after a restart, all 4 were CAPTURED 39 s later (mostly Kafka's 45 s session timeout for the killed consumer);
    - the bank saw each authorize and each capture once;
    - the crashed POST was resolved `SUCCEEDED via INQUIRY`;
  - no saga of the run STUCK, no reply dead-lettered.
- E2E note: on a reused Compose volume, an earlier run's leftovers can end STUCK. Example: replies consumed after the in-memory simulator forgot its authorizations → capture declined → void declined → `void_rejected`. That is the correct, conservative outcome, so the script checks only its own payments.
- Blueprint §19.2 exit criteria: success, decline, timeout → UNKNOWN → inquiry resolves (E2E); duplicate and out-of-order replies (unit + IT). **All met.**

### 15.4 Known limitations (by design, for later phases)

- No admin endpoint for STUCK sagas or discrepancies: a person uses the runbook and SQL (ops tooling in Phase 15). Alert rules for `paystream.saga.overdue`, `.stuck`, `.discrepancy` and `paystream.consumer.dlt` are wired in Phase 18; Phase 7 only exposes the metrics.
- The simulator is in memory (P7-10): restarting it forgets every authorization. Persistence and settlement files come with reconciliation in Phase 9, which is also what finds holds that no message ever reported (a NOT_FOUND that was wrong, §2.5).
- `paystream.saga.overdue` is one gauge, not per step as §2.11 suggested. Splitting it is a one-line change when Phase 18 writes the alerts.
- One expiry batch is one transaction: if releasing one payment's hold threw (an AUTHORIZED payment without a saga, which only bad data can produce), its whole batch would roll back on every run. Not hardened, because no code path creates such a row.
- The chaos E2E kills authorization-service only. Killing payment-service mid-reply is covered by the outbox and inbox guarantees (Phase 6 E2E kills it after a commit; the inbox makes the reply handler idempotent) rather than by a Phase 7 script.
