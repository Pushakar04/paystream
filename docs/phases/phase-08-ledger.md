# Phase 8: Double-entry ledger

| | |
|---|---|
| **Status** | Design APPROVED (P8-1..12, §11). **8a** merged (#28, §12), **8b** merged (#29, §13). **8c** (`GET /v1/balances`, invariant checker, E2E, learning doc) in review (§14). **Exit criteria met** (§14.3) |
| **Branch** | `phase/08-ledger` |
| **Blueprint sections** | §6 (ledger-service), §8.1 (DB rules), §8.3 (`ledger_db`, ledger rules, chart of accounts, hot accounts), §9.1 (`paystream.ledger.events.v1`), §9.4 (blocking retries for the ledger), §11.2 (the saga's LEDGER step), §14 F7 (posting fails after capture), §17 (ledger alerts), §19.2 row 8, ADR-0014 (ledger grants) |
| **Exit criteria (blueprint §19.2)** | **Property-based test:** random postings always balance. **Duplicate events post once.** |
| **Planned PRs** | **8a** ledger-service, schema, immutability grants, posting engine, property tests · **8b** `payment.captured` consumer, idempotent posting, `ledger.entry_posted` via outbox · **8c** `GET /v1/balances` through the gateway, invariant checker, E2E, learning doc (P8-12) |
| **Headline challenges** | (1) The blueprint's saga waits for the ledger, but **nothing can be compensated after a capture**, so the wait buys only an alarm (§2.6). (2) The blueprint's ledger has **no test/live separation**: test-mode money would land in the same books as real money (§2.4). (3) "`ledger_app` gets only SELECT, INSERT" is in ADR-0014, but MySQL **can't grant on tables that don't exist yet**, so the mechanism needs designing (§2.7). (4) A fee computed from config at **posting time**, not capture time, changes if the event is replayed after a rate change (§2.5) |

---

## 1. Business problem

After Phase 7, Acme Shoes' ₹1,250 is captured: the bank will pay it to Paystream. Ask three simple questions, though:

- **How much does Paystream owe Acme right now?**
- **How much of that is Paystream's fee?**
- **Can anyone prove that no rupee appeared or vanished on the way?**

Today the honest answer to all three is "add up the `payments` table and hope". That fails in very ordinary ways:

```
t0  pay_A captured ₹1,250           payments.status = CAPTURED
t1  Phase 9: ₹400 refunded          payments.status = PARTIALLY_REFUNDED   (status changes; the history of money doesn't live here)
t2  a bug sets status back to CAPTURED by mistake
t3  "Acme's balance" = SUM(amount_captured) WHERE status = CAPTURED   → ₹1,250 again. ₹400 created out of nothing.
```

A **status** is the current state of a *process*. A **ledger** is the history of *money*. Accountants solved this 500 years ago with **double-entry bookkeeping**:

- every movement of money is a **journal entry** with at least two **lines**;
- each line takes money **from** one account (credit) and puts it **into** another (debit);
- in every entry, **debits = credits**, so money can only move, never appear or disappear;
- nothing is ever edited or deleted. A mistake is fixed by a **new entry that reverses it**, so the history is complete.

### 1.1 What Phase 8 delivers

| In | Out (later phase) |
|---|---|
| ledger-service: accounts, journal entries, lines, merchant balances | Refund entries (Phase 9, refunds) |
| Posting a **capture**: Acquirer Receivable ↔ Merchant Payable + Fee Revenue | Settlement entries from the acquirer's file (Phase 9, reconciliation) |
| Idempotent posting: a duplicate event posts nothing | Payouts to merchants (not in the roadmap; documented in §2.9) |
| `ledger.entry_posted` event for Phase 9 reconciliation | Reversal entries via an API (designed in §2.8, built with the first need) |
| `GET /v1/balances`: what Paystream owes the merchant | A list of balance transactions per merchant (Phase 12, reporting) |
| Invariant checker + metrics (unbalanced entries, drift) | Alert rules (Phase 18) |
| Immutable journal tables, enforced by MySQL grants | Ledger archival (Phase 17/18) |

---

## 2. System design

### 2.1 The picture

```mermaid
flowchart LR
    subgraph payment-service
        P[(payment_db)]
        PO[outbox relay]
    end
    subgraph ledger-service ["ledger-service (new, :8084)"]
        C["PaymentEventsConsumer<br/>group ledger-service"]
        PE["PostingService<br/>one transaction per entry"]
        INV["InvariantChecker<br/>every 60 s"]
        BAL["GET /v1/balances"]
        L[(ledger_db)]
        LO[outbox relay]
    end
    GW[api-gateway] -->|"passport JWT"| BAL
    PO -->|"payment.captured<br/>paystream.payment.events.v1"| C
    C --> PE --> L
    INV --> L
    BAL --> L
    L --> LO -->|"ledger.entry_posted<br/>paystream.ledger.events.v1"| K[(Kafka)]
    K -.->|"Phase 9"| R[reconciliation-service]
```

One service, one database, one Kafka consumer, one outbox. Nothing calls the ledger synchronously on the money path: it **reacts** to `payment.captured` (choreography, blueprint §11.3: side effects that don't decide the payment's outcome subscribe to events).

### 2.2 The chart of accounts (Phase 8 subset)

| Account | Type | Normal side | Owner | Meaning |
|---|---|---|---|---|
| `acquirer_receivable` | Asset | Debit | Paystream | The acquirer owes us this (captured, not yet settled) |
| `merchant_payable` | Liability | Credit | one merchant | We owe the merchant this |
| `fee_revenue` | Revenue | Credit | Paystream | What we earned |

One account per (kind, owner, currency, mode). Example codes:

```
acquirer_receivable:INR:test
fee_revenue:INR:test
merchant_payable:mer_01J…:INR:test
```

A capture of ₹1,250 (125,000 paise) at a 2% fee:

| Line | Account | Debit | Credit |
|---|---|---|---|
| 1 | `acquirer_receivable:INR:test` | 125,000 | |
| 2 | `merchant_payable:mer_A:INR:test` | | 122,500 |
| 3 | `fee_revenue:INR:test` | | 2,500 |
| | **Σ** | **125,000** | **125,000** |

**Normal side** decides the sign of a balance: an asset grows with debits, a liability or revenue grows with credits. So Acme's payable balance is Σcredits − Σdebits = 122,500, a positive number meaning "we owe Acme ₹1,225".

### 2.3 The posting engine: a pure function

Same idea as Phase 7's `PaymentSaga`: the rule that turns a business fact into lines has **no database and no clock**.

```
PostingRules.capture(CaptureFact fact, FeeSchedule fees) → JournalEntry (unsaved)
JournalEntry  — validates on construction:
    ≥ 2 lines; every amount > 0; one currency; Σdebit = Σcredit; one mode
```

A `JournalEntry` that doesn't balance **can't be constructed**: the constructor throws, so no code path can save one. The database keeps a second line of defence (§4: `CHECK (amount > 0)`, the invariant checker §2.10).

This is what the exit criterion tests: generate thousands of random capture facts (amounts from 1 to the maximum, every supported currency, fee rates 0–10,000 bps, both modes) and check that every entry balances, every amount is positive and the fee never exceeds the amount (§8).

### 2.4 Challenge: test money and real money in one set of books

The blueprint's ER diagram has no **mode**. Every Paystream key is `test` or `live` (Phase 2), and every event carries `livemode`. Without the mode in the account, a merchant's test payments would raise their real payable balance, and Paystream's fee revenue would include fees on simulated money.

**Fix:** `livemode` is part of the account identity (column and code). Every line of an entry has the same mode, a balance is per mode, and `GET /v1/balances` answers for the calling key's mode. Test and live books never mix, the way Stripe keeps them apart.

### 2.5 Fees: where they come from, and when

The blueprint posts a fee at capture but says nothing about where the rate lives. No merchant pricing exists yet (Phase 2 has no plan or contract fields).

**Phase 8:** one platform rate, `paystream.ledger.fee-rate-bps` (default 200 = 2.00%), applied to the **captured** amount:

```
fee = round_half_up(amount_captured × bps / 10,000)     integer arithmetic, minor units
fee = 0 → no fee line (amounts are always > 0); the entry has 2 lines
```

| Amount (minor units) | Fee at 200 bps | Lines |
|---|---|---|
| 125,000 paise | 2,500 | 3 |
| 1,001 paise | 20.02 → 20 | 3 |
| 1 paisa | 0.02 → 0 | 2 (no fee line) |
| 1,000 yen (JPY has no minor unit) | 20 | 3 |

**The trap: when is the rate read?** At posting time. If the event is replayed from the DLT **after** the rate changed, it is posted at the new rate. The idempotency key stops a *second* posting, but it can't fix the first posting being late. Phase 8 accepts this and documents it (§15 limitation). Merchant pricing, with the rate effective at **capture** time carried on the event, is the real fix when pricing exists.

### 2.6 Challenge: should the saga wait for the ledger?

The blueprint adds a LEDGER step: the saga stays open after CAPTURED until `ledger.entry_posted` arrives, and becomes STUCK after a deadline.

What would that buy? Capture is the **pivot** (Phase 7): after it, nothing is compensated. If the ledger never posts, the saga can do exactly one thing: raise an alarm. It can't retry the posting (the ledger consumes the same event again by itself) and it must not undo the capture.

What would it cost?
- payment-service subscribes to a new topic, with a new reply type, inbox and saga step;
- payment-service learns about the ledger: the dependency arrow points the wrong way (the ledger depends on payments, not the other way round);
- a second source of truth for "is it booked?".

**Recommendation (P8-5): the saga still ends at CAPTURED.** A missing posting is detected where the facts are:
1. a posting that fails goes to the **DLT**, which already has an alert metric (`paystream_consumer_dlt_total`, Phase 6);
2. a slow ledger shows as **consumer lag** (`paystream.ledger` group);
3. a posting that silently never happened (a bug that skips an event) is caught by **Phase 9 reconciliation**: its three-way match compares captured payments ↔ ledger entries ↔ the acquirer's file. That is also where the blueprint's `paystream_captured_without_ledger_entry` metric belongs.

### 2.7 Immutability: enforced by MySQL, not by good intentions

ADR-0014 promises: `ledger_app` gets only `SELECT, INSERT` on the journal tables. Today `ledger_app` has `SELECT, INSERT, UPDATE, DELETE` on the whole `ledger_db.*` (the Phase 1 init script), so it could edit history.

**Why it isn't one line.** MySQL privileges only add up: a database-wide `UPDATE` can't be cut back on two tables. So `ledger_app` must get `SELECT, INSERT` database-wide, plus `UPDATE, DELETE` only on the tables that really change:
- `account_balances`;
- the outbox and inbox tables (published markers, purge);
- the outbox relay's lease.

But those grants name tables, and the init script runs **before** Flyway creates them. MySQL allows a grant on a table that doesn't exist yet only if the grant includes `CREATE`.

| Option | How | Verdict |
|---|---|---|
| **A. Grants in the init script** (recommended) | `deploy/…/init/02-ledger-grants.sql`: revoke database-wide DML, grant `SELECT, INSERT` on `ledger_db.*`, and `CREATE, UPDATE, DELETE` on the few mutable tables | One place for all grants (ADR-0014). The `CREATE` on four named tables lets the app create only those tables if they are missing, which is harmless. An existing volume needs `make db-grants` once (the same file, idempotent) |
| B. Grants in a Flyway migration | Give `ledger_migrator` `GRANT OPTION` on `ledger_db.*`; V2 grants to `ledger_app` | Grants travel with the schema, but the migrator can grant on behalf of anyone, and every test database must create matching users first |
| C. Triggers that refuse UPDATE/DELETE | `BEFORE UPDATE … SIGNAL` | Stops even root, but `CREATE TRIGGER` with binary logging needs `SUPER` or `log_bin_trust_function_creators`, which RDS and the migrator user don't give by default |

**Proof:** an IT connects as `ledger_app` and expects `ERROR 1142 (UPDATE command denied)` on `journal_entries` and `ledger_lines`, and success on `account_balances`.

### 2.8 Fixing a mistake: reversal entries (designed now, built with the first need)

Nothing in Phase 8 needs a correction API, and building one without a real requirement breaks the "contracts first" rule. The rule for later phases:

```
entry E (wrong):   Dr acquirer_receivable 125,000 · Cr merchant_payable 122,500 · Cr fee_revenue 2,500
reversal R:        Cr acquirer_receivable 125,000 · Dr merchant_payable 122,500 · Dr fee_revenue 2,500
                   entry_type = REVERSAL, reverses_entry_id = E, idempotency_key = reversal:E
then a correct entry, if there is one
```

Both stay in the books forever. The schema reserves `reverses_entry_id` now, so adding reversals later needs no migration on an immutable table.

### 2.9 Hot accounts and running balances

Every capture touches `acquirer_receivable:INR:test` and `fee_revenue:INR:test`. If each posting did `UPDATE account_balances … WHERE account_id = <acquirer_receivable>`, **every payment in the platform would queue on one row lock**.

Blueprint §8.3 option (a), which Phase 8 implements:

| Account kind | Running balance row? | How a balance is read |
|---|---|---|
| `merchant_payable` | **Yes**, `account_balances`, updated in the posting transaction | One row read (the API needs it fast) |
| system (`acquirer_receivable`, `fee_revenue`) | **No** | `SUM` over lines, only by the invariant checker and ops |

The merchant row is still a lock per merchant: one merchant's postings run one at a time. The update is a single atomic statement (`UPDATE … SET balance = balance + ?`), not read-modify-write, and the row is held only until the posting commits. Phase 8 makes **no throughput claim** for it; Phase 15 measures it. If one very large merchant turns out to be hot, the next step is sub-accounts (option b).

One merchant row per entry also means **no lock-ordering deadlocks** in Phase 8. When refunds and settlements touch two balance rows, they lock them in `account_id` order (blueprint §8.1).

Payouts (merchant_payable → bank cash) are not in the 19-phase roadmap. The chart leaves room for them; nothing is built.

### 2.10 Invariants: trust, but check

The domain makes an unbalanced entry impossible to build. The checker looks for evidence that something got around it (a bug, a manual SQL insert, a restore gone wrong). It runs every 60 s and **only reads**:

| Check | Query idea | Metric (gauge) | Should be |
|---|---|---|---|
| Unbalanced entries | lines grouped by entry, `SUM(debit) − SUM(credit) ≠ 0` | `paystream.ledger.unbalanced_entries` | 0 (blueprint: page immediately) |
| Trial balance | all lines grouped by (currency, mode): Σdebit = Σcredit | `paystream.ledger.trial_balance_mismatches` | 0 |
| Running balance drift | each `account_balances.balance` = its lines' signed sum | `paystream.ledger.balance_drift_accounts` | 0 |
| Entry shape | entries with < 2 lines | part of unbalanced | 0 |

Each failure is also logged with the ids. At portfolio scale a full scan every 60 s is cheap. §15 notes the limit (an incremental watermark when the tables are large).

### 2.11 Duplicates (exit criterion): two locks on the same door

| Duplicate | Example | Caught by |
|---|---|---|
| Same event delivered twice | consumer crash after commit, before the Kafka offset commit | **inbox** (`processed_events`, Phase 7 library), first |
| Same business fact, different event | an operator republishes `payment.captured` with a new `event_id`; a future bug publishes it twice | **`journal_entries.idempotency_key` UNIQUE** = `payment_capture:<payment_id>` (one capture per payment, P7-12) |

The second lock is why the key is derived from the **business fact**, not the message. The inbox alone would post the republished event a second time. (As built: the same key with **different numbers** is a conflict, not a duplicate; see §12.2 item 3.)

### 2.12 Consumer failure policy and ordering

Same rule as Phases 6c and 7 (P7-8):
- transient database errors (connection, deadlock, lock timeout) are retried **in place**, without limit and with backoff;
- anything else goes to the DLT: P1 alarm, money not booked.

Retries are **blocking**: the partition waits, so one payment's events stay in order. That matters from Phase 9, when a refund must not be posted before its capture.

The consumer reads all `payment.*` events but acts only on `payment.captured`. It skips the others **before** the inbox, so they cost no database write.

### 2.13 Observability

| Metric | Type | Notes |
|---|---|---|
| `paystream.ledger.entries.posted{entry_type}` | counter | |
| `paystream.ledger.entries.duplicate{reason=inbox\|idempotency_key}` | counter | which lock caught it |
| `paystream.ledger.posting` | timer | consume → commit |
| the 3 invariant gauges (§2.10) | gauges | |
| consumer lag, DLT | existing | Phase 6/7 |

---

## 3. Technology choices

| Need | Choice | Why / alternative |
|---|---|---|
| Service | Spring Boot 4.2, same libraries as authorization-service (web starter, security starter, outbox, inbox, contracts) | No new runtime technology |
| Persistence | JPA for `accounts` and `journal_entries` with `@Immutable` entities; **JDBC** for the balance update (`balance = balance + ?`) and the invariant queries | JPA's read-modify-write of a balance would need a lock or a version; a single SQL statement is atomic |
| Money | `long` minor units, the `Money` class from `paystream-common` | Unchanged |
| Property tests | **jqwik 1.10.x** (generators, and **shrinking**: a failing case is reduced to the smallest example) | Hand-rolled random loops find bugs too but report a 17-digit amount instead of "amount 1, fee 0". **Risk:** jqwik must run on JUnit 6 (Spring Boot 4). 8a checks this first. If it doesn't run, the fallback is seeded random tests, reported honestly |
| Fees | One config property (P8-6) | A pricing service is a product of its own |

---

## 4. Database design: `ledger_db` `V1__ledger.sql`

```sql
CREATE TABLE accounts (
  id              BINARY(16)   NOT NULL PRIMARY KEY,           -- UUIDv7
  code            VARCHAR(120) NOT NULL,                       -- merchant_payable:mer_…:INR:test
  account_type    VARCHAR(32)  NOT NULL,                       -- ACQUIRER_RECEIVABLE | MERCHANT_PAYABLE | FEE_REVENUE
  owner_type      VARCHAR(16)  NOT NULL,                       -- PLATFORM | MERCHANT
  owner_id        BINARY(16)   NULL,                           -- merchant UUID for MERCHANT
  currency        CHAR(3)      NOT NULL,
  livemode        BOOLEAN      NOT NULL,
  normal_balance  VARCHAR(6)   NOT NULL,                       -- DEBIT | CREDIT
  created_at      DATETIME(6)  NOT NULL,
  CONSTRAINT uk_accounts_code UNIQUE (code),
  CONSTRAINT ck_accounts_owner CHECK ((owner_type = 'MERCHANT') = (owner_id IS NOT NULL)),
  KEY idx_accounts_owner (owner_id, livemode, currency)       -- GET /v1/balances
) ENGINE=InnoDB;

CREATE TABLE journal_entries (
  id                 BINARY(16)   NOT NULL PRIMARY KEY,
  entry_type         VARCHAR(32)  NOT NULL,                    -- PAYMENT_CAPTURE (REFUND, SETTLEMENT, REVERSAL later)
  reference_type     VARCHAR(16)  NOT NULL,                    -- PAYMENT
  reference_id       BINARY(16)   NOT NULL,                    -- the payment's UUID
  merchant_id        BINARY(16)   NOT NULL,
  idempotency_key    VARCHAR(100) NOT NULL,                    -- payment_capture:pay_…
  source_event_id    BINARY(16)   NOT NULL,                    -- the evt_ that caused it (audit)
  reverses_entry_id  BINARY(16)   NULL,                        -- reserved for reversals (§2.8)
  currency           CHAR(3)      NOT NULL,
  livemode           BOOLEAN      NOT NULL,
  description        VARCHAR(255) NOT NULL,                    -- "capture pay_… fee 200 bps"
  effective_at       DATETIME(6)  NOT NULL,                    -- when the money moved (captured_at)
  created_at         DATETIME(6)  NOT NULL,                    -- when we booked it
  CONSTRAINT uk_journal_idempotency UNIQUE (idempotency_key),
  KEY idx_journal_reference (reference_id),
  KEY idx_journal_created (created_at)
) ENGINE=InnoDB;

CREATE TABLE ledger_lines (
  id                BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
  journal_entry_id  BINARY(16)   NOT NULL,
  account_id        BINARY(16)   NOT NULL,
  direction         VARCHAR(6)   NOT NULL,                     -- DEBIT | CREDIT
  amount            BIGINT       NOT NULL,
  currency          CHAR(3)      NOT NULL,
  created_at        DATETIME(6)  NOT NULL,
  CONSTRAINT fk_lines_entry   FOREIGN KEY (journal_entry_id) REFERENCES journal_entries (id),
  CONSTRAINT fk_lines_account FOREIGN KEY (account_id) REFERENCES accounts (id),
  CONSTRAINT ck_lines_amount    CHECK (amount > 0),
  CONSTRAINT ck_lines_direction CHECK (direction IN ('DEBIT', 'CREDIT')),
  KEY idx_lines_entry (journal_entry_id),
  KEY idx_lines_account (account_id, id)
) ENGINE=InnoDB;

CREATE TABLE account_balances (                               -- merchant accounts only (§2.9)
  account_id  BINARY(16)  NOT NULL PRIMARY KEY,
  balance     BIGINT      NOT NULL,                            -- in the account's normal direction
  version     BIGINT      NOT NULL,                            -- +1 per posting: "how many entries moved this"
  updated_at  DATETIME(6) NOT NULL,
  CONSTRAINT fk_balances_account FOREIGN KEY (account_id) REFERENCES accounts (id)
) ENGINE=InnoDB;

-- + outbox_events, the outbox lease and processed_events: same DDL as payment-service (libraries)
```

Notes:
- `effective_at` vs `created_at`: **two clocks**. The money moved when the acquirer captured (`captured_at` on the event). We booked it when the consumer ran, which can be hours later after an outage. Accounting reports use `effective_at`, lag uses `created_at`.
- `ledger_lines.id` is a BIGINT auto-increment, not a UUID. Lines are never referenced from outside, and an increasing key keeps inserts at the end of the index.
- `merchant_id` and `currency`/`livemode` are copied onto the entry from its lines, so the invariant checker and Phase 9 don't need a join for the common filters. A CHECK can't compare rows, so the domain guarantees they agree.
- There is no balance row for system accounts (§2.9).

---

## 5. Contracts

### 5.1 API: `GET /v1/balances` (through the gateway; API keys only, like `/v1/payments`)

```json
200 OK
{
  "object": "balance",
  "livemode": false,
  "payable": [
    { "currency": "INR", "amount": 122500 }
  ]
}
```

- The mode is the calling key's (§2.4). A merchant with no postings gets `"payable": []`.
- No query parameters in Phase 8. A dashboard user (JWT) gets 403; dashboard balances come with the dashboard work. (*As built:* payment-service lets dashboard users **read** payments; balances are stricter on purpose, until the dashboard work decides which roles may see money.)
- **Eventually consistent** by design: a capture shows in the balance once the ledger has consumed it (blueprint NFR: ledger lag p99 < 5 s, a target that Phase 15 will measure, not a claim). The response doesn't pretend otherwise.

### 5.2 Topic

| Topic | Key | Partitions | Retention | Producer | Consumers |
|---|---|---|---|---|---|
| `paystream.ledger.events.v1` | `aggregate_id` (the payment) | 6 | 7 d | ledger-service (provisions it) | reconciliation (Phase 9), reporting (Phase 12) |

Keyed by payment, like everything about one payment, so a payment's capture and refund entries stay ordered for their consumers.

> **As built (8b, §13.2 item 1):** the key is the envelope's `aggregate_id`, which is the payment id: the event belongs to the **payment** aggregate, not a new `journal_entry` one.

### 5.3 Message `ledger.entry_posted` v1 (schema + compatibility tests, `schemas.lock`)

```json
{
  "journal_entry_id": "jrn_01J…",
  "entry_type": "PAYMENT_CAPTURE",
  "payment_id": "pay_01J…",
  "currency": "INR",
  "amount": 125000,
  "fee": 2500,
  "net": 122500,
  "lines": [
    { "account": "acquirer_receivable:INR:test", "direction": "DEBIT",  "amount": 125000 },
    { "account": "merchant_payable:mer_01J…:INR:test", "direction": "CREDIT", "amount": 122500 },
    { "account": "fee_revenue:INR:test", "direction": "CREDIT", "amount": 2500 }
  ],
  "effective_at": "2026-12-16T10:15:30.123Z"
}
```

- New public id prefix `jrn_` (`IdPrefix.JOURNAL_ENTRY`).
- **As built (8b, §13.2 item 1):** `reference_type`/`reference_id` became `payment_id`, and the envelope is `aggregate_type: payment`, `aggregate_id: pay_…`, `aggregate_version` = the version of the payment event that was booked. Released as `schemas/ledger.entry_posted/v1/r1.json` with the sample `capture-with-fee.json`.
- `merchant_id` and `livemode` travel on the envelope, as for every event.
- `amount`, `fee` and `net` are a convenience for Phase 9. The constructor checks `net + fee = amount` and that the lines balance.
- `ledger.posting_failed` (in the blueprint's list) is **dropped**: a posting that fails goes to the DLT, which already has an alert metric (P8-8). An event that says "I failed" would be published by the same transaction that failed.

### 5.4 Configuration

| Property | Default | Meaning |
|---|---|---|
| `paystream.ledger.fee-rate-bps` | `200` | Platform fee, 0–10,000 |
| `paystream.ledger.invariants.interval` | `60s` | Checker period |
| `server.port` / `management.server.port` | `8084` / `8184` | Next free pair |
| gateway `paystream.gateway.ledger-service-url` | `LEDGER_SERVICE_URL` (local: `http://localhost:8084`) | Route `GET /v1/balances` |
| `paystream.ledger.invariants.enabled` | `true` | *As built (8c):* off in ITs, which call the checker directly |
| gateway rate limit `balances` | 20 burst, 10/s per merchant | *As built (8c):* its own bucket, so polling balances can't use up the `payments` budget. Starting values, not capacity claims |

---

## 6. Flows

### 6.1 Capture → posted → visible in the balance

```mermaid
sequenceDiagram
    autonumber
    participant P as payment-service
    participant K as Kafka
    participant L as ledger-service
    participant DB as ledger_db
    participant M as Merchant
    P->>K: payment.captured (evt_1, pay_A, 125000 INR, test)
    K->>L: payment.captured
    L->>DB: BEGIN
    L->>DB: INSERT processed_events (ledger-service, evt_1)  — new
    L->>DB: find-or-create 3 accounts (+ balance row for the merchant)
    L->>DB: INSERT journal_entries (key payment_capture:pay_A)
    L->>DB: INSERT 3 ledger_lines
    L->>DB: UPDATE account_balances SET balance = balance + 122500 (merchant)
    L->>DB: INSERT outbox ledger.entry_posted
    L->>DB: COMMIT
    L->>K: (relay) ledger.entry_posted
    M->>L: GET /v1/balances (via gateway)
    L-->>M: payable INR 122500
```

### 6.2 Duplicates (exit criterion)

```
t0  evt_1 payment.captured pay_A   → entry E1 posted, balance 122,500
t1  evt_1 delivered again          → inbox: seen → ack, nothing written       duplicate{reason=inbox}
t2  evt_9 payment.captured pay_A   → inbox: new; INSERT journal_entries hits uk_journal_idempotency
    (republished, new id)            → the whole transaction rolls back, then a fresh transaction
                                     records evt_9 in the inbox and acks      duplicate{reason=idempotency_key}
    balance still 122,500, still one entry
```

Why the rollback and a second transaction: after a constraint violation the first transaction is unusable. The inbox row for evt_9 is written again in a new one, so evt_9 isn't re-examined forever.

> **As built (8a, §12.2 items 2–3):** no second transaction is needed: InnoDB rolls back only the failed `INSERT`, so the inbox row stays in the same transaction. And a key collision counts as a duplicate only if currency, mode, merchant and amount match. Otherwise it's a `ConflictingFactException`, which goes to the DLT.

### 6.3 Ledger down for 10 minutes (blueprint §14 F7)

```
t0       ledger-service stops (deploy, crash)
t0..t10  payments keep being captured: payment-service doesn't know or care (§2.6). Merchants'
         balances don't move. Consumer lag grows.
t10      ledger-service starts, consumes the backlog in partition order, posts each capture once
         (the inbox absorbs the events whose offsets weren't committed before the crash)
```

No capture waits for the ledger, and no capture is lost: payment events have 7 days' retention.

---

## 7. Code structure

```
services/ledger-service/
  domain/          Account, AccountType, Direction, JournalEntry (validating), Line, FeeSchedule,
                   PostingRules (pure), AccountCode
  application/     PostingService (one transaction), BalanceQuery, InvariantChecker
  infrastructure/  AccountRepository (find-or-create), JournalEntryRepository, BalanceStore (JDBC),
                   InvariantQueries (JDBC)
  messaging/       PaymentEventsConsumer (filter → inbox → PostingService), LedgerEvents (outbox)
  api/             BalanceController, BalanceDtos
deploy/docker-compose/mysql/init/02-ledger-grants.sql   + Makefile db-grants
libs/paystream-event-contracts: LedgerEntryPostedV1, EventType, Topics.LEDGER_EVENTS, schema v1
libs/paystream-common: IdPrefix.JOURNAL_ENTRY ("jrn")
services/api-gateway: route /v1/balances → ledger-service
```

---

## 8. Test plan

| Level | What | Exit criterion? |
|---|---|---|
| **Property (jqwik)** | random capture facts → entry balances, amounts > 0, fee ≤ amount, fee = 0 ⇒ 2 lines, net + fee = amount; random **sequences** of entries → trial balance 0 per (currency, mode), merchant balance = signed sum of its lines | **Yes: random postings always balance** |
| Unit | `JournalEntry` refuses: 1 line, unbalanced, 0/negative amount, mixed currency, mixed mode; fee rounding table §2.5; account codes | |
| Contract | `ledger.entry_posted` round trip, schema, compatibility, `schemas.lock` | |
| IT (MySQL) | posting writes entry + lines + balance + outbox in one transaction; `ledger_app` **denied** UPDATE/DELETE on journal tables (§2.7); concurrent postings for one merchant → balance exact; concurrent first postings create each account once | |
| IT (Kafka) | **same event twice → one entry; same fact, new event id → one entry**; other `payment.*` types ignored without an inbox row; poison message → DLT | **Yes: duplicate events post once** |
| IT (HTTP) | `GET /v1/balances` per mode; other merchant's balance invisible; JWT user 403 | |
| IT | invariant checker: a hand-inserted unbalanced entry (as root) → gauge 1 | |
| **E2E** `scripts/e2e/phase-08.sh` | Compose: payments through the saga (Phase 7 stack) → balances add up to Σ(captured − fee); ledger killed mid-stream, restarted → every capture posted exactly once; invariant gauges 0 | |

---

## 9. Failure scenarios

| # | Scenario | Behaviour | Test |
|---|---|---|---|
| F8-a | Same `payment.captured` delivered twice | inbox: no-op | IT |
| F8-b | Same capture republished with a new event id | idempotency key: no-op, counted | IT |
| F8-c | ledger_db down | consumer retries in place (transient); lag grows; payments unaffected | IT (connection refused → retry) |
| F8-d | A bug builds an unbalanced entry | `JournalEntry` constructor throws → not transient → DLT, P1 | unit + IT |
| F8-e | Someone runs `UPDATE ledger_lines …` as the app | MySQL refuses (ERROR 1142) | IT |
| F8-f | Someone inserts a bad entry as root | invariant gauge > 0 within 60 s | IT |
| F8-g | ledger-service crashes after commit, before the offset commit | redelivery → inbox no-op | IT (Phase 7 pattern) / E2E kill |
| F8-h | Two captures of one merchant at the same moment | balance row lock serializes them; both posted; balance exact | IT |
| F8-i | A merchant's first two payments posted at once (account doesn't exist yet) | unique `code`; the loser's insert waits, gets a duplicate key, reads the winner's account with a locking read (*as built, §14.2*) | IT (`LedgerGrantsIT`, deterministic race) |
| F8-j | Fee rate changed, then an old event replayed from the DLT | posted at the **new** rate (§2.5). Documented limitation | — |
| F8-k | `payment.captured` for an unsupported currency or a malformed payload | contract validation → DLT | IT |

---

## 10. Learning topics (→ `docs/learning/phase-08-concepts.md`, written with 8c)

Double-entry and why Σdebit = Σcredit makes money conservation checkable · normal balances (why a liability's balance is credits − debits) · immutability and reversal entries vs UPDATE · status vs ledger (process vs money history) · idempotency by business fact vs by message · hot rows and why system accounts keep no running balance · two clocks (effective vs booked) · property-based testing and shrinking · least privilege as an invariant (grants) · eventual consistency of a balance.

---

## 11. Decisions (approved)

| # | Decision | Recommendation |
|---|---|---|
| **P8-1** | New **ledger-service** with its own `ledger_db` (blueprint §6); consumes `payment.captured` only in Phase 8 | **Yes** (§2.1) |
| **P8-2** | Chart: `acquirer_receivable`, `merchant_payable`, `fee_revenue`, one account per (kind, owner, currency, mode); accounts created on first use | **Yes** (§2.2) |
| **P8-3** | **`livemode` is part of every account**; test and live books never mix (blueprint fix) | **Yes** (§2.4) |
| **P8-4** | Posting engine is a pure function; `JournalEntry` can't be built unbalanced; one currency and one mode per entry (no FX) | **Yes** (§2.3) |
| **P8-5** | **The saga still ends at CAPTURED** (no LEDGER step). Missing postings → DLT alert, consumer lag, Phase 9 three-way match (blueprint change) | **Yes** (§2.6) |
| **P8-6** | Fee = one platform rate `fee-rate-bps` (200), half-up on the captured amount, no fee line when 0; rate read at posting time (limitation documented) | **Yes** (§2.5) |
| **P8-7** | Immutability via **grants in the init script** (option A) + `make db-grants` for existing volumes; IT proves ERROR 1142 | **Yes** (§2.7) |
| **P8-8** | Publish `ledger.entry_posted` via outbox (Phase 9 recon needs it); **drop `ledger.posting_failed`** (DLT covers it) | **Yes** (§5.3) |
| **P8-9** | Running balances for merchant accounts only (atomic `balance = balance + ?`); system balances computed from lines (blueprint option a) | **Yes** (§2.9) |
| **P8-10** | Duplicates: inbox **and** `idempotency_key = payment_capture:<payment_id>` UNIQUE | **Yes** (§2.11) |
| **P8-11** | API: `GET /v1/balances` only (API keys, caller's mode). Balance-transaction listing → Phase 12; admin invariants endpoint → metrics + logs now, endpoint with ops tooling | **Yes** (§5.1) |
| **P8-12** | PR split: **8a** service + schema + grants + posting engine + property tests · **8b** consumer + idempotent posting + `ledger.entry_posted` · **8c** balances API + gateway route + invariant checker + E2E + learning doc | **Yes** |

---

## 12. Implementation notes (PR 8a: ledger-service, schema, grants, posting engine)

### 12.1 What was built

| Part | Where | Notes |
|---|---|---|
| Module | `services/ledger-service` (:8084, management :8184), `make run-ledger` | No Kafka yet: nothing posts in a running system until 8b's consumer |
| Domain (pure) | `domain/`: `AccountType` (chart, normal side, running balance or not), `AccountKey` (code incl. mode), `Line`, `JournalEntry`, `FeeSchedule`, `CaptureFact`, `PostingRules` | `JournalEntry` can't be constructed unbalanced, with < 2 lines, mixed currency or mode, or crediting another merchant. Sums use `addExact`: an overflow fails instead of wrapping into a "balanced" entry |
| Fee | `FeeSchedule.feeOn`: `q × bps + round_half_up(r × bps / 10,000)` with `amount = q × 10,000 + r` | Exact half-up without the intermediate product, so no amount up to `Long.MAX_VALUE` overflows |
| Schema | `V1__ledger.sql` | As §4, plus CHECKs on `owner_type` and `normal_balance` values |
| Posting | `PostingService.post` (one transaction), `AccountStore`, `JournalStore` (JDBC) | Header first (duplicate → no-op, nothing else locked), accounts opened in code order, lines batched, balances moved in id order with `balance = balance + ?` |
| Grants | `deploy/docker-compose/mysql/init/02-ledger-grants.sql`, `make db-grants` | §2.7 option A; ADR-0014 updated |
| Property tests | `LedgerPropertyTest` (jqwik 1.10.2) | Exit criterion, §12.3 |

### 12.2 Changes from the design (and why)

1. **JDBC, not JPA.** §3 planned JPA entities with `@Immutable` for accounts and entries. An append-only ledger has no entity state to track: every write is one known `INSERT` (or the atomic balance `UPDATE`), and plain SQL makes it obvious that nothing else is issued, which is exactly what the grants enforce. No Hibernate in this service.
2. **A duplicate doesn't need a second transaction.** §6.2 said the duplicate's transaction rolls back and a fresh one records the inbox row. In InnoDB a duplicate-key error rolls back only the failed **statement**, so the transaction (and, in 8b, its inbox row) stays usable. That's MySQL behaviour (PostgreSQL would abort the whole transaction) and is noted in `JournalStore.insertHeader`.
3. **Same key, different numbers = conflict, not replay (design gap).** §2.11 treated every idempotency-key collision as a duplicate to ignore. But "capture of pay_A for ₹500" arriving after "capture of pay_A for ₹600" was booked is not a replay: one of the two messages is wrong. `PostingService` compares currency, mode, merchant and amount with the booked entry. Equal → `DUPLICATE`. Different → `ConflictingFactException`, which is not transient, so 8b dead-letters it (P1). It's the same idea as Phase 4's request fingerprint (same key, different body → 422).
4. **The ledger checks the currency's shape, not a list.** payment-service decides which currencies are allowed. The ledger books whatever was captured, so it doesn't keep a second list that could drift.
5. **`jrn_` prefix and `ledger.entry_posted` move to 8b**, with the event that needs them. No contract changes in 8a.
6. **MySQL CHECK violations aren't translated by Spring.** Error 3819 arrives as `UncategorizedSQLException`, not `DataIntegrityViolationException`. That matters for 8b's consumer: only an allow-list of transient errors is retried, so this one correctly goes to the DLT. `PostingIT` pins it.
7. **A property test that didn't run.** The first property class, `LedgerProperties`, compiled, and jqwik was on the classpath, but Surefire only runs classes named `*Test`/`*Tests`. The build was green with the exit criterion untested. Renamed to `LedgerPropertyTest`; the evidence below counts its 5 properties.

### 12.3 Evidence

- **Exit criterion 1, "random postings always balance":** `LedgerPropertyTest`, 5 properties, **6,300 generated cases** per run:
  - every capture (amount 1 to 2^53−1, 5 currencies, both modes, fee 0–10,000 bps) gives an entry with Σdebit = Σcredit = amount, every line > 0, fee ≤ amount, the line count right and the merchant credited exactly amount − fee;
  - the fee is the exact value rounded half up: the error is within (−½, +½] of a minor unit, checked with BigInteger;
  - a bigger amount never has a smaller fee;
  - a random history of up to 200 captures: trial balance per (currency, mode), the accounting equation (receivable = payables + fee revenue), and running balances = signed sums of lines;
  - the `JournalEntry` constructor accepts **exactly** the balanced sets of 2+ lines.
- **Exit criterion 2, "duplicate events post once":** the idempotency-key half is `PostingIT.theSameCaptureFromAnotherEventIsBookedOnce` (new event id, same payment → one entry, counted). The inbox half (same event twice) comes with 8b's consumer.
- Unit: `JournalEntryTest` 10, `PostingRulesTest` 14 (incl. the §2.5 rounding table and `Long.MAX_VALUE`).
- `PostingIT` 7, real MySQL:
  - one entry with three lines and a balance;
  - replay vs conflict;
  - test and live accounts kept apart;
  - **40 concurrent captures of one merchant on 8 threads, in a new currency**: balance exact, version 40, each account opened once (0 transient lock failures needed a retry in the recorded run);
  - a seeded random history of 200 postings, checked by SQL: no unbalanced entry, trial balance per (currency, mode), no balance drift, no platform balance rows;
  - CHECK constraints and FK refuse a bad line.
- `LedgerGrantsIT` 5, against the real init scripts: append works; UPDATE/DELETE on history, DDL and other schemas are refused (1142/1044); balances can change; re-running the grants is a no-op.
- **Mutations, each caught:**
  1. Balance check removed from `JournalEntry` → property fails; jqwik **shrinks** to two 1-paisa debits, the smallest unbalanced entry.
  2. `REVOKE` removed from the grants → 2 grants tests fail.
  3. Balance as read-modify-write (`SELECT`, then `SET balance = ?`) → the concurrent test expected 803,600 and got **319,480**: 60% of the money lost to overwritten updates.
- **Full build** `./mvnw clean verify`: **1078 tests, 0 failures** (7d: 1037, +41).
- **On the Compose stack:** `make db-grants` on a pre-Phase-8 volume changed `SHOW GRANTS FOR ledger_app` from `SELECT, INSERT, UPDATE, DELETE ON ledger_db.*` to `SELECT, INSERT` plus the four table grants. `make run-ledger` then gave health UP; Flyway history shows V1 installed by `ledger_migrator`; `DELETE FROM ledger_lines` as `ledger_app` → ERROR 1142.

### 12.4 Known limitations (by design, for later PRs)

- Nothing posts in a running system yet: the `payment.captured` consumer is 8b.
- Each posting looks its accounts up by code (one indexed SELECT each). An in-memory cache must fill only **after commit**, or a rolled-back account would be cached. Not worth it before Phase 15 measures it.
- The fee rate is read at posting time (§2.5, F8-j).
- The account-opening race is handled by the unique key and a retry of transient lock failures. In the recorded run no retry was needed; the retry path itself is the consumer's (8b).

## 13. Implementation notes (PR 8b: consumer, idempotent booking, `ledger.entry_posted`)

### 13.1 What was built

| Part | Where | Notes |
|---|---|---|
| Contract | `paystream-event-contracts`: `events/ledger/` (`LedgerEntryPostedV1`, `LedgerLine`, `LedgerDirection`, `LedgerEntryType`), `EventType.LEDGER_ENTRY_POSTED_V1`, `Topics.LEDGER_EVENTS`; schema + sample in `schemas.lock` | The constructor checks `net + fee = amount`, ≥ 2 lines in one currency, debits = credits = amount, account codes by regex. `entry_type` is an open enum (unknown → `UNKNOWN`) |
| Id prefix | `IdPrefix.JOURNAL_ENTRY` = `jrn` | |
| Migrations | `V2__outbox.sql`, `V3__inbox.sql` | Verbatim copies of the libraries' DDL, pinned by `OutboxConventionsTest` and `InboxMigrationTest` |
| Consumer | `messaging/PaymentEventsListener`, `KafkaConfig`, `LedgerTopics`, `ConsumerProperties` | Group `ledger-service` on `paystream.payment.events.v1`, record ack, 4 threads. Error policy P7-8 unchanged: 3 transient DB exceptions retried forever with backoff (200 ms → 5 s), the rest to `paystream.payment.events.v1.ledger-service.dlt` on the same partition, `paystream.consumer.dlt{group}` |
| Booking | `application/CaptureBooking.book` | One transaction: inbox row → `PostingRules.capture` → `PostingService.post` → outbox row only if `POSTED` |
| Event | `application/LedgerEvents.posted` | fee = Σ `fee_revenue` lines, net = total − fee; causation = the payment event, correlation copied |
| Topics | `ledger-service` provisions `paystream.ledger.events.v1` (6, 7 d) and its DLT (12, 30 d) when `KAFKA_PROVISION_TOPICS=true` | |
| Metrics | `paystream.ledger.posting` (timer), `paystream.ledger.events.skipped{type}`, `paystream.ledger.entries.duplicate{reason=inbox\|idempotency_key}` | + 8a's `entries.posted` and the outbox relay's metrics |

```
t0  payment.captured evt_1 (pay_A, ₹1,250, v4)  → listener: PAYMENT_CAPTURED_V1
t1  BEGIN
      INSERT processed_events (ledger-service, evt_1)        lock 1: the inbox
      INSERT journal_entries … payment_capture:pay_A          lock 2: the idempotency key
      INSERT ledger_lines ×3; UPDATE account_balances +122,500
      INSERT outbox_events ledger.entry_posted (pay_A, v4, causation evt_1)
    COMMIT                                                    all four, or none
t2  offset committed; the relay publishes ledger.entry_posted on paystream.ledger.events.v1
```

### 13.2 Changes from the design (and why)

1. **`ledger.entry_posted` belongs to the payment aggregate (design gap).** §5.3 planned a journal entry as the subject, with `reference_type`/`reference_id`. But the released envelope schema closes `aggregate_type` to `payment | merchant | api_key`, and `AggregateType.fromWireName` throws on anything else; adding `journal_entry` would mean editing a released file (forbidden by `schemas.lock`) or a new envelope version for every event. Treating the event as "the payment's money was booked" fits better anyway: the key (§5.2) was already the payment, consumers (reconciliation, reporting) look things up by payment, and `aggregate_version` = the payment event's version lets them order it against the payment's own events. Rejected: keying by merchant (one hot partition per big merchant) and a `journal_entry` aggregate (needs an envelope change). The journal entry keeps its own id, `jrn_…`, in the payload.
2. **An unknown `payment.captured` version is dead-lettered; other unknown types are skipped.** The design said "skip unknown events". For the ledger, skipping a capture it can't read is silently losing money, so `payment.captured` v2 goes to the DLT (deploy a ledger that knows v2, then replay). An unknown *type* (say a future `payment.disputed`) is not a capture, so it's skipped and counted. Undecodable bytes can't be told apart, so they go to the DLT.
3. **Skip before the inbox.** ~10 event types per payment, 1 booked: the 9 others are acknowledged without a database write. The inbox only records events the ledger acted on.
4. **DLT name** follows the Phase 7 convention `<topic>.<group>.dlt`: `paystream.payment.events.v1.ledger-service.dlt`, provisioned by ledger-service.
5. **ITs run with the consumer and the relay on**, as in production. 8a's `PostingIT` now shares one context (MySQL + Kafka) with `PaymentEventsIT`: tests use their own merchants and payments, so they don't see each other's money.

### 13.3 Evidence

- **Exit criterion 2, "duplicate events post once", both halves now on Kafka** (`PaymentEventsIT`, real MySQL and Kafka):
  - the **same event twice** → one entry, one inbox row, one `ledger.entry_posted` in the outbox, merchant balance 49,000 (₹500 − 2 %);
  - the **same capture under a new event id** → both inbox rows, still one entry and one outbox event (the idempotency key).
- Also in `PaymentEventsIT` (7 tests): a capture is booked and announced with the right numbers, version 4 and causation; the same capture with another amount → DLT, balance unchanged, the conflicting event's inbox row rolled back; another payment event type → no inbox row; garbage bytes and `payment.captured` v2 → DLT, nothing booked; an unknown event type → skipped, and the capture behind it on the partition is booked.
- Unit: `ErrorHandlerTest` 2 (rejected, conflicting and violating events → DLT on the same partition; lock timeout, lost connection and no transaction retried 20× and never dead-lettered), `LedgerEventsTest` 2, `OutboxConventionsTest` 2, `InboxMigrationTest` 1. Contracts: `LedgerContractsTest` 5, `TopicsTest` +1, plus the shared sample/schema/compatibility suites over the new files.
- **Mutation, caught:** writing the outbox event on `DUPLICATE` too → `theSameCaptureUnderANewEventIdIsBookedOnce` fails (2 events, expected 1).
- ledger-service: 36 unit + 19 IT. **Full build** `./mvnw clean verify`: **1108 tests, 0 failures** (8a: 1078, +30).

### 13.4 Known limitations (for 8c and later)

- No balance API, invariant checker or end-to-end run on the Compose stack yet (8c).
- The inbox and outbox tables are purged by the libraries' own jobs (`InboxPurgeJob`, 14 d by default; `OutboxPurgeJob`), on by default here as in the other services. The ledger's own tables are never purged: that's the point of a ledger.
- A DLT'd capture is money not yet booked: the alert is `paystream.consumer.dlt{group=ledger-service}` > 0. Inspecting it follows `docs/runbooks/outbox.md` ("A dead letter appeared"); replaying it is a manual step, still unscripted.

## 14. Implementation notes (PR 8c: balances, invariant checker, E2E)

### 14.1 What was built

| Part | Where | Notes |
|---|---|---|
| Balance API | ledger-service `api/BalanceController`, `application/BalanceQuery`, `infrastructure/BalanceStore` | `GET /v1/balances`: API keys only (`Caller.requireApiKey`), mode from the key. One indexed read of the merchant's `merchant_payable` running balances, ordered by currency. Passport security and RFC 9457 errors from the shared starters |
| Gateway route | `RoutesConfig` route `balances`: `GET /v1/balances` only, PROTECTED, rate limit `balances`; `LEDGER_SERVICE_URL` | Other methods and sub-paths are not routed (404) |
| Invariant checker | `application/InvariantChecker`, `InvariantSchedule` (every 60 s; `paystream.ledger.invariants.*`), `infrastructure/InvariantQueries` | 3 gauges (§2.10), the offenders logged at ERROR (up to 20 per check), `paystream.ledger.invariants.errors` when a run fails |
| Scrape targets | `observability/prometheus/prometheus.yml` | ledger-service `:8184` added, and authorization-service `:8183`, which Phase 7 had left out |
| E2E | `scripts/e2e/phase-08.sh`, `make e2e` (Phase 7's moved to `make e2e-07`) | §14.3 |
| Learning doc | `docs/learning/phase-08-concepts.md` | §10's topics, plus the two lessons of §14.2 |

### 14.2 Changes from the design, and two bugs the E2E found

1. **Bug (8a): opening an account needed a privilege the service doesn't have.** `AccountStore` used `INSERT … ON DUPLICATE KEY UPDATE id = id`. MySQL checks the **UPDATE** privilege for that clause even when nothing is updated, and `ledger_app` has no UPDATE on `accounts` (§2.7, on purpose). Error 1142 arrives as `BadSqlGrammarException`, which isn't on the retry list, so **the first E2E run dead-lettered every capture** and the balance stayed empty. All 19 ledger ITs of 8a and 8b passed: the 14 Spring ITs connect as the Testcontainers user, which can do anything, and the 5 in `LedgerGrantsIT` do connect as `ledger_app`, but with hand-written SQL, not the service's statements.
   - Fix: a plain `INSERT`, and the duplicate key is caught. InnoDB rolls back only that statement, as for the journal header (§12.2 item 2).
   - Test: `LedgerGrantsIT.theServicePostsAsLedgerApp` runs `PostingService` itself as `ledger_app`. Before the fix it failed with exactly the E2E's error.
   - Recovery, for real: the 5 dead-lettered captures of that run were booked later in the E2E, when the consumer group was rewound. That is the "deploy a fixed ledger, then replay" path of §13.2 item 2.
2. **Bug (8a): after losing the account-opening race, the loser could read an old snapshot.** The re-read after the collision was a plain `SELECT`. Under REPEATABLE READ it reads the transaction's snapshot, which can predate the winner's commit. The result was "account neither found nor created", a non-transient error, so the capture went to the DLT. F8-i assumed a deadlock and a retry instead.
   - Fix: the re-read is `SELECT … FOR SHARE`. A locking read sees the latest committed row. In MySQL 8 it needs only SELECT.
   - Test: `LedgerGrantsIT.twoTransactionsOpeningTheSameAccountAgreeOnOne` makes the race deterministic: B takes its snapshot, A opens the account, B blocks on the unique key, A commits. With a plain read it fails with exactly that error.
   - `JournalStore.existing()` (the replay-or-conflict check after a duplicate idempotency key) had the same shape. It worked only because no read happens earlier in the posting transaction. It now uses locking reads too, with its own race test (`aReplayRacingTheOriginalIsRecognisedAsADuplicate`).
3. **The invariant checks run in one read-only REPEATABLE READ transaction.** All three see one snapshot. Otherwise a capture committed between the lines query and the balance query would look like drift: a false page.
4. **An entry with no lines at all counts as unbalanced.** `SUM()` over no rows is NULL, and `NULL <> 0` is not true, so the "Σ ≠ 0" query alone misses it. `COUNT(lines) < 2` catches it. The first version of the test had only a one-line entry and couldn't tell the difference; the mutation below proved that, and the test now has both.
5. **Balances have their own rate-limit bucket** (§5.4), and the gateway routes only `GET`.

### 14.3 Evidence

- **Exit criterion 1, "random postings always balance":** 8a, `LedgerPropertyTest` (6,300 generated cases per run). Unchanged.
- **Exit criterion 2, "duplicate events post once":**
  - ITs: `PaymentEventsIT` (8b) covers the same event twice and the same capture under a new event id.
  - New race test: the replay that collides with the original.
  - **E2E:** the consumer group was rewound to the start of `paystream.payment.events.v1` and the whole topic (289 records) consumed again. This merchant still had 5 entries and the same balance (539,000), and `paystream_ledger_entries_duplicate_total` = 5. Afterwards **each of the 27 CAPTURED payments in the database had exactly one journal entry**.
- **E2E `scripts/e2e/phase-08.sh` on Compose (up-lite, all 6 processes), 34/34 checks passed** (one laptop run; timings incl. polling, not benchmarks):
  - `GET /v1/balances`: new merchant → `[]`; dashboard token 403; no credential 401; POST 404;
  - automatic capture → one entry `receivable DEBIT 125000 = payable CREDIT 122500 + fee CREDIT 2500`, `ledger.entry_posted` published, balance visible 40 ms after CAPTURED was seen;
  - partial manual capture → 50,000 booked, not the 125,000 authorized; a decline → nothing;
  - **ledger killed (`kill -9`)**: 3 payments still CAPTURED (the saga doesn't wait, P8-5); `GET /v1/balances` → 503, not a stale number; after a restart all 3 booked within 41 s (mostly Kafka's 45 s session timeout for the dead consumer), one entry each;
  - invariant gauges 0; 1 paisa added to a balance by hand (as root) → drift gauge 1 within one 2 s interval, the log naming `merchant_payable:mer_…:INR:test`; put back → 0;
  - no dead letters in that run; ledger outbox drained.
- ITs: `BalancesIT` 4 (per-currency sums after Kafka captures, empty list, mode and merchant isolation, 403/401), `InvariantCheckerIT` 3 (clean ledger; one-sided **and empty** entries → unbalanced + trial balance per book; hand-edited balance → drift; gauges back to 0 after repair), `LedgerGrantsIT` +3 (the service as `ledger_app`, two races). Gateway: `ApiKeyGatewayIT` +1 (route, passport, GET only).
- **Mutations, each caught:**
  1. the balance query ignores the mode → `BalancesIT` (a live key saw test money);
  2. no line-count check → `InvariantCheckerIT` (after the test was fixed, §14.2 item 4; the first run of this mutation **survived**);
  3. drift query ignores the lines → all 3 checker tests;
  4. plain re-read after the account collision → the account race test;
  5. plain reads in `existing()` → the replay race test.
- ledger-service: 36 unit + 29 IT. **Full build** `./mvnw clean verify`: **1119 tests, 0 failures** (8b: 1108, +11).

### 14.4 Known limitations (carried to later phases)

- The invariant checker scans everything every 60 s. Fine at this size; a large ledger would check incrementally from a watermark (Phase 15 measures it).
- Gauges and logs exist, but **no alert rule fires on them yet**. Alert rules (blueprint §17) come with Phase 18 ("final dashboards, alerts"). Until then the gauges are visible in Prometheus only.
- Replaying the DLT is a manual step (the E2E rewound the whole consumer group, which is safe only because of the two duplicate locks).
- The fee rate is read at posting time (§2.5, F8-j): a replay after a rate change books the new rate.
- `GET /v1/balances` shows only what the platform owes merchants. Payouts, refunds and settlement (and with them `available` vs `pending`) come with the phases that move that money.

