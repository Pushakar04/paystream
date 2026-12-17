# Phase 9: Refunds & reconciliation

| | |
|---|---|
| **Status** | **Done**, tag `phase-09`. Design approved (P9-1..14, §11). 9a #31 (§12), 9b #32 (§13), 9c #33 (§14), 9d #34 (§15) merged; both exit criteria met |
| **Branch** | `phase/09-refunds-recon` |
| **Blueprint sections** | §2.1 FR-6 (refunds), FR-11 (reconciliation); §2.4 F5 (unknown outcomes); §7.2 (refund endpoints, admin reconciliation); §8.2 (`refunds`, `chk_pay_refunded`); §8.4 (`recon_db`); §9.1/§9.3 (refund events, `reconciliation.events`); §11.1 (refund state machine); §12.4 (timeout → reconciliation), §12.5 (partial refund); §19.2 row 9 |
| **Exit criteria (blueprint §19.2)** | **Concurrent partial refunds never exceed the captured amount.** **An UNKNOWN outcome is resolved automatically from the acquirer's file.** |
| **Planned PRs** | **9a** refund API, refund aggregate, reservation under the payment lock · **9b** refunds at the bank: contracts, authorization-service, simulator `/refund`, refund processor, ledger refund entries · **9c** simulator activity files + persistence, **reconciliation-service**: ingestion, projections, three-way match, discrepancies · **9d** UNKNOWN resolution from the file, E2E, learning doc (P9-14) |
| **Headline challenges** | (1) A real **settlement file lists money that settled, not authorizations**: it can't prove an authorization never happened (§2.8). (2) A refund is **not a second saga**: it is one acquirer operation and needs a small state machine, not a generalized `saga_instances` (§2.3). (3) An operation at 23:59:59 can land in **the next day's file**: "not in the file" means nothing until D+1 is in (§2.10). (4) The fee isn't returned, so a refund can drive the **merchant's balance negative** (§2.6). (5) The blueprint's `/admin/v1` API needs a platform-admin identity that **doesn't exist yet** (§2.12) |

---

## 1. Business problem

Two things can't be done on Paystream today.

**A merchant can't give money back.** Acme Shoes sold a ₹1,250 pair of shoes; the customer returns them.

```
t0  pay_A CAPTURED ₹1,250                Acme's balance ₹1,225 (after the 2 % fee)
t1  Acme: "refund ₹400" (one shoe was damaged)
t2  ??? there is no refund endpoint. Acme refunds by hand at its bank, outside Paystream:
    the payer's statement, our books and the acquirer's books now disagree forever
```

Refunds are also where money safety gets hard: two support agents clicking "refund ₹1,000" at the same moment on a ₹1,250 payment must not refund ₹2,000.

**Nobody checks our records against the bank's.** Phase 7 resolves an unknown outcome by asking the bank (inquiry). When the bank's status endpoint is down for longer than the inquiry budget (~5 min), the saga goes **STUCK** and stays stuck: a payment that may have been charged sits in `OUTCOME_UNKNOWN` until a person looks. Phase 8 books every capture, but if a capture event were lost, or the bank captured something we think failed, **nothing would notice**.

Every acquirer sends a **daily file** listing what it actually processed. Reconciliation compares three views of the same money and explains every difference:

```
                our payments  (payment-service: "pay_A captured ₹1,250, refunded ₹400")
                   ↕
                our books     (ledger: capture entry ₹1,250, refund entry ₹400)
                   ↕
                the bank      (file: pay_A:capture:1 ₹1,250 SETTLED, pay_A:refund:1 ₹400 SETTLED)
```

### 1.1 What Phase 9 delivers

| In | Out (later phase) |
|---|---|
| `POST /v1/payments/{id}/refunds` (full or partial, several per payment), `GET /v1/refunds/{id}` | Refunds of payments older than N days, refund reasons that drive rules (not needed yet) |
| Over-refund safety under concurrency (**exit criterion**), enforced by the domain, a row lock and a CHECK | |
| Refunds at the bank: send, unknown outcome, inquiry, STUCK | Refund webhooks (Phase 10 consumes `refund.*`) |
| Ledger refund entries (merchant payable ↓, acquirer receivable ↓) | Settlement entries (cash received from the acquirer, acquirer fees): §2.11 |
| Simulator: `/refund`, a **daily activity file**, persistence through that file | Real file transport (S3, SFTP): Phase 17 |
| **reconciliation-service**: file ingestion (once per file), three-way match, discrepancies, metrics | A discrepancy UI; an admin API with platform-admin auth (Phase 13) |
| **UNKNOWN resolved from the file** (**exit criterion**) for authorize, capture, void and refund | Merchant-visible "disputes"/chargebacks (not in the roadmap) |

---

## 2. System design

### 2.1 The picture

```mermaid
flowchart LR
    M[merchant] -->|"POST /v1/payments/pay_A/refunds"| GW[api-gateway]
    GW --> PS
    subgraph payment-service
        PS["RefundService<br/>reserve under payment lock"]
        RP["RefundProcessor<br/>send / await / inquire"]
        PDB[(payment_db<br/>payments, refunds)]
    end
    PS --> PDB
    RP --> PDB
    PDB -->|"outbox: authorization.refund_payment"| K[(Kafka)]
    K --> AZ["authorization-service<br/>POST /refund"]
    AZ <-->|"/refund, /status"| SIM["acquirer-simulator<br/>activity file per day"]
    AZ -->|"refund_succeeded / operation_failed / outcome_unknown"| K
    K --> RP
    PDB -->|"refund.succeeded"| K
    K --> L[ledger-service<br/>refund entry]
    SIM -->|"activity-YYYY-MM-DD.csv<br/>(shared directory)"| R
    subgraph reconciliation-service ["reconciliation-service (new, :8085)"]
        R["FileIngestor<br/>sha256 once"]
        MA["Matcher<br/>three-way"]
        RDB[(recon_db)]
    end
    K -->|"authorization replies,<br/>payment events, ledger events"| MA
    R --> RDB
    MA --> RDB
    MA -->|"reconciliation.outcome_resolved<br/>reconciliation.discrepancy_detected"| K
    K -->|"outcome_resolved"| RP
    K -->|"outcome_resolved"| SAGA["PaymentSaga (Phase 7)"]
```

Two halves, deliberately independent:

- **Refunds** extend what exists: payment-service owns the refund (same database as the payment it reduces), authorization-service talks to the bank, the ledger books it.
- **Reconciliation** is a new reader of everything plus the bank's file. Its only *write* to the rest of the system is an event: "the bank says this operation succeeded / didn't happen", which payment-service applies like an inquiry answer.

### 2.2 The refund aggregate and over-refund safety (exit criterion)

A payment can have several refunds. The rule is **Σ succeeded + Σ pending ≤ captured**: a refund that's still at the bank already "uses" its amount, otherwise two in-flight refunds could each see the full amount available.

```
t0  pay_A captured 125,000; refunded 0; pending 0
t1  agent 1: POST refunds 100,000 ┐ both arrive at once
t1  agent 2: POST refunds 100,000 ┘
t2  agent 1's transaction: SELECT … FOR UPDATE pay_A  → gets the lock
      available = 125,000 − 0 − 0 = 125,000 ≥ 100,000 → insert re_1 PENDING, pending = 100,000, commit
t3  agent 2's transaction: was waiting on the lock; now reads pending = 100,000
      available = 125,000 − 0 − 100,000 = 25,000 < 100,000 → 422 REFUND_EXCEEDS_AVAILABLE
```

Three layers, like the ledger's:

1. **Domain**: `Payment.reserveRefund(amount)` refuses more than `captured − refunded − pending`.
2. **Row lock**: refunds take `SELECT … FOR UPDATE` on the payment, the pattern 7d uses for capture vs cancel (it found that optimistic locking plus a second write deadlocked; phase-07 §14). Refunds of one payment queue behind each other; refunds of different payments don't interact.
3. **Database**: a new column `payments.amount_refund_pending` and `CHECK (amount_refunded + amount_refund_pending <= amount_captured)`. Even a bug that skipped the domain check can't commit an over-refund.

The blueprint's alternative is optimistic locking (`version`) with a retry. Same safety, but contention turns into retries in application code; the row lock makes the second request simply wait ~ms. **Recommendation: row lock** (P9-2).

When a refund ends:

| Outcome | `amount_refund_pending` | `amount_refunded` | payment status |
|---|---|---|---|
| SUCCEEDED | − amount | + amount | `PARTIALLY_REFUNDED`, or `REFUNDED` when refunded = captured |
| FAILED (bank said no, or never processed) | − amount | — | unchanged |

The payment status changes **only when money moved**. A pending refund doesn't make a payment "partially refunded".

### 2.3 Challenge: a refund is not a second saga

The blueprint says "saga_type REFUND" (phase-07 §4 left room for it). But look at what a refund needs:

- one operation at the bank (`refund`), no next step, no compensation (a refund is itself after the pivot: it can only be retried or resolved, never undone);
- the same unknown-outcome handling as any operation: await, inquire with backoff, STUCK.

`saga_instances` is shaped for the payment's multi-step flow (`capture_attempt`, `capture_amount`, `inquiry_operation`, `id = payment id` with a foreign key to `payments`). Generalizing it for a one-step process would weaken its constraints for no gain.

