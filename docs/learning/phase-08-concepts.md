# Phase 8: Concepts (double-entry books, idempotent booking, trusting your own data)

Every lesson has the same shape, so you can connect the idea to its name:

1. **Paystream example**: something that actually happens in our system.
2. **In simple words**: the idea without jargon.
3. **The concept**: the technical name and how it works.
4. **Where in the code**: the file to open.
5. **"Ohh, so this is that"**: one line to remember it by.
6. **Interview answer**: how to say it in 30 seconds.

Design: [`docs/phases/phase-08-ledger.md`](../phases/phase-08-ledger.md) (decisions P8-1..12 in §11; what was built in §12–§14). Background: blueprint §8.3 (ledger rules) and ADR-0014 (database users).

---

## 1. Double-entry: money is never created, only moved

**Paystream example.** Priya pays ₹1,250 and the payment is captured. The ledger writes **one entry with three lines**:

```
acquirer_receivable:INR:test            DEBIT   1,250.00   the bank owes us this
merchant_payable:mer_A:INR:test         CREDIT  1,225.00   we owe the merchant this
fee_revenue:INR:test                    CREDIT     25.00   2 % is ours
                                        ───────────────
                                        Σ DEBIT = Σ CREDIT = 1,250.00
```

**In simple words.** Every rupee that arrives somewhere came from somewhere. Write down both sides every time, and the two columns must always add up to the same number. If they don't, money was invented or lost, and you know it immediately.

**The concept.** **Double-entry bookkeeping**: every journal entry has ≥ 2 lines, and per currency Σdebits = Σcredits. Summed over all entries, the **trial balance** is 0, and the **accounting equation** holds (here: receivable = payables + fee revenue). A single-column "balance" table can't be checked like this: a wrong `UPDATE balance = 500` looks exactly like a right one.