**Proposal (P9-3):** the `refunds` row carries its own processing state (`next_action`, `next_action_at`, `step_attempt`, `current_command_id`), driven by a **pure decision function** `RefundProcess` (the PaymentSaga pattern: `(refund, reply, now) → (change, command)`), and a `RefundScheduler` that claims due refunds with `FOR UPDATE SKIP LOCKED` (the SagaScheduler pattern). Replies arrive on the existing reply topic and listener; it dispatches on the reply's operation: `refund` → `RefundService`, everything else → `SagaService`. One inbox, one consumer group.

```
PENDING ──send──▶ AWAITING ──refund_succeeded──▶ SUCCEEDED
                     │ ──operation_failed──────▶ FAILED
                     └─unknown─▶ INQUIRING (2 s, 10 s, 60 s, 5 min) ──found──▶ SUCCEEDED | FAILED
                                    └─budget spent─▶ STUCK ──reconciliation (§2.9)──▶ SUCCEEDED | FAILED
```

Public API status stays simple: `pending | succeeded | failed`. AWAITING, INQUIRING and STUCK are all `pending` to the merchant: they can't act on the difference, and STUCK is our problem, not theirs.

### 2.4 Naming a refund at the bank

Phase 7's acquirer request id is `<payment_id>:<operation>:<attempt>`, and every reply and inquiry relies on its shape. A refund gets **`pay_A:refund:<n>`, where n is the refund's sequence number within its payment** (1st refund of pay_A = `pay_A:refund:1`), assigned under the payment lock (`payments.refund_count + 1`).

- It fits the released pattern `^([^:]+):([a-z]+):([1-9][0-9]{0,8})$`: no contract change to the id.
- It is stable for the refund's whole life: a resent command and every inquiry use it, so the bank can never refund twice (the P7-2 rule).
- A refund that FAILED is never retried with a new number: the merchant creates a **new refund** (new id, new n). That's also what Stripe-style APIs do, and it keeps "one refund = one bank operation".

### 2.5 Refunds at the bank (authorization-service, simulator)

authorization-service gains one operation, the same way it does capture: `authorization.refund_payment` command → attempt row (`operation = REFUND`) → `POST /refund {request_id, capture_request_id, amount, currency}` → reply. Failures and unknown outcomes reuse the generic replies (`operation_failed`, `operation_outcome_unknown`), whose `operation` enum grows by `refund` in a new schema revision (open enums, P5-3). Inquiry works unchanged: `/status/{request_id}`.

The simulator enforces its own rule: **Σ refunds ≤ captured per capture**. If our reservation ever failed, the bank would still refuse (`refund_exceeds_captured`): defence in depth, and a test of it. New token behaviours, keyed by the *payment's* token (as capture's are): `tok_refund_declined`, `tok_refund_timeout` (processed, 504: inquiry finds it).

### 2.6 Ledger: a refund entry, and the fee

```
Refund re_1 of pay_A, ₹400:
  merchant_payable:mer_A:INR:test     DEBIT   400.00   we owe Acme ₹400 less
  acquirer_receivable:INR:test        CREDIT  400.00   the bank owes us ₹400 less (it paid the payer back)
```

Idempotency key `payment_refund:<re_id>`; source event `refund.succeeded`, on the payment topic keyed by the payment, so the ledger sees it **after** the capture (same partition, blocking retries, phase-08 §2.12).

**The fee is not returned** (blueprint §8.3; most PSPs keep it). On a full refund Acme loses the ₹25 fee. Consequence: if Acme had already been paid out, or refunds more than it has earned since, **its payable goes negative**: Acme owes Paystream. The ledger must allow that (the refund already happened at the bank; refusing to book it would just hide money). `GET /v1/balances` will then show a negative amount, which is the truth. Refusing refunds when the balance is too low is a risk-policy decision for a later phase, not a bookkeeping rule. (P9-6)

### 2.7 Simulator: one activity file per day, which is also its memory

The simulator is in memory (P7-10): a restart forgets every authorization, and Phase 7 deferred persistence to "with the settlement files". One mechanism does both:

- every operation the simulator **records** is appended, at that moment, to `activity-<YYYY-MM-DD>.csv.part` (UTC business date) in a configured directory;
- at day close (or on demand: `POST /_sim/files/close?date=…`, for tests), the file gets a **trailer** (`TRAILER,<record count>,<sum of amounts>`) and is renamed to `activity-<date>.csv`: the rename is atomic, so a reader never sees half a file;
- on startup, the simulator **rebuilds its state** by reading its files back.

```
request_id,operation,status,amount,currency,acquirer_reference,processed_at
pay_01J…:authorize:1,authorize,APPROVED,125000,INR,acq_7f3…,2026-12-20T10:15:30.123Z
pay_01J…:capture:1,capture,SUCCEEDED,125000,INR,acq_7f3…,2026-12-20T10:15:30.410Z
pay_01J…:refund:1,refund,SUCCEEDED,40000,INR,acq_91c…,2026-12-20T11:02:05.007Z
TRAILER,3,290000
```

No card data in the file (only request ids, amounts, references): P7 rule "tokens only" holds.

### 2.8 Challenge: a settlement file can't resolve an authorization

The exit criterion says "UNKNOWN auto-resolved from file". A real acquirer's **settlement file** lists what *settled*: captures and refunds, with fees, per settlement day. An authorization that was approved but never captured isn't in it, and neither is a decline. So from a real settlement file:

| Unknown operation | Can the settlement file resolve it? |
|---|---|
| capture, refund | **Yes**: in the file → it happened; absent from D and D+1 → it didn't |
| authorize | **No**: absent proves nothing (approved-not-captured and declined both look absent). Needs the acquirer's *authorization report*, or the inquiry |
| void | Partly: real files rarely list voids |

**Proposal (P9-7):** the simulator produces a **daily activity file** with every operation and its outcome (as many acquirers offer next to the settlement file), and the design is written as if it were the two real reports: operations of type capture/refund are the "settlement" part, authorize/void the "authorization report" part. The doc states the simplification, and §9 lists what a real integration would need. The alternative, a capture/refund-only file, would make the exit criterion achievable for CAPTURE_UNKNOWN and refunds only.

### 2.9 Reconciliation: what it reads, what it decides

reconciliation-service builds a **local projection** from events, so it never queries another service's database (blueprint §8.1):

| Projection | From | Holds, per acquirer request id / payment |
|---|---|---|
| `our_operations` | `paystream.authorization.replies.v1` | our last known outcome of each operation: SUCCEEDED / DECLINED / FAILED / UNKNOWN, amount |
| `money_movements` | `paystream.payment.events.v1` (`payment.captured`, `refund.succeeded`) | what payment-service says moved |
| `ledger_postings` | `paystream.ledger.events.v1` (`ledger.entry_posted`) | what the books say moved |
| `file_records` | the activity file | what the bank says it did |

A **run** for business date D starts when the file for D is ingested. It matches by acquirer request id (and payment id / refund id for the ledger) and records one of:

| Result | Meaning | Action |
|---|---|---|
| MATCHED | bank, our operations, payments and ledger agree | none |
| **RESOLVED** | the bank has a final outcome for an operation **we** still have as UNKNOWN | emit `reconciliation.outcome_resolved` → payment-service applies it (§2.10) |
| MISSING_AT_BANK | we say succeeded; not in D or D+1 | discrepancy (P1: money we think moved didn't) |
| MISSING_AT_US | the bank succeeded; we have no record or a final non-success | discrepancy; for an authorize also `outcome_resolved` (payment-service's late-success handler voids it, F7-m) |
| MISSING_IN_LEDGER | succeeded at bank and at us, no ledger entry | discrepancy (P1: unbooked money) |
| AMOUNT_MISMATCH | same operation, different amounts | discrepancy |

Discrepancies are rows (`OPEN` → `RESOLVED` by a later run that matches them), gauges `paystream.recon.discrepancies.open{kind}`, a log line, and `reconciliation.discrepancy_detected` (for Phase 10/12 consumers). Reconciliation **never** changes money itself: it explains, and for UNKNOWN it supplies the missing fact.

### 2.10 Challenge: "not in the file" and the day boundary

```
t0  2026-12-20T23:59:59.900Z  we send pay_B:capture:1; the bank processes it at 00:00:00.200 on the 21st
t1  file for the 20th: no pay_B:capture:1
t2  naïve rule "absent = not processed" → capture marked failed, but the money moved
```

**Rule (P9-8):** an operation sent on day D is judged **absent** only when the files for **D and D+1** are both ingested and neither lists it. "Present" is decided on the first file that lists it. Until then it is `AWAITING_FILE`, not a discrepancy. Files must arrive in date order; a gap (D+1 before D) is itself reported and the run waits.

**Ingest once (P9-9):** `recon_files.sha256 UNIQUE` and `(business_date) UNIQUE`. Re-delivering the same file is a no-op; a *different* file for the same date is refused and alerted (a corrected file is a manual decision). The trailer (count, sum) is checked before a single record is used; a truncated file is rejected whole.

### 2.11 Applying a resolution (exit criterion)

`reconciliation.outcome_resolved` carries `{payment_id, acquirer_request_id, operation, outcome: SUCCEEDED | DECLINED | NOT_PROCESSED, amount, business_date}` on `paystream.reconciliation.events.v1` (keyed by payment). payment-service consumes it (its own group, own inbox) and treats it **exactly like an inquiry answer** (`Via.RECONCILIATION`, a new value of the open enum):

```
t0  pay_C authorize:1 times out → OUTCOME_UNKNOWN; inquiries at 2 s, 10 s, 60 s, 5 min fail (bank status down)
t1  saga STUCK, alert                                        (Phase 7 behaviour, unchanged)
t2  next day: activity file lists pay_C:authorize:1 APPROVED
t3  recon: our_operations says UNKNOWN → RESOLVED → reconciliation.outcome_resolved SUCCEEDED
t4  payment-service: saga for pay_C is waiting on pay_C:authorize:1 → AUTHORIZED → capture (AUTOMATIC) → CAPTURED
t5  the next run sees pay_C:capture:1 and a ledger entry: MATCHED
```

- A resolution for an operation the saga **isn't** waiting on (already resolved by an inquiry, or stale) is acknowledged and ignored: the same correlation rule as Phase 7.
- A resolution that contradicts a final state (bank approved, we have DECLINED) goes through the existing late-success path: discrepancy metric + void (F7-m). Phase 7 built that handler "for sources that don't exist yet"; reconciliation is that source.
- Refund resolutions go to `RefundService` the same way.
- Settlement **entries** in the ledger (cash in from the bank, acquirer fees) are not part of this: the file in Phase 9 is evidence, not a posting source. Booking settlements needs a bank-cash account, acquirer-fee expense and payout flows: a phase of its own (P9-11).

### 2.12 Challenge: the admin API has no admin

The blueprint lists `POST /admin/v1/reconciliation/runs` and `GET /admin/v1/reconciliation/discrepancies` "ADMIN role, private network only". Paystream has merchant roles (OWNER…VIEWER), not a platform operator identity. Inventing one now would be a security design done in passing.

**Proposal (P9-12):** reconciliation is **scheduled** (a run whenever a new file appears, polled every 60 s) and exposes **actuator endpoints on its management port** (`:8185`, private, never routed by the gateway, like `/actuator/prometheus`): `GET /actuator/reconciliation` (runs, open discrepancies), `POST /actuator/reconciliation/rescan`. Phase 13 (security hardening) adds operator authentication and can move them to `/admin/v1`.

### 2.13 Challenge: a new service, or a job?

The blueprint itself notes reconciliation "could be a scheduled job in authorization-service (D-1)". Weighing it:

| | New reconciliation-service | Job in authorization-service |
|---|---|---|
| Data it needs | replies, payment events, ledger events, files: reads from 3 domains | authorization-service would start consuming payment and ledger events it doesn't otherwise need |
| Workload | batch file processing, its own schedule, failure of a run doesn't touch the money path | a bad file run competes with live bank calls for threads and DB connections |
| Laptop cost | +1 JVM (~300 MB) | none |
| Blueprint | §5.3, §8.4 `recon_db` | D-1 alternative |

**Recommendation (P9-10): a new reconciliation-service** with `recon_db`. The deciding argument is isolation: reconciliation is the component that checks the others, and it reads three domains' events, which no existing service should take on. The cost is one more JVM; 7 JVMs + Compose fit the 16 GB laptop (`up-lite` ~2.5 GB + ~2.5 GB services).

---

## 3. Technology choices

| Choice | Why | Rejected |
|---|---|---|
| Refund state in `refunds` + `RefundProcess` (pure) + `RefundScheduler` | Same proven pattern as the saga (P7-1), with constraints that fit a one-step process | Generalizing `saga_instances` (weaker constraints); a workflow engine (P7-1 rejected it) |
| `SELECT … FOR UPDATE` on the payment for refunds | Phase 7 pattern; contention = a short wait, not retries | Optimistic version + retry loop |
| CSV activity file, trailer, atomic rename | What acquirers actually send; trivially inspectable; append-only gives the simulator persistence | JSON lines (fine, but CSV is the realistic shape); a simulator database (more moving parts for a fake bank) |
| Local shared directory for files | Laptop and CI need no cloud; Phase 17 swaps in S3 behind the same `FileSource` port | S3/LocalStack now (a new container for no Phase 9 learning) |
| reconciliation-service: JDBC like ledger-service | Mostly bulk inserts and set-based SQL matching | JPA (nothing entity-shaped to track) |
| Matching in SQL (joins by request id), not in Java loops | One run = a few set-based statements; scales to large files without loading them into memory | In-memory maps (fine for 100 rows, not for 1 M) |

---

## 4. Database design

### 4.1 payment_db `V7__refunds.sql`

```sql
ALTER TABLE payments
  ADD COLUMN amount_refund_pending BIGINT NOT NULL DEFAULT 0 AFTER amount_refunded,
  ADD COLUMN refund_count          INT    NOT NULL DEFAULT 0 AFTER amount_refund_pending,
  DROP CHECK chk_pay_refunded,
  ADD CONSTRAINT chk_pay_refunded CHECK (
      amount_refunded >= 0 AND amount_refund_pending >= 0
      AND amount_refunded + amount_refund_pending <= amount_captured);   -- exit criterion, layer 3

CREATE TABLE refunds (
  id                   BINARY(16)   NOT NULL,                  -- UUIDv7 behind re_
  payment_id           BINARY(16)   NOT NULL,
  merchant_id          BINARY(16)   NOT NULL,
  sequence             INT          NOT NULL,                  -- n in <payment>:refund:<n>
  amount               BIGINT       NOT NULL,
  currency             CHAR(3)      NOT NULL,
  livemode             BOOLEAN      NOT NULL,
  reason               VARCHAR(32)  NULL,                      -- requested_by_customer | duplicate | fraudulent
  status               VARCHAR(16)  NOT NULL,                  -- PENDING | AWAITING | INQUIRING | STUCK | SUCCEEDED | FAILED
  failure_code         VARCHAR(48)  NULL,
  acquirer_reference   VARCHAR(64)  NULL,
  resolved_via         VARCHAR(16)  NULL,                      -- REQUEST | INQUIRY | RECONCILIATION
  current_command_id   BINARY(16)   NULL,
  step_attempt         INT          NOT NULL DEFAULT 0,
  next_action          VARCHAR(8)   NULL,                      -- SEND | AWAIT
  next_action_at       DATETIME(6)  NULL,
  metadata             JSON         NULL,
  created_at           DATETIME(6)  NOT NULL,
  completed_at         DATETIME(6)  NULL,
  updated_at           DATETIME(6)  NOT NULL,
  version              INT          NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_refund_sequence (payment_id, sequence),        -- one bank operation per refund
  KEY idx_refund_due (next_action, next_action_at),
  CONSTRAINT fk_refund_payment FOREIGN KEY (payment_id) REFERENCES payments (id),
  CONSTRAINT chk_refund_amount CHECK (amount > 0),
  CONSTRAINT chk_refund_status CHECK (status IN ('PENDING','AWAITING','INQUIRING','STUCK','SUCCEEDED','FAILED'))
) ENGINE=InnoDB;
```

`idempotency_records.resource_type` gets `'refund'` (phase-04 §4 planned it).

### 4.2 authorization_db `V3__refund_operation.sql`

The `operation` CHECK grows by `REFUND`, `resolved_via` by `RECONCILIATION` is *not* added: authorization-service doesn't consume resolutions (P9-13); its attempt stays `UNKNOWN`, and the reconciliation projection is the record of how it ended.

### 4.3 ledger_db

No schema change: `entry_type` is a VARCHAR; `EntryType.PAYMENT_REFUND` is new in code. `reference_id` holds the refund's UUID, so the invariant checker and balances work unchanged.

### 4.4 recon_db `V1__recon.sql` (new service; outbox + inbox copied verbatim as V2/V3)

```sql
recon_files      (id, business_date UNIQUE, file_name, sha256 CHAR(64) UNIQUE, record_count,
                  amount_sum, ingested_at)
file_records     (file_id, request_id UNIQUE, payment_id, operation, status, amount, currency,
                  acquirer_reference, processed_at)
our_operations   (request_id PK, payment_id, operation, status, amount, sent_at, updated_at,
                  last_event_id)                            -- from authorization replies
money_movements  (kind CAPTURE|REFUND, reference PK (pay_ or re_), payment_id, request_id NULL,
                  amount, occurred_at)                      -- from payment events
ledger_postings  (reference PK, entry_type, amount, journal_entry_id)   -- from ledger events
recon_runs       (id, business_date, status, matched, resolved, discrepancies, started_at, finished_at)
discrepancies    (id, kind, request_id NULL, payment_id, reference NULL, business_date,
                  details JSON, status OPEN|RESOLVED, first_seen_run, resolved_run,
                  UNIQUE (kind, request_id, reference))    -- the same problem is one row, not one per run
```

`recon_app` gets SELECT/INSERT/UPDATE (it upserts projections), no DDL (ADR-0014).

---

## 5. Contracts

### 5.1 API

```
POST /v1/payments/{id}/refunds          Idempotency-Key required; API keys only (like capture)
{ "amount": 40000, "reason": "requested_by_customer", "metadata": {"rma": "R-77"} }   amount optional = all remaining

202 Accepted
{ "id": "re_01J…", "object": "refund", "payment_id": "pay_01J…", "amount": 40000, "currency": "INR",
  "status": "pending", "reason": "requested_by_customer", "failure_code": null,
  "livemode": false, "created_at": "…", "metadata": {"rma": "R-77"} }

GET /v1/refunds/{id}                    API keys and dashboard users (like GET /v1/payments/{id})
```

| Error | When |
|---|---|
| 409 `REFUND_NOT_ALLOWED` | payment not `CAPTURED`/`PARTIALLY_REFUNDED` (e.g. AUTHORIZED: cancel it instead) |
| 422 `REFUND_EXCEEDS_AVAILABLE` | amount > captured − refunded − pending (blueprint §7.4 code) |
| 400 | amount ≤ 0, unknown reason, metadata too large (same limits as payments) |
| 404 | another merchant's or another mode's payment/refund |

`GET /v1/payments/{id}` gains `amount_refund_pending` (optional field, additive). The gateway's `payments` route gains `/v1/refunds/**`.

### 5.2 Events (new types; revisions of existing ones)

| Type | Topic (key = payment id) | Producer | Notes |
|---|---|---|---|
| `refund.created` v1 | payment.events | payment-service | aggregate payment; `refund_id, payment_id, amount, currency, reason` |
| `refund.succeeded` v1 | payment.events | payment-service | + `acquirer_request_id`, `amount_refunded` (payment total), `payment_status` |
| `refund.failed` v1 | payment.events | payment-service | + `failure_code` |
| `authorization.refund_payment` v1 | authorization.commands | payment-service | `refund_id, acquirer_request_id, capture_request_id, amount, currency` |
| `authorization.refund_succeeded` v1 | authorization.replies | authorization-service | `refund_id, acquirer_request_id, amount, acquirer_reference, via` |
| `authorization.operation_failed` / `operation_outcome_unknown` / `inquire_status` | (existing) | | new revision each: `operation` enum + `refund` |
| `reconciliation.outcome_resolved` v1 | **reconciliation.events** (new, 3 partitions, 7 d) | reconciliation-service | §2.11 |
| `reconciliation.discrepancy_detected` v1 | reconciliation.events | reconciliation-service | `kind, payment_id, request_id?, reference?, business_date` |
| `ledger.entry_posted` | (existing) | ledger-service | revision: `entry_type` + `PAYMENT_REFUND`, optional `refund_id` |
| `Via` (in replies) | | | open enum + `RECONCILIATION` (used by payment-service events only) |

Dropped from the blueprint catalogue: `refund.outcome_unknown` (merchants can't act on it; the reply already exists internally) and a dedicated `RefundFailed` reply (`operation_failed` is the generic one Phase 7 built). Same reasoning as P8-8.

All refund events use **aggregate `payment`** (the envelope enum is closed, phase-08 §13.2), and each changes the payment row (reservation, settle), so `aggregate_version` is the payment's real version.

### 5.3 Configuration

| Property | Default | Meaning |
|---|---|---|
| `paystream.refunds.inquiry-backoff` | `2s, 10s, 60s, 5m` | same as payments (P7-3); then STUCK |
| `paystream.refunds.overdue-after` | `30s` | metric only, never resend (P7-3) |
| simulator `ACQUIRER_FILES_DIR` | `./var/acquirer-files` | where activity files are written |
| recon `paystream.recon.files-dir` | same directory | where it looks for `activity-*.csv` |
| recon `paystream.recon.poll-interval` | `60s` | new-file check |
| recon `server.port` / management | `8085` / `8185` | next free pair (phase-01 port map) |

---

## 6. Flows

### 6.1 Partial refund, happy path

```
t0  POST /v1/payments/pay_A/refunds {40000}  (Idempotency-Key k1)
t1  TX: lock pay_A; reserve 40,000 (pending 40,000, refund_count 1); insert re_1 PENDING seq 1;
        idempotency record; outbox: refund.created + authorization.refund_payment (pay_A:refund:1)  → 202 pending
t2  authorization-service: attempt pay_A:refund:1 → POST /refund → 200 SUCCEEDED → reply refund_succeeded
t3  payment-service TX: inbox; lock pay_A; re_1 SUCCEEDED; pending −40,000, refunded +40,000;
        pay_A PARTIALLY_REFUNDED; outbox: refund.succeeded
t4  ledger: refund entry (payable −40,000, receivable −40,000); Acme's balance 122,500 → 82,500
t5  next day's file: pay_A:refund:1 SUCCEEDED 40,000 → MATCHED with refund.succeeded and the ledger entry
```

### 6.2 Concurrent refunds (exit criterion)

§2.2. Tested with N parallel HTTP requests whose sum exceeds the captured amount: Σ accepted ≤ captured, the rest 422, and `chk_pay_refunded` never violated.

### 6.3 Refund outcome unknown, resolved by the file (exit criterion, refund side)

```
t0  re_2 sent; bank status endpoint down (simulator switch); POST times out → UNKNOWN → INQUIRING
t1  4 inquiries fail → STUCK (paystream.refunds.stuck gauge +1); merchant still sees "pending"
t2  file D: pay_A:refund:2 SUCCEEDED → recon RESOLVED → outcome_resolved SUCCEEDED
t3  payment-service: re_2 SUCCEEDED (via RECONCILIATION), refunded += amount, refund.succeeded → ledger books it
```

### 6.4 Payment UNKNOWN resolved by the file

§2.11.

---

## 7. Code structure

```
services/payment-service/…/refund/      Refund (entity), RefundStatus, RefundProcess (pure), RefundService,
                                        RefundScheduler, RefundController (api/), RefundEvents
services/payment-service/…/saga/        ReplyListener dispatches refund replies; ResolutionListener (recon events)
services/authorization-service/         REFUND operation in the attempt flow + AcquirerClient.refund
simulators/acquirer-simulator/          /refund, ActivityFiles (append, close, replay), status-outage switch
services/ledger-service/                PostingRules.refund, listener books refund.succeeded
services/reconciliation-service/ (new)  ingest/ (FileSource, ActivityFileParser, Ingestor)
                                        projection/ (listeners for replies, payment, ledger events)
                                        matching/ (Matcher: SQL), resolution/ (outbox events), ops/ (actuator endpoint)
libs/paystream-event-contracts/         events/refund, events/reconciliation, revisions
```

---

## 8. Test plan

| Level | What | Exit criterion? |
|---|---|---|
| **Property (jqwik)** | random sequences of reserve / succeed / fail on one payment: refunded + pending ≤ captured always; status `REFUNDED` iff refunded = captured | **Yes: refunds never exceed captured** |
| Unit | `RefundProcess` table: every (status, reply, current/stale) case; refund API validation; activity-file parser (trailer mismatch, truncated, bad row) | |
| Contract | new types + revisions; schema evolution rules; `schemas.lock` | |
| IT (payment-service) | **N parallel refund requests over HTTP, Σ > captured → Σ accepted ≤ captured**; the CHECK refuses a direct over-refund UPDATE; idempotent replay of POST refunds | **Yes** |
| IT (Kafka) | refund end to end with the simulator: success, decline, timeout→inquiry, STUCK; ledger refund entry; capture-before-refund order | |
| IT (recon) | same file twice → ingested once; corrupt trailer → rejected; D+1 rule; every result kind of §2.9 from crafted files and events | |
| IT (resolution) | `outcome_resolved` for a STUCK authorize → CAPTURED; for a stale operation → ignored; for a DECLINED payment → void (F7-m) | **Yes: UNKNOWN resolved from the file** |
| **E2E** `scripts/e2e/phase-09.sh` | Compose: refunds incl. a concurrent burst; simulator status endpoint down → payment STUCK; close the day's file → recon resolves → CAPTURED; a refund STUCK → resolved; ledger and recon agree (0 open discrepancies); a hand-made discrepancy is reported | **Both** |

---

## 9. Failure scenarios

| # | Scenario | Behaviour | Test |
|---|---|---|---|
| F9-a | Two refunds race on one payment | row lock serializes; the second sees the reservation | IT, E2E |
| F9-b | Over-refund bug bypasses the domain | `chk_pay_refunded` refuses the commit; the bank would refuse too | IT |
| F9-c | Refund POST times out at the bank | UNKNOWN → inquiries → resolved; never re-POSTed with a new id | IT |
| F9-d | Bank status down for hours | refund/payment STUCK → resolved by the next file | IT, E2E |
| F9-e | `refund.succeeded` reaches the ledger before `payment.captured` was booked | can't happen in order (same partition); if the capture was DLT'd, the refund still books and recon reports MISSING_IN_LEDGER for the capture | IT (order), recon IT |
| F9-f | Same file delivered twice | `sha256` UNIQUE: no-op | IT |
| F9-g | A different file for an already-ingested date | refused, alert; manual decision | IT |
| F9-h | Truncated / half-written file | trailer check fails; nothing ingested; `.part` files ignored | IT |
| F9-i | Operation near midnight | D+1 rule (§2.10) | IT |
| F9-j | Bank approved an authorization we marked DECLINED | MISSING_AT_US + `outcome_resolved` → late-success void (F7-m) | IT |
| F9-k | reconciliation-service down for a day | files wait in the directory; runs happen in date order on restart; nothing on the money path notices | IT |
| F9-l | Simulator restarted mid-day | state rebuilt from its files; requests are still deduplicated | simulator test |
| F9-m | Merchant refunds more than its current balance | allowed; payable negative (§2.6) | ledger IT |
| **Real-world limits** | A real integration needs: the acquirer's real formats (and their quirks), settlement-day ≠ calendar-day cut-offs, fees and FX in the file, an authorization report or inquiry for authorizations (§2.8) | documented only | — |

---

## 10. Learning topics (→ `docs/learning/phase-09-concepts.md`, written with 9d)

Reservations vs balances (why pending money must count) · pessimistic vs optimistic locking, chosen per contention · a process that is not a saga · after the pivot: retry or resolve, never undo · idempotency at the bank with stable request ids · reconciliation as "explain every difference" · settlement vs authorization data (what a file can prove) · the day boundary and late data · ingest-once files (hash, trailer, atomic rename) · projections instead of shared databases · a negative balance is information, not an error.

---

## 11. Decisions (approved)

| # | Decision | Recommendation |
|---|---|---|
| **P9-1** | Refunds live in payment-service (`refunds` table, same DB as the payment they reduce), several per payment, full or partial; `re_` ids; API keys create, keys and dashboard users read | **Yes** (§2.2, §5.1) |
| **P9-2** | Over-refund safety: domain check + `SELECT … FOR UPDATE` on the payment + `amount_refund_pending` column + widened `chk_pay_refunded` | **Yes** (§2.2) |
| **P9-3** | Refund processing is **not a saga type**: state on the `refunds` row, pure `RefundProcess`, `RefundScheduler`; one reply listener dispatching by operation | **Yes** (§2.3, blueprint change) |
| **P9-4** | Bank request id `pay_X:refund:<n>` (n = refund sequence per payment); a failed refund is never renumbered, the merchant creates a new one. *Phase 11 (P11-4): a refund the bank never **received** is sent again as a new try, `n = (try − 1) × 1000 + sequence` (`refund:1001`); at most 999 refunds per payment* | **Yes** (§2.4) |
| **P9-5** | Public refund status `pending | succeeded | failed`; payment status changes only when money moved | **Yes** (§2.3) |
| **P9-6** | Ledger refund entry Dr merchant_payable / Cr acquirer_receivable; **fee not returned**; payable may go negative | **Yes** (§2.6) |
| **P9-7** | Simulator writes a **daily activity file** (all operations), treated as settlement file + authorization report; simplification documented | **Yes** (§2.8) |
| **P9-8** | "Absent" only after the files for D and D+1; files in date order | **Yes** (§2.10) |
| **P9-9** | Ingest once (`sha256` + `business_date` UNIQUE), trailer check, `.part` + atomic rename | **Yes** (§2.10, §2.7) |
| **P9-10** | **New reconciliation-service** (`recon_db`, :8085/:8185) fed by projections from events + files | **Yes** (§2.13) |
| **P9-11** | No ledger settlement entries in Phase 9 (file = evidence, not a posting source) | **Yes** (§2.11) |
| **P9-12** | No `/admin/v1` yet: scheduled runs + actuator endpoints on the management port; operator auth in Phase 13 | **Yes** (§2.12, blueprint change) |
| **P9-13** | Resolutions are applied by payment-service only (`Via.RECONCILIATION`); authorization attempts stay UNKNOWN, the recon projection records the end | **Yes** (§4.2) |
| **P9-14** | PR split: **9a** refund API + aggregate + reservation (+ property and concurrency tests) · **9b** refunds at the bank (contracts, authorization-service, simulator, processor, ledger) · **9c** activity files + reconciliation-service (ingest, projections, match, discrepancies) · **9d** resolution of UNKNOWN, E2E, learning doc | **Yes** |

---

## 12. Implementation notes (PR 9a: refund API, reservation, `refund.created`)

### 12.1 What was built

| Part | Where | Notes |
|---|---|---|
| Schema | payment-service `V7__refunds.sql` | `payments.amount_refund_pending`, `payments.refund_count`, `chk_pay_refunded` widened to `refunded + pending <= captured`; `refunds` table with `uk_refund_sequence (payment_id, sequence)` and CHECKs tying status to `completed_at` / `failure_code` |
| Domain | `Payment.reserveRefund / refundSucceeded / refundFailed`, `Refund`, `RefundStatus`, `RefundReason` | Only the payment creates a refund and changes the counters, so the rule lives in one class. `refundSucceeded` / `refundFailed` exist now (the property test needs them) and are called by the processor from 9b |
| Use case | `RefundService` | Payment row lock (`findByIdForUpdate`) → domain check → refund row → flush → `refund.created` in the outbox → idempotency record: one transaction |
| API | `RefundController`: `POST /v1/payments/{id}/refunds` (202), `GET /v1/refunds/{id}` | No body = refund everything still available. API keys create; keys of the same mode and dashboard users read. `GET /v1/payments/{id}` gains `amount_refund_pending` |
| Errors | `REFUND_NOT_ALLOWED` (409, new code), `REFUND_EXCEEDS_AVAILABLE` (422, blueprint code) | The 409 tells an AUTHORIZED payment's caller to cancel instead |
| Contract | `refund.created` v1 (`refund_id, payment_id, amount, currency, created_at`, optional open-enum `reason`) on `paystream.payment.events.v1`, aggregate payment | ledger-service skips it (not a capture) before its inbox; no other consumer yet |
| Gateway | `payments` route gains `/v1/refunds/**` | Same rate-limit bucket as payments |

### 12.2 Changes from the design (and why)

1. **The refund status is just the outcome; processing state is separate (refines §2.3, §4.1).** The design put AWAITING / INQUIRING / STUCK into `refunds.status`. But the merchant sees only `pending | succeeded | failed` (P9-5), and the saga already separates its outcome from its `next_action`. So `chk_refund_status` is `PENDING | SUCCEEDED | FAILED`, and 9b adds the processing columns (next action, inquiry attempt, stuck) in its own migration, next to the code that uses them. 9a creates no column it doesn't use.
2. **Existing layers, not a `refund/` package (§7).** Refund code sits next to the payment code it belongs with (`domain/`, `application/`, `api/`, `infrastructure/`); 9b's processor will sit with the saga.
3. **Shared request plumbing extracted.** Ownership and mode checks, the idempotency scope, the actor, metadata limits and the one retry after a concurrency failure moved from `PaymentService` into `MerchantRequests`; the idempotent HTTP plumbing (key, fingerprint, stored response, `Location`) moved into `IdempotentHttp`. Behaviour unchanged: the existing payment ITs pass untouched.
4. **A malformed id is a 400, not a 404.** `GET /v1/refunds/pay_…` is rejected before any lookup ("Expected an ID starting with 're_'"), like every other id in the API since Phase 3.

### 12.3 Evidence

- **Exit criterion 1, "concurrent partial refunds never exceed captured":**
  - `RefundApiIT.concurrentRefundsNeverExceedTheCapturedAmount`: 5 rounds of **12 simultaneous HTTP requests** of 30,000 against 125,000 captured. Every round: exactly 4 accepted (202), 8 refused with `REFUND_EXCEEDS_AVAILABLE`, `amount_refund_pending = 120,000`, sequences exactly 1-4, 4 `refund.created` events.
  - `…OfDifferentAmountsStayWithinTheCapturedAmount`: 9 simultaneous refunds of 10,000-50,000. The accepted sum is ≤ 125,000 and equals the reservation, and every refused amount is larger than what was left: no request was turned away wrongly.
  - `RefundPropertyTest` (jqwik): random histories of up to 60 steps (requests of −5 to 140,000 or "everything", bank approvals and refusals of random pending refunds) against a model, 1,000 tries per run. After every step: refunded and pending equal the model, **refunded + pending ≤ captured**, refundable = captured − refunded − pending, the refund count matches, and the status is CAPTURED / PARTIALLY_REFUNDED / REFUNDED exactly when it should be. A refused request changes nothing.
  - Layer 3: `theDatabaseRefusesAnOverRefund` writes past the domain with plain SQL; `chk_pay_refunded` refuses pending > captured, refunded + pending > captured, and negative pending, and accepts exactly captured.
- **Mutations** (each run, caught, reverted):

  | Mutation | Caught by | What happened |
  |---|---|---|
  | M1: no row lock (`findById` instead of `findByIdForUpdate`) | both concurrency ITs | 8 of 12 requests answered **500**. MySQL reported "Deadlock found": each transaction's refund INSERT takes a shared lock on the payment row (foreign key), then its UPDATE of the payment needs an exclusive one. That is the 7d cancel-vs-capture deadlock again; the lock is what makes refunds queue instead. No money was over-refunded |
  | M2: the domain ignores the pending amount | `RefundPropertyTest` (shrunk to "refund everything of a 1-paisa capture") and the concurrency IT (the CHECK refused the commits: 500s) | Without layer 1, layer 3 still held the money, but the merchant got errors instead of 422s |

- Other ITs: partial refund (body, `Location`, payment unchanged but reserved, event version = the payment's version after the reservation, correlation id), refund of the remainder, every rule over HTTP (amount, reason, metadata, missing key, not captured, other merchant, other mode, dashboard user, unknown payment), retrieval rules, idempotent replay plus key reuse with a different amount (`IDEMPOTENCY_KEY_REUSED`), and `uk_refund_sequence`.
- Gateway: `ApiKeyGatewayIT.refundsAreRoutedToPaymentService`. (`/v1/refunds/**` also matches `/v1/refunds`; payment-service answers that with 404.)
- Full build: **1,146 tests**, all passing (1,119 after Phase 8).

### 12.4 Known limitations (by design, for later PRs)

- Refunds stay `pending`: nothing sends them to the bank until 9b. `refundSucceeded` / `refundFailed` are tested but have no caller yet.
- No list endpoint (`GET /v1/payments/{id}/refunds`): not in the blueprint's §7.2 list, and nothing needs it yet.

---

## 13. Implementation notes (PR 9b: refunds at the bank)

### 13.1 What was built

| Part | Where | Notes |
|---|---|---|
| Contracts | event-contracts | New: `authorization.refund_payment` v1, `authorization.refund_succeeded` v1, `authorization.refund_failed` v1 (§13.2 item 1), `refund.succeeded` v1, `refund.failed` v1. Revisions: `inquire_status` r2, `operation_failed` r2, `operation_outcome_unknown` r3 (`operation` + `refund`), `ledger.entry_posted` r2 (`PAYMENT_REFUND`, optional `refund_id`). `AcquirerOperation.REFUND`; `schemas.lock` +18 |
| Schema rule | `SchemaEvolution.wordListGrowth` | A request-id pattern's word list `(a\|b\|c)` may gain words like an enum; removing one is refused ("pattern word removed") (§13.2 item 2) |
| Simulator | `POST /refund {request_id, capture_request_id, amount, currency}` | Keeps its own **refunded total per capture**: declines `refund_exceeds_captured`, `capture_not_found`, `currency_mismatch`. Tokens `tok_refund_declined` (declined `refund_not_allowed`), `tok_refund_timeout` (refunded, reply too slow → inquiry finds it). Same request id twice = the first answer, never a second refund |
| authorization-service | `V3__refund_operation.sql`, `AcquirerClient.refund`, `OutcomeClassifier`, `Replies` | One more operation through the attempt table: one request id, at most one POST. Bank success → `refund_succeeded`; bank decline → `refund_failed`; technical failure and unknown stay the generic replies |
| payment-service schema | `V8__refund_processing.sql` | `refunds.step` (REFUND \| INQUIRE \| STUCK while PENDING, NULL once ended), `current_command_id`, `step_attempt`, `next_action` SEND\|AWAIT, `next_action_at`, `stuck_reason`, `acquirer_reference`, `resolved_via`; `idx_refund_due`; CHECKs tie step to status, action to its time, stuck to its reason |
| Decision function | `refund/RefundProcess` | Pure, like `PaymentSaga`: `start` (the refund command), `onReply` (outcome / inquire / stuck / stale / late success), `onDue` (the next inquiry, never the refund itself) |
| Processor | `refund/RefundProcessor` | Create transaction: reservation + refund row + `refund.created` + `authorization.refund_payment`. Reply transaction: inbox → payment `FOR UPDATE` → refund `FOR UPDATE` → decide → `Payment.refundSucceeded/Failed` → `refund.succeeded/failed` |
| Scheduler | `refund/RefundScheduler` | Claims due refunds `FOR UPDATE SKIP LOCKED`, sends inquiries; gauges `paystream.refunds.overdue`, `paystream.refunds.stuck` |
| Dispatch | `ReplyListener` | Same topic, group and inbox: refund replies (the two refund types, and the generic ones with `operation = REFUND`) → `RefundProcessor`, the rest → `SagaService` |
| Ledger | `PostingRules.refund`, `PaymentBooking` (was `CaptureBooking`) | `refund.succeeded` → `PAYMENT_REFUND`: Dr `merchant_payable`, Cr `acquirer_receivable`, key `payment_refund:<re_id>`, fee kept; `ledger.entry_posted` carries `refund_id`. No ledger migration: `entry_type` has no CHECK |

The flow of §6.1, as built:

```
t0  POST /v1/payments/pay_A/refunds {40000}
t1  TX: lock pay_A, reserve 40,000, re_1 PENDING step REFUND (AWAIT 30 s),
        outbox: refund.created + authorization.refund_payment (pay_A:refund:1, capture pay_A:capture:1)
t2  authorization-service: attempt pay_A:refund:1 → POST /refund → REFUNDED → refund_succeeded (via REQUEST)
t3  payment-service TX: inbox, lock pay_A, lock re_1, re_1 SUCCEEDED (acq ref, via REQUEST),
        pending −40,000, refunded +40,000, pay_A PARTIALLY_REFUNDED, outbox: refund.succeeded
t4  ledger: PAYMENT_REFUND entry, Acme's payable 122,500 → 82,500, ledger.entry_posted (refund_id re_1)
```

### 13.2 Changes from the design (and why)

1. **A dedicated `authorization.refund_failed` reply after all (reverses §5.2 "dropped").** §5.2 said a bank's refusal could travel as `operation_failed`. But `operation_failed.failure_code` is a closed list of *technical* codes (`not_processed`, `acquirer_rejected_request`, …), while a bank declining a refund has its own reason (`refund_not_allowed`, `refund_exceeds_captured`). Capture already has `capture_failed` for exactly this reason. So: bank said no → `refund_failed` (free-text code, like `capture_failed`); we couldn't ask → `operation_failed`. The merchant's `failure_code` is then the bank's word or Paystream's (`acquirer_not_processed`).
2. **A flaw in the Phase 7 schemas, fixed by a rule.** The request-id pattern in `inquire_status`, `operation_failed` and `operation_outcome_unknown` was written as `^…:(authorize|capture|void):…$`. That contradicts the *open* `operation` enum next to it: a new operation was readable in the enum but refused by the pattern. The new revisions add `refund`, and `SchemaEvolution` now treats that one word list like an enum: words may be added (compatible), never removed. A mutation that removed `void` was refused by `CompatibilityTest`.
3. **Reply class names end in `Reply`** (`RefundSucceededReplyV1`, `RefundFailedReplyV1`), because `RefundSucceededV1` is the payment-side event. The wire types are unchanged (`authorization.refund_succeeded`).
4. **No `refund_id` in the command and replies (refines §5.2).** authorization-service knows operations by request id, not refunds; `pay_A:refund:<n>` already names the refund uniquely (`uk_refund_sequence`). The processor finds the refund from the reply's request id.
5. **The processor reuses the saga's settings (refines §5.3).** No `paystream.refunds.*` properties: `paystream.saga.overdue-after`, `inquiry-backoff` and `scheduler.*` apply. Same bank, same timeouts; two copies would only drift. A separate setting is one record away if refunds ever need other numbers.
6. **The refund processor lives in its own `refund/` package (refines §12.2 item 2).** It needs the saga's `NextAction` and `SagaProperties`, but putting it *in* `saga/` would make one package hold two independent processes. The entity stays in `domain/`.
7. **9a refunds that were never sent are marked STUCK (`created_before_9b`) by V8**, not sent. A refund created days earlier, sent with nobody asking, is a person's decision. Only local databases can have them (9a was never deployed).
8. **A success the bank reports for a refund we called FAILED** (e.g. "not processed", then the bank processes it anyway) is a discrepancy: counted (`paystream.refunds.discrepancy{kind=late_refund}`), logged at ERROR, nothing booked. The money moved and the merchant was told it didn't: that needs a person, and 9c's reconciliation will see it too.

### 13.3 Evidence

- Simulator: `LedgerTest` refund cases (several refunds up to the captured amount, a repeated request refunded once, unknown capture / other currency declined, refund tokens), `AcquirerSimulatorIT.refundOverHttpAndItsInquiry`.
- authorization-service: `RefundFlowIT` (4, against the real simulator process): a refund succeeds and echoes the command; the bank refuses (`refund_not_allowed`); the bank's own over-refund rule (80,000 + 50,000 of 125,000 → `refund_exceeds_captured`); a timed-out refund becomes UNKNOWN, the inquiry finds it, a redelivered command is answered from the row: **one POST** in total. `OutcomeClassifierTest.refunded`.
- payment-service: `RefundProcessTest` (10): start, every outcome, unknown → 3 inquiries with backoff → STUCK, the request id never changes, a STUCK refund still accepts a definitive answer, stale and late replies, foreign request id / wrong amount = violation, routing. `RefundProcessingIT` (7): partial then final refund (PARTIALLY_REFUNDED → REFUNDED, events with the payment's totals), bank decline releases the amount and the next refund is `:refund:2`, "not processed" in Paystream words, unknown → inquiry → found (one `refund_payment` command in the outbox), STUCK after the budget (still `pending` to the merchant, gauge), duplicates and stale replies change nothing, late success = discrepancy. `SagaFlowIT.aRefundReplyIsDispatchedToTheRefundProcessor` through Kafka. The 9a refund ITs pass (only `RefundApiIT`'s class comment changed).
- ledger-service: `PostingRulesTest` refund cases; `PaymentEventsIT`: refund booked after its capture and announced with `refund_id`, booked once when re-announced, **a full refund leaves the payable at −2,500** (F9-m).
- **Mutations** (each run, caught, reverted):

  | Mutation | Caught by |
  |---|---|
  | M3: `operation_failed` r2 pattern drops `void` | `CompatibilityTest` ("pattern word removed") |
  | M4: an unknown refund goes straight to STUCK (no inquiry) | `RefundProcessTest` (2 tests) |
  | M5: the ledger listener doesn't book `refund.succeeded` | `PaymentEventsIT` (2 tests) |

- Full build (`./mvnw clean verify`, all modules): **1,247 tests**, all passing (1,146 after 9a).

### 13.4 Known limitations (by design, for later PRs)

- A STUCK refund waits for a person: the acquirer's file resolves it in 9d (§6.3).
- No E2E script yet: `scripts/e2e/phase-09.sh` comes with 9d (§8), when the whole phase can be shown end to end.
- The fee is kept and payables may go negative (P9-6): what to do about a negative balance is a risk-policy decision for a later phase.

---

## 14. Implementation notes (PR 9c: activity files and reconciliation-service)

### 14.1 What was built

| Part | Where | Notes |
|---|---|---|
| Simulator files | `ActivityFiles` | Every recorded operation is appended (fsync'd) to `activity-<date>.csv.part` **before** the bank's state changes; day close = `TRAILER,<count>,<sum>` + atomic rename. An operation after its day was closed goes to the next open day (cut-off). **Every day gets a file**, quiet days an empty one (§14.2 item 3) |
| Simulator memory | `Ledger.restore()` | On startup the bank replays its files: authorizations, captures, refunded totals, idempotent replays and inquiries survive a restart (F9-l). Files hold no tokens, so token behaviours of a replayed request fall back to APPROVE (documented limit) |
| Simulator switches | `/_sim/files/close?date=`, `/_sim/status-outage?enabled=` | Close a day on demand (tests, E2E); make `GET /status` answer 503 so inquiries fail and operations go STUCK (9d's E2E) |
| Contracts | `reconciliation.discrepancy_detected` v1, topic `paystream.reconciliation.events.v1` | Open `DiscrepancyKind` (MISSING_AT_BANK, MISSING_AT_US, MISSING_IN_LEDGER, AMOUNT_MISMATCH); 3 partitions, 7 days, keyed by payment; `schemas.lock` +2 |
| New service | `services/reconciliation-service` (:8086 / :8186, `recon_db`) | Packages as §7: `ingest/`, `projection/`, `matching/`, `run/` (§7's `resolution/`, written in 9d), `ops/` |
| Schema | `V1__recon.sql` (+ `V2__outbox.sql` verbatim) | `recon_files`, `file_records`, `payments`, `our_operations`, `money_movements`, `ledger_postings`, `recon_runs`, `resolutions`, `discrepancies`, `recon_lock` |
| Ingest | `Ingestor`, `ActivityFileParser` | Closed files only, in date order with no gap, trailer checked before a record is used, all or nothing; same date + same bytes = no-op, different bytes = refused (`paystream.recon.files.rejected{reason}`); a later file waits for a missing or bad one (`paystream.recon.files.waiting`) |
| Projections | `ProjectionListener`, `Projections` (pure), `ProjectionStore` | One consumer group over replies, payment events and ledger events; 12 event types, the rest skipped before any DB work; idempotent upserts; per-source DLTs |
| Matching | `Matcher` (pure) | The rules of §2.9/§2.10 over a `Snapshot`; findings, resolutions, matched and awaiting counts |
| Runs | `ReconciliationRun`, `Reconciliation`, `ReconScheduler` | One transaction per run under a lock row; a run after every poll that ingested a file; discrepancies opened, kept, closed; each newly open one announced once through the outbox; gauges `paystream.recon.discrepancies.open{kind}` |
| Operators | `ReconciliationEndpoint` | `GET /actuator/reconciliation` (files, last 10 runs, open discrepancies, resolutions not yet announced), `POST /actuator/reconciliation` (rescan), management port only (P9-12) |

The day of §2.10, as built:

```
t0  2030-01-10 12:00  capture_succeeded pay_B:capture:1 → our_operations SUCCEEDED, business date 01-10
t1  file 01-10 ingested, no pay_B:capture:1 → run: "awaiting" (absent from D proves nothing)
t2  file 01-11 ingested, still absent      → run: MISSING_AT_BANK opened, discrepancy_detected sent
t3  rescan, nothing changed                → same row, last_seen_run moves, no second event
```

### 14.2 Changes from the design (and why)

1. **The activity file has 13 columns, not 7 (extends §2.7).** The file is also the simulator's memory, so it carries what a restarted bank needs to answer inquiries and replays the same way: authorization code, card brand and last 4, decline code, parent request (which authorization a capture belongs to), request hash (to recognise a replay with different contents). Still no card numbers and no tokens. Reconciliation reads the first 7 and checks the shape of the rest.
2. **File statuses are `APPROVED` (authorize), `SUCCEEDED` (capture, void, refund) and `DECLINED`**, as in the §2.7 example; operations the bank never processed are not filed at all.
3. **Every day gets a file, quiet days an empty one (found while building ingest).** As first written, the simulator closed only days that had activity. Ingest rightly refuses to skip a date ("absent from D+1" means nothing if D+1 was never read), so a single quiet day would have stopped reconciliation for good. A bank sends a file every business day; so does the simulator now, and closing a later day first seals the days before it.
4. **`sha256` is not unique (corrects §4.4).** Every empty day is the same bytes, so a unique content hash would refuse the second quiet day. A file's identity is its business date (UNIQUE); the hash tells a re-delivery (same bytes: no-op) from a different file for that date (refused).
5. **No inbox in reconciliation-service (changes §4.4 "inbox copied verbatim").** An inbox protects side effects that must happen once. Every projection write here is an upsert keyed by the fact's natural key (request id, payment or refund, entry), so a redelivered event changes nothing by construction. The one ordering hazard, a late UNKNOWN reply arriving after a final one, is handled in the upsert: an UNKNOWN row takes the next answer, a final answer is never replaced. `ON DUPLICATE KEY UPDATE`, never `INSERT IGNORE` (which would also turn a CHECK violation into a warning).
6. **Every run compares everything ingested so far, not one day.** A discrepancy a later fact explains (a ledger event that was late, a DLT replayed, a projection fixed) is closed by the next run without tracking which run looked at what. Cost: a run reads all history (§14.4).
7. **"Absent" means "in no file", not "not in D or D+1".** Our business date is the reply's date, which can be a day after the bank's (`23:59:59.9` at the bank, reply at `00:00:00.1`). The rule still waits for D and D+1 before judging, but a record in *any* file counts as present.
8. **A capture's money movement is found by payment, a refund's by request id.** `payment.captured` doesn't name its bank request (one capture per payment, P6), `refund.succeeded` does. Ledger postings are keyed by payment (capture) and refund (refund).
9. **Money checks of an operation resolved in a run wait for the next run.** A run that resolves `pay_C:capture:1` UNKNOWN → SUCCEEDED doesn't also report "payment-service has no capture": payment-service only learns the outcome from that resolution (9d). From the next run on, the resolved operation is checked like any other.
10. **Reconciliation events use `aggregate_version` 0.** The aggregate is the payment (the envelope's aggregate list is closed, phase-08 §13.2), but reconciliation neither changes the payment nor knows its version. 0 says "not a payment state change"; consumers order by `occurred_at`.
11. **Ports 8086 / 8186 (corrects §5.3).** The phase-01 port map reserved 8085 for notification-service and 8086 for reconciliation-service; §5.3 picked "the next free pair" by mistake.
12. **9c records resolutions, 9d announces them (P9-14 split).** `resolutions.emitted_at` stays NULL until 9d's `reconciliation.outcome_resolved`; the operator view counts them. The authorize MISSING_AT_US → late-success resolution of §2.9 also comes with 9d.
13. **Doc correction for §4.3 (from 9b).** §4.3 says the refund entry's `reference_id` holds the refund's UUID; as built in 9b it holds the **payment's** UUID (all of a payment's entries under one reference), and the refund is identified by the idempotency key `payment_refund:<re_id>` and by `refund_id` in `ledger.entry_posted`, which is what reconciliation uses.

### 14.3 Evidence

- Simulator: `ActivityFilesTest` (9): format and trailer, cut-off to the next day, empty day and close order, `closeBefore` only past days, **quiet days are sealed empty, not skipped**, a new instance continues the totals, commas refused, a restarted bank remembers (status, replay, conflict, `already_captured`, `refund_exceeds_captured`), "not processed" is not filed. `AcquirerSimulatorIT` (12): the day's file lists every recorded operation; a status outage makes inquiries fail. authorization-service ITs run against a simulator with a files directory.
- Contracts: `ReconciliationContractsTest` (3): request id and business date validated, an unknown kind reads as UNKNOWN, the topic's spec and key.
- reconciliation-service unit: `ActivityFileParserTest` (7: CRLF, empty day, truncated, trailer mismatch, every bad-row case, file names), `ProjectionsTest` (5), `MatcherTest` (12: every rule of §2.9/§2.10, including the midnight case and resolution timing), `OutboxConventionsTest` (2).
- reconciliation-service IT (`ReconciliationIT`, 8, MySQL + Kafka): a day where bank, replies, payments and books agree (3 matched, 0 open); same file twice ingested once, a different file for the date refused (F9-f, F9-g); a truncated file refused whole, later days wait, the `.part` ignored, the re-sent file unblocks (F9-h); a capture absent from D and D+1 → MISSING_AT_BANK, announced once with merchant and amounts (P9-8, F9-i); a late ledger entry closes MISSING_IN_LEDGER on rescan; UNKNOWN resolved SUCCEEDED from the file and NOT_PROCESSED after D+1; MISSING_AT_US (bank approved what we declined, F9-j) and AMOUNT_MISMATCH on a refund; a late UNKNOWN never undoes a final answer.
- **Mutations** (each run, caught, reverted):

  | Mutation | Caught by |
  |---|---|
  | M6: judge "absent" after the file for D instead of D+1 | `MatcherTest` (2 tests) |
  | M7: a late UNKNOWN overwrites a final status | `ReconciliationIT.aFinalAnswerIsNeverUndone…` (the first version of that test let the mutation survive: the redelivered success came last and hid it; reordered) |

- Full build (`./mvnw clean verify`, all modules): **1,305 tests**, all passing (1,247 after 9b).

### 14.4 Known limitations (by design, for later PRs)

- **No outcome is applied yet**: UNKNOWN operations get a resolution row, payment-service doesn't hear of it until 9d (`outcome_resolved`, `Via.RECONCILIATION`, E2E).
- **A run reads all history.** Fine for a laptop and for this phase's volumes; a real deployment would window runs (e.g. the last 30 business days) and archive older rows: Phase 11 (performance) measures before choosing.
- **One instance runs at a time** (the lock row); a second instance waits, it doesn't share the work.
- The files directory is a local path: in AWS the bank's files would land in an object store (S3) with the same ingest-once rules (Phase 15).
- The operator endpoint has no authentication beyond the private management port (P9-12; Phase 13).

---

## 15. Implementation notes (PR 9d: UNKNOWN resolved from the file, E2E, learning doc)

### 15.1 What was built

| Part | Where | Notes |
|---|---|---|
| Contract | `reconciliation.outcome_resolved` v1 (`OutcomeResolvedV1`, open `ResolvedOutcome`), same topic | Correlated by `acquirer_request_id`; carries the file's details: amount and currency (a success that moves money), acquirer reference (any success), authorization code and card (an authorize success), decline code (DECLINED). Validated per operation; `schemas.lock` +3 |
| Recon schema | `V3__file_details.sql` | `file_records` keeps authorization code, card brand and last 4, decline code (the file always had them, §14.2 item 1) |
| Recon announce | `ReconciliationRun.announceResolutions`, `RunStore.pendingResolutions`, `ResolutionEvents` | After the run's resolutions are stored, each one not yet announced goes to the outbox in the same transaction and gets `emitted_at`. One whose payment reconciliation never saw is logged and stays pending; one the file can't describe (`IllegalArgumentException` from the contract) is counted (`paystream.recon.resolutions.unannounceable`) and stays pending. Neither fails the run |
| Late approval | `Matcher` | The bank approved an authorize we called DECLINED/FAILED → MISSING_AT_US **and** a SUCCEEDED resolution (once, F9-j): payment-service voids the hold |
| Consumer | payment-service `resolution/ResolutionListener`, `ResolutionConfig` | Group `payment-service-resolutions` (own offsets, inbox key and DLT `paystream.reconciliation.events.v1.payment-service-resolutions.dlt`, provisioned like the replies DLT); same failure policy as the reply consumer (`SagaConfig.errorHandler`, now shared). `discrepancy_detected` and unknown types are skipped and counted (`paystream.resolutions.skipped{type}`); an `outcome_resolved` of an unknown version is dead-lettered |
| Saga | `Resolutions.answer`, `PaymentSaga.onResolution`, `SagaService.onResolution` | The resolution is said as the reply the saga already understands (approved / declined / capture succeeded or failed / void succeeded / operation failed NOT_PROCESSED) and goes through the same decision code. Applied only while the saga is RUNNING or STUCK on that operation **and** waits for that request id; otherwise stale. Late approval for a DECLINED payment → void, as for a late reply |
| Refunds | `RefundProcess.onResolution`, `RefundProcessor.onResolution` | PENDING refund: SUCCEEDED (amount and currency must match, else dead-lettered) / DECLINED / NOT_PROCESSED end it with `resolved_via = RECONCILIATION`; a success for a FAILED refund is LATE (discrepancy counter); else stale |
| E2E | `scripts/e2e/phase-09.sh`, `make e2e` (`make e2e-08` keeps Phase 8's) | Below |
| Learning doc | `docs/learning/phase-09-concepts.md` | The topics of §10, plus "an answer nobody asked for" (9d) |

The exit criterion, as the E2E shows it:

```
t0   status outage on; pay tok_timeout_then_success → the bank approves, the answer is lost
t1   4 inquiries 1 s apart → 503 → saga STUCK INQUIRE, payment OUTCOME_UNKNOWN
t2   POST /_sim/files/close → activity-<day>.csv
t3   reconciliation (polls every 2 s): ingest, match → resolution SUCCEEDED → outcome_resolved
t4   payment-service: STUCK saga waits for pay_S:authorize:1 → AUTHORIZED → capture → CAPTURED
     (1-2 s after the close in two laptop runs: one observation, not a benchmark)
```

### 15.2 Changes from the design (and why)

1. **No `Via.RECONCILIATION` on the wire (changes §2.11, the `Via` row of the contracts table and P9-13's wording).** The saga's replies carry `Via` (REQUEST / INQUIRY); adding a value means a new revision of 7 released reply schemas for a value only payment-service would see. Instead the resolution is translated in memory into the reply the saga already handles, with `Via.INQUIRY` (an answer about an operation we had to ask about, which is what it is), and is never written to Kafka in that form. The history keeps the truth: the transition's `causation_event_id` is the `outcome_resolved` event, and refunds record `resolved_via = RECONCILIATION` on their own row.
2. **Correlated by request id, not causation (new).** A reply answers a command (`causation_id` = the command's event id). A resolution answers no command, so the guard is "the process waits for this operation" (`saga.operation_key` / the refund's request id) plus RUNNING or STUCK. This is what makes an old resolution harmless: a saga that moved on (or a second run's announcement after the first was applied) sees it as stale.
3. **A separate consumer group (new).** Sharing `payment-service-saga` would put resolutions behind replies on another topic's offsets and into the same inbox key space. With its own group the lag of each is visible separately, and a poison resolution dead-letters to its own topic without touching replies.
4. **The resolution carries the file's details (extends §2.11).** An authorization resolved from the file must leave the payment as complete as a live approval (card brand and last 4, authorization code, reference), so `file_records` keeps them (V3) and the event carries them. In the E2E the STUCK payment shows `visa 4242` after resolution.
5. **The E2E shares the simulator's files directory with `make run-recon` (operational note).** Reconciliation ingests a business date once (P9-9), so a fresh directory per run would offer it different files for dates it already has. Each run closes the open day; operations after a close go to the next day, so the simulator's calendar moves ahead of the wall clock by a day or two per run. Shown in a second consecutive run (open day 2026-12-19 on 2026-12-17). `rm -r var/acquirer-files` + `make reset` start over.
6. **Found while testing: refund `NOT_PROCESSED` was not refused by the saga's translation.** `Resolutions.answer` turned any NOT_PROCESSED into a saga reply before looking at the operation, so a misrouted refund resolution would have reached the saga (where the request-id guard would then have called it stale). `ResolutionsTest` caught it; the operation is now checked first.

### 15.3 Evidence

- Contracts: `ReconciliationContractsTest` +3 (a success carries its details, the request id must match the operation, an unknown outcome reads UNKNOWN); contracts module 506 tests.
- reconciliation-service: `ActivityFileParserTest` reads the new columns; `MatcherTest.theBankSucceededAndWeDidNotKnow` asserts the late-approval resolution (once); `ReconciliationIT` asserts two `outcome_resolved` events with their details (approval with amount, code, card; capture NOT_PROCESSED without amount), `emitted_at` set, and `announced` in the run summary.
- payment-service unit: `PaymentSagaTest.Resolution` (7: STUCK authorize → capture; NOT_PROCESSED → DECLINED; a resolution before the inquiry's answer applies and the answer is then stale; another operation's resolution is stale; redelivered → stale; after the saga ended → stale; approval of a DECLINED payment → void), `RefundProcessTest` +3, `ResolutionsTest` (4).
- payment-service IT `ResolutionIT` (3, MySQL + Kafka): a STUCK payment resolved through Kafka → CAPTURE_PENDING with the resolution as causation → CAPTURED with the file's card; a STUCK refund → SUCCEEDED, `resolved_via RECONCILIATION`, one `refund.succeeded`; poison → the resolutions DLT, a duplicate dropped by the inbox, a second announcement stale.
- **Mutation** M8: drop the request-id guard in `PaymentSaga.onResolution` → caught by `aResolutionOfAnotherOperationIsStale` (reverted).
- **E2E `scripts/e2e/phase-09.sh`: 29 checks, all passing, twice in a row** on this branch (one laptop-class container, `make up-lite`): 10 concurrent refunds of 20,000 on 125,000 → 6 × 202, 4 × 422, `PARTIALLY_REFUNDED 120000 0`, 7 ledger entries; payment and refund STUCK under the status outage, both resolved after the file closed (payment CAPTURED 1–2 s after the close), exactly 2 `outcome_resolved`; 0 open discrepancies for the merchant; a hand-made AMOUNT_MISMATCH reported with `discrepancy_detected` and closed when put back; no dead letters, outboxes drained.
- Full build (`./mvnw clean verify`, all modules): **1,339 tests**, all passing (1,305 after 9c). The first run failed on `KafkaTopicsConfigTest`, which lists the provisioned topics and didn't know the new DLT; updated.

### 15.4 Known limitations

- **The capture after a resolution still goes through the live bank call.** If the bank is down then too, the payment is back to the ordinary capture retries and inquiries; the next file resolves it again. Nothing new, but resolution is not a shortcut around the acquirer.
- **A resolution of a void that the bank refused** is translated to `ACQUIRER_REJECTED_REQUEST` and leaves the saga STUCK for a person, as a live refusal does.
- **Simulator calendar drift in the E2E** (§15.2 item 5) is a test-harness property; a real bank's calendar is not ours to move.
- Still open from §14.4: a run reads all history; one instance runs at a time; operator endpoint without auth (Phase 13).