**Where in the code.** `domain/JournalEntry` (refuses to be built unbalanced, with `addExact` so an overflow can't wrap into a "balanced" entry), `domain/PostingRules.capture`, `LedgerPropertyTest`.

**"Ohh, so this is that":** a ledger is a list of money moves that must each sum to zero, and the balance is just their total.

**Interview answer.** "Each capture is one journal entry: debit the acquirer receivable, credit the merchant payable and fee revenue. The domain object can't exist unbalanced, a property test checks thousands of random postings, and a scheduled job re-checks the database, so money conservation is enforced three times, not assumed."

---

## 2. Normal balances: why a liability "grows" with credits

**Paystream example.** `merchant_payable` gets a CREDIT of 1,225.00, and the merchant's balance goes **up** to 1,225.00. `acquirer_receivable` gets a DEBIT, and its balance also goes up.

**In simple words.** "Debit" and "credit" don't mean "minus" and "plus". They mean "left column" and "right column". Each account type has a side where it naturally grows.

**The concept.** **Normal balance**: assets (what's owed to us) are debit-normal; liabilities (what we owe) and revenue are credit-normal. An account's balance is (lines on its normal side) − (lines on the other side). `account_balances.balance` is stored in the normal direction, so a merchant's payable is a positive number.

**Where in the code.** `domain/AccountType` (`normalBalance()`, `signed()`), `Line.balanceEffect`, the drift query in `InvariantQueries`.

**"Ohh, so this is that":** debit and credit are columns; each account knows which column makes it grow.

**Interview answer.** "Merchant payables are liabilities, so they're credit-normal: a capture credits them and the balance rises. Storing balances in the normal direction keeps API numbers positive and makes the drift check a simple signed sum."

---

## 3. Immutable history: fix with a new entry, never an UPDATE

**Paystream example.** Suppose a capture was booked with the wrong fee. We don't edit the lines. We post a **reversal** (the same lines, sides swapped, `reverses_entry_id` pointing at the original) and then the correct entry. `ledger_app` *can't* UPDATE or DELETE `journal_entries` or `ledger_lines`: MySQL answers ERROR 1142.

**In simple words.** A bank statement never erases a line. If something was wrong, there's a new line that cancels it, and anyone can see both.

**The concept.** An **append-only** log keeps every past state reconstructible ("what did we think the balance was on the 3rd?"), which is what auditors and reconciliation need. We enforce it with **database grants**, not code review: the app's user has SELECT and INSERT only, with UPDATE only on `account_balances` (a cache of the lines) and the outbox/inbox tables.

**Where in the code.** `deploy/docker-compose/mysql/init/02-ledger-grants.sql`, `LedgerGrantsIT`, design §2.7–§2.8, ADR-0014.

**"Ohh, so this is that":** history is insert-only, corrections are new history.

**Interview answer.** "Ledger tables are append-only, enforced by MySQL grants so even a bug or a careless engineer with the app's credentials can't rewrite history. Corrections are reversal entries, which keeps an audit trail of the mistake and the fix."

---

## 4. Status vs ledger: the process and the money are different stories

**Paystream example.** `payments.status = CAPTURED` says where the *process* is. The ledger says where the *money* is. A partial capture of ₹500 on a ₹1,250 authorization books **₹500**, the money that moved, not the amount on the payment.

**In simple words.** The order-tracking page tells you the parcel was delivered. The accounts tell you who paid whom how much. You need both, and they answer different questions.

**The concept.** The payment's status is mutable state owned by payment-service; the ledger is an immutable record of value transfers owned by ledger-service. They are joined by the payment id and **eventually consistent**: the ledger books what `payment.captured` says (`amount_captured`), after it happens.

**Where in the code.** `CaptureBooking.book` (reads `amountCaptured`, not `amount`), E2E "partial manual capture" check.

**"Ohh, so this is that":** status is "where are we", the ledger is "who owes whom".

**Interview answer.** "Payment status is a state machine; the ledger is the financial record. The ledger books the captured amount from the event, so a partial capture is booked correctly, and reconciliation (Phase 9) compares the two."

---

## 5. Idempotency by business fact, not only by message

**Paystream example.** The same capture can reach the ledger twice in two ways:

```
t0  evt_1 payment.captured pay_A   → booked, balance 122,500
t1  evt_1 delivered again          → inbox: (ledger-service, evt_1) exists → skip         lock 1
t2  evt_9 payment.captured pay_A   → inbox: new. INSERT journal_entries
    (re-published, new event id)     key payment_capture:pay_A → duplicate key → skip   lock 2
    balance still 122,500, one entry
```

The E2E rewound the consumer group to the start of the topic: 289 records delivered again, 0 new entries.

**In simple words.** "Have I read this letter?" catches the same letter twice. "Have I already paid this invoice?" catches a photocopy of it. You need the second question because copies happen.

**The concept.** The **inbox** deduplicates by *message id*; the **idempotency key** deduplicates by *business fact* (`payment_capture:<payment>`). The key also tells a replay from a **conflict**: same key, different amount → not a duplicate but a contradiction, sent to the DLT. Same idea as Phase 4's request fingerprint.

**Where in the code.** `CaptureBooking` (inbox), `JournalStore.insertHeader` + `PostingService` (key, replay vs conflict), `PaymentEventsIT`.

**"Ohh, so this is that":** dedupe the envelope *and* the meaning.

**Interview answer.** "Two locks: an inbox row per event id, and a unique idempotency key per business fact, both in the posting transaction. A redelivery hits the first, a re-published event the second, and a same-key-different-amount event is treated as a conflict and dead-lettered instead of silently ignored."

---

## 6. Hot rows: why platform accounts have no running balance

**Paystream example.** Every capture on the platform touches `acquirer_receivable:INR:test` and `fee_revenue:INR:test`. If those had a balance row, every posting would `UPDATE` the same two rows and queue behind one lock. Merchants' accounts *do* have a balance row: one merchant's captures are few at a time, and the API reads it.

**In simple words.** One cash register for the whole mall means one queue for the whole mall.

**The concept.** A **hot row** serializes writers on its row lock, so throughput stops scaling with instances. We keep running balances only where they're read often and written moderately (merchant accounts, `UPDATE … SET balance = balance + ?`, atomic, no read-modify-write). Platform balances are computed from lines when needed. Bigger systems shard the hot account into N sub-accounts.

**Where in the code.** `AccountType.keepsRunningBalance()`, `JournalStore.moveBalance` (balances moved in account-id order, so two postings can't deadlock), `PostingIT` 40 concurrent captures. Mutation in 8a: read-modify-write lost 60 % of the money.

**"Ohh, so this is that":** a counter everyone updates is a queue everyone waits in.

**Interview answer.** "Only merchant payables keep a running balance, updated atomically in id order. System accounts would be hot rows touched by every payment, so their balances are derived from lines; at scale they'd be split into sub-accounts."

---

## 7. Two clocks: when money moved vs when we wrote it down

**Paystream example.** The ledger is down for 10 minutes. A capture at 10:00 is booked at 10:11: `effective_at = 10:00` (from `captured_at`), `created_at = 10:11`.

**In simple words.** The date on the receipt vs the day you typed it into your spreadsheet.

**The concept.** **Bitemporal** thinking: *effective time* is when the event happened in the world; *recorded time* is when the system learned it. Reports by day use effective time; "what did we know at 10:05?" uses recorded time. Mixing them makes end-of-day totals change after the fact.

**Where in the code.** `journal_entries.effective_at` / `created_at`, `LedgerEntryPostedV1.effectiveAt`.

**"Ohh, so this is that":** every fact has a "happened" time and a "learned" time.

**Interview answer.** "Entries carry effective time from the capture and recorded time from the ledger, so late bookings land in the right day and we can still audit when we knew."

---

## 8. Property-based testing and shrinking

**Paystream example.** Instead of 10 hand-picked amounts, jqwik generates 6,300 cases per run: amounts from 1 to 2^53 − 1, five currencies, both modes, fees from 0 to 100 %, histories of up to 200 postings. When we removed the balance check on purpose, it failed and **shrank** the counterexample to the smallest one: two 1-paisa debits.

**In simple words.** Instead of checking a few examples, state a rule ("every entry balances") and let the computer hunt for a case that breaks it. When it finds one, it simplifies it until the bug is obvious.

**The concept.** **Property-based testing**: generators + invariants. **Shrinking** reduces a failing input to a minimal one. It's strongest for code with a clear invariant and a large input space, like money arithmetic and rounding.

**Where in the code.** `LedgerPropertyTest` (note the name: a first version called `LedgerProperties` compiled but never ran, because Surefire only runs `*Test`).

**"Ohh, so this is that":** write the law, let the tool look for criminals.

**Interview answer.** "The 'postings always balance' exit criterion is a jqwik property over random captures and histories, including the accounting equation and fee rounding against BigInteger. Shrinking turned a broken build into a two-line counterexample."

---

## 9. Least privilege as an invariant, and test it with the real statements

**Paystream example.** The design took away the app's right to UPDATE `accounts`. In 8a, opening an account used `INSERT … ON DUPLICATE KEY UPDATE id = id`, which MySQL refuses **without the UPDATE privilege** even when nothing changes. All ITs passed, because they connected as an all-powerful test user. The first end-to-end run on Compose dead-lettered every capture:

```
t0  payment.captured → AccountStore: INSERT … ON DUPLICATE KEY UPDATE
t1  MySQL: ERROR 1142 UPDATE command denied … for table 'accounts'
t2  BadSqlGrammarException: not on the retry list → DLT; balance stays []
```

Fix: a plain INSERT plus duplicate-key handling. `LedgerGrantsIT` now runs `PostingService` itself as `ledger_app`. After the fix, rewinding the consumer group booked the 5 parked captures.

**In simple words.** Giving someone fewer keys is only safe if you check that their daily routine never needs the key you took away.

**The concept.** **Least privilege** turns "nobody edits history" into something MySQL enforces. But it couples your SQL to your grants: `ON DUPLICATE KEY UPDATE` needs UPDATE, `REPLACE` needs DELETE, `SELECT … FOR UPDATE` needs UPDATE (or DELETE/LOCK TABLES), `FOR SHARE` needs only SELECT. So tests must run the **service's own statements** as the **restricted user**, and an E2E against the real deployment shape catches what mocks and superusers hide.

**Where in the code.** `AccountStore.idFor`, `LedgerGrantsIT.theServicePostsAsLedgerApp`, ADR-0014 "Lesson from Phase 8c".

**"Ohh, so this is that":** a permission you removed is a test you now owe.

**Interview answer.** "Our ledger user can't update history. We learned the hard way that an upsert needs UPDATE rights: tests as a superuser passed, the E2E dead-lettered everything. We now run the real posting code as the restricted user in an IT, and the DLT plus replay meant no capture was lost."

---

## 10. Snapshot reads vs locking reads (a race we made deterministic)

**Paystream example.** Two first-ever captures of one merchant open the same account at once:

```
B  t0  SELECT …                        B's REPEATABLE READ snapshot starts here
A  t1  INSERT account X (not committed)
B  t2  SELECT account X → not there (snapshot); INSERT X → waits on the unique key
A  t3  COMMIT
B  t4  INSERT fails: duplicate key
B  t5  SELECT X            → plain read: still the t0 snapshot → "not found" → DLT   ✗
       SELECT X FOR SHARE  → locking read: latest committed row → A's X           ✓
```

**In simple words.** A photo of the room doesn't show the person who just walked in. To see who's there *now*, you have to look again with your own eyes.

**The concept.** InnoDB's **consistent (snapshot) reads** show the database as of the transaction's first read: great for stable reports, wrong for "did someone just create this?". **Locking reads** (`FOR SHARE`, `FOR UPDATE`) read the latest committed version and lock it. Use them after losing a uniqueness race. Same reason the invariant checker deliberately uses one snapshot for all three checks: so a commit in between can't look like drift.

**Where in the code.** `AccountStore.idFor`, `JournalStore.existing`, `LedgerGrantsIT` race tests (latches make B take its snapshot first and block on A), `InvariantChecker` (`REPEATABLE_READ`, read-only).

**"Ohh, so this is that":** after a duplicate key, look at the present, not at your snapshot.

**Interview answer.** "After a duplicate-key collision we re-read with FOR SHARE, because a plain read under REPEATABLE READ can return the pre-collision snapshot. We reproduced it deterministically with two transactions and latches; the plain-read version fails the test."

---

## 11. Trust, but check: invariants as metrics

**Paystream example.** Every 60 s ledger-service runs three read-only queries: unbalanced entries, trial balance per (currency, mode), and balances that don't match their lines. In the E2E, adding 1 paisa to a balance by hand set `paystream_ledger_balance_drift_accounts` to 1 within 2 s, and the log named the account. Removing it set the gauge back to 0.

**In simple words.** The rules say nobody can take money out of the till without a receipt. You still count the till every evening.

**The concept.** **Defense in depth**: the domain prevents bad entries, grants prevent edits, CHECK constraints catch bad rows, and an **invariant checker** detects anything that got past all of them (a bug, a manual fix, a bad restore). It reports **gauges** (alert when > 0) and logs the offenders, so a page points at rows. Note `SUM()` over no rows is NULL: an entry with *no* lines needs its own `COUNT < 2` check.

**Where in the code.** `InvariantChecker`, `InvariantQueries`, `InvariantCheckerIT`.

**"Ohh, so this is that":** constraints prevent, checkers detect.

**Interview answer.** "A scheduled, read-only job verifies double-entry, the trial balance and running balances against lines, in one snapshot, and exposes each as a gauge to page on. We test it by corrupting the database on purpose."

---

## 12. A balance is eventually consistent, and says so by failing loudly

**Paystream example.** The capture is visible in `GET /v1/balances` about 40 ms after the payment shows CAPTURED (one laptop run). With the ledger killed, payments still complete. `GET /v1/balances` returns **503**, not a stale number. After the restart, the backlog is booked and the balance catches up.

**In simple words.** The bank app sometimes shows "pending". That's honest. Showing yesterday's number as today's would not be.

**The concept.** The payment write path doesn't wait for the ledger (P8-5: nothing can be compensated after a capture, so waiting would only add latency). The balance is a **read model** updated asynchronously from Kafka. **Consumer lag** is the staleness, a number to monitor (blueprint target p99 < 5 s, which Phase 15 must measure, not assume).

**Where in the code.** `BalanceQuery`, gateway route `balances`, E2E "ledger down" section.

**"Ohh, so this is that":** async means "correct soon", and an error beats a wrong number.

**Interview answer.** "Balances are built asynchronously from capture events, so they lag by the consumer lag, which we monitor. The capture never waits for the ledger; if the ledger is down, the API errors rather than serving a stale balance, and the backlog is booked once, in order, on restart."

---

## Self-check questions

Write your answers as **t0/t1/t2 timelines** where a question asks "what happens".

1. Write the journal entry for a ₹99.99 capture at 2 %. What are the fee and net in paise, and which rounding rule decides them?
2. Why does crediting `merchant_payable` *increase* the merchant's balance? What would its balance be after a refund entry (Phase 9), and on which side would the refund's merchant line be?
3. Someone runs `UPDATE ledger_lines SET amount = 1 WHERE …` as `ledger_app`. What happens? And as root? Which check notices the second case, and how fast?
4. Draw the timeline when ledger-service is killed *after* its database commit but *before* the Kafka offset commit. Which lock stops the double booking?
5. Why can't the platform's `fee_revenue` account keep a running balance row? What would you do at 10× the traffic if you needed one?
6. The grants say `ledger_app` can't UPDATE `accounts`. Name three SQL statements that would quietly need UPDATE or DELETE rights. How would you catch the next one before production?
7. In the account-opening race, why does the losing transaction's plain `SELECT` return nothing even though A committed? Why does `FOR SHARE` fix it, and why doesn't it need the UPDATE privilege?
8. (Design) The invariant checker scans every line every minute. At 50 million lines, what breaks first, and how would a watermark-based incremental check work without missing a corrupted old row?
