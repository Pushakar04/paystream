# Phase 3: Concepts (money, state machines, locking, SQL work queues)

Every lesson has the same shape, so you can connect the idea to its name:

1. **Paystream example**: something that actually happens in our system.
2. **In simple words**: the idea without jargon.
3. **The concept**: the technical name and how it works.
4. **Where in the code**: the file to open.
5. **"Ohh, so this is that"**: one line to remember it by.
6. **Interview answer**: how to say it in 30 seconds.

Read the lessons in order; each one builds on the one before. Paths are relative to `services/payment-service/src/main/java/com/paystream/payment/` unless stated otherwise.

---

## 1. Money is an integer: minor units and currency exponents

**Paystream example.** Acme Shoes charges ₹1,250.00. The request says `"amount": 125000, "currency": "INR"`. A Japanese shop charging ¥1,250 sends `"amount": 1250, "currency": "JPY"`.

**In simple words.** Count money in the smallest coin, so you never need a decimal point. 125000 paise is ₹1,250.00, but yen has no smaller coin, so 1250 means ¥1,250. Integers don't drift: 1 + 1 is exactly 2, forever.

**The concept.**
- `double` is binary floating point. `0.1 + 0.2` is `0.30000000000000004`, because 0.1 has no exact binary form. Add a million such amounts and the ledger is off by paise that nobody can explain.
- **Minor units**: store a `long` of the smallest unit. The **currency exponent** (ISO 4217) says where the decimal point goes: INR 2, USD 2, JPY 0. The exponent lives in `Currency`, never in the amount.
- `BigDecimal` would also be exact, but it's slower and lets someone write `1250.005`. A `long` can't hold half a paisa.
- **Overflow**: `Long.MAX_VALUE` paise is about ₹92 lakh crore, but an unchecked `+` silently wraps to a negative number. `Math.addExact` throws instead.
- Our `Money` refuses negative results and mixing currencies (`INR + USD` throws). An exchange rate has to be an explicit step, never an accident.

**Where in the code.** `domain/Money.java`, `domain/Currency.java`, `domain/MoneyTest.java` (in `src/test`).

**"Ohh, so this is that":** money is a count of coins plus the coin's name.

**Interview answer.** "We store amounts as a `long` of minor units with the currency's ISO 4217 exponent, so arithmetic is exact. `Math.addExact` turns overflow into an error, and the value object rejects negatives and mixed currencies."

---

## 2. Strict JSON: refuse to guess

**Paystream example.** A merchant's buggy client sends `"amount": 12.5`. Jackson's default would quietly turn that into `12`, and we'd create a 12-paise payment for what was meant to be ₹12.50. We return 400 instead, naming the field.

**In simple words.** When the input is ambiguous, a payment API must say "I don't understand", not "I'll assume you meant…". A wrong guess is a wrong charge.

**The concept.**
- **Coercion** is when a library converts types for you: `12.5` → `12`, `"125000"` → `125000`, `1e3` → `1000`. It's convenient for a blog API and dangerous for money. We switch it off for integers.
- **Unknown fields fail** (`FAIL_ON_UNKNOWN_PROPERTIES`). If a client sends `"confirm": true`, it learns now that the field does nothing, instead of believing the payment was confirmed.
- Errors name the **field** but never echo the **value**. The value might be a card number someone pasted into the wrong field.

**Where in the code.** `infrastructure/InfrastructureConfig.java` (`strictJson`), `libs/paystream-web-starter/.../ProblemDetailsExceptionHandler.java`.

**"Ohh, so this is that":** liberal in what you accept is a bad rule for money.

**Interview answer.** "Our payment API turns off type coercion and rejects unknown fields, because a silently rounded amount or an ignored field is a correctness bug. Errors identify the field but never reflect or log the rejected value."

---

## 3. A state machine as data

**Paystream example.** A payment is `CANCELLED`. A bug, or a malicious retry, tries to make it `CAPTURED`. The code refuses before any SQL runs.

**In simple words.** Write down, as a list, every move that's allowed: CREATED → CANCELLED, CREATED → EXPIRED, and so on. Any move that isn't on the list is forbidden. Nobody has to remember the rules, because the list *is* the rules.

**The concept.**
- A **finite state machine** has states (13 `PaymentStatus` values) and transitions (21 legal pairs).
- **As data**: an `EnumMap<PaymentStatus, Set<PaymentStatus>>` instead of `if` chains scattered across services. One place to read, one place to test.
- A **terminal state** is one with no outgoing transitions (`CANCELLED`, `EXPIRED`, `FAILED`, …). `isTerminal()` is derived from the map, so it can't disagree with it.
- **Exhaustive test**: 13 × 13 = 169 pairs. The test lists the 21 legal ones *independently* and checks every pair. A transition added by mistake fails the build.

**Where in the code.** `domain/PaymentStateMachine.java`, `domain/Payment.java` (`transitionTo`), `PaymentStateMachineTest`.

**"Ohh, so this is that":** the allowed moves are a table, and the test is the same table written out a second time.

**Interview answer.** "Payment status is a finite state machine stored as an EnumMap of allowed transitions. The aggregate checks it on every change and appends a history row. A parameterized test covers all 169 pairs against an independently written list."

---

## 4. Aggregates and the status history

**Paystream example.** Support asks: "Why is `pay_01M9…` cancelled, and who did it?" `payment_status_history` answers with `CREATED → CANCELLED`, reason `abandoned`, actor `API_KEY key_…`, at 09:22:16.86.

**In simple words.** The payment and its diary are one unit. You can't change the payment without writing a diary line, because the only way to change it is a method that does both.

**The concept.**
- An **aggregate** is a cluster of objects changed together through one root (`Payment`), with its rules (invariants) enforced inside it. Nobody sets `status` from outside; they call `cancel()` or `expire()`.
- The history table is **append-only** (`@Immutable` entity). Rows are never updated or deleted.
- **Hibernate "bag"**: a `List` with `mappedBy` and no order column. Adding to it doesn't load the existing rows. We proved this with Hibernate statistics (0 collection loads), so the 21st entry doesn't read the first 20.

**Where in the code.** `domain/Payment.java`, `domain/StatusChange.java`, `PaymentRepositoryIT.aStatusChangeBumpsTheVersionAndAppendsHistory`.

**"Ohh, so this is that":** the root object is the only door, and the diary is written at the door.

**Interview answer.** "Payment is an aggregate root: state changes happen only through its methods, which validate against the state machine and append an immutable history entry in the same transaction."

---

## 5. The lost update, and optimistic locking

**Paystream example.** Two requests cancel the same payment at the same moment, one with reason `duplicate` and one with reason `fraudulent`. Without protection, both read CREATED, both write CANCELLED, and the history says it was cancelled twice.

**In simple words.** Everyone gets a ticket number when they read: "this was version 0". When you save, you say "save this, but only if it's still version 0". The first saver wins and the version becomes 1. The second saver's ticket is stale, so their save does nothing, and they have to look again.

**The concept.**
- **Lost update**: two read-modify-write cycles interleave, and one overwrites the other without knowing it existed.
- **Optimistic locking** (`@Version`): Hibernate writes `UPDATE payments SET …, version = 1 WHERE id = ? AND version = 0`. If 0 rows match, someone else got there first, and it throws `ObjectOptimisticLockingFailureException`.
- **Why "optimistic"**: no lock is held while you think. It's cheap when conflicts are rare, which is true for one payment.
- **Retry by re-reading**: `PaymentService.cancel` tries twice. The second try re-reads the payment, sees `CANCELLED`, and the state machine gives a truthful 409. We never retry by blindly re-saving.

**Where in the code.** `domain/Payment.java` (`@Version`), `application/PaymentService.java` (`cancel`), `PaymentRepositoryIT.theSecondWriterOfARaceIsRejected`.

**"Ohh, so this is that":** `WHERE version = ?` is a compare-and-swap done in SQL.

**Interview answer.** "We use a version column. The update includes `WHERE version = ?`, so a concurrent writer updates zero rows and gets an optimistic-lock exception. We retry once by re-reading the aggregate, so the second caller gets a correct business answer instead of a silent overwrite."

---

## 6. Pessimistic locking and `FOR UPDATE SKIP LOCKED`

**Paystream example.** Two payment-service instances run the expiry sweeper every 30 seconds. 60 payments are past `expires_at`. Instance A takes 5, instance B takes a *different* 5, and neither waits for the other. Each payment expires exactly once.

**In simple words.** Think of a pile of jobs on a table. Each worker grabs the top few and puts a hand on them. A second worker doesn't wait for that hand to move; they skip those jobs and grab the next ones.

**The concept.**
- **Pessimistic lock**: `SELECT … FOR UPDATE` locks the rows it returns until the transaction ends. Other writers wait.
- **`SKIP LOCKED`**: instead of waiting, skip rows someone else has locked. This turns a table into a **work queue**: many consumers, no double processing, no waiting.
- **Why not optimistic here?** Two sweepers would read the *same* 100 rows and fight over every one, so most of the work would be wasted. With a batch job, conflicts are certain, not rare.
- **Crash safety**: if a sweeper dies mid-batch, its transaction rolls back and the locks disappear. The next run takes those rows. Expiry can be late, but it is never lost or done twice.

**Where in the code.** `infrastructure/PaymentRepository.java` (`claimExpired`), `application/ExpirySweeper.java`, `ExpirySweeperIT.parallelSweepersExpireEachPaymentExactlyOnce`.

**"Ohh, so this is that":** `SKIP LOCKED` is how you build a job queue out of a plain table.

**Interview answer.** "The sweeper claims batches with `SELECT … FOR UPDATE SKIP LOCKED`, so parallel instances get disjoint rows without blocking each other. Each batch is one transaction, so a crash just releases the rows for the next run."

---

## 7. When the two locks meet: cancel vs. expiry

**Paystream example.** At 10:30:00.000 a payment's `expires_at` passes. At 10:30:00.004 the sweeper locks it and marks it EXPIRED. At 10:30:00.006 the merchant's cancel arrives.

**Timeline (from `ExpirySweeperIT.cancelRacingTheSweeperLosesSafely`):**

| t | Sweeper (pessimistic) | Cancel (optimistic) |
|---|---|---|
| t0 | `SELECT … FOR UPDATE SKIP LOCKED` locks the row (v0) | |
| t1 | `UPDATE … status='EXPIRED', version=1 WHERE id=? AND version=0` (not committed) | |
| t2 | | Reads the last *committed* row: CREATED, v0 (READ COMMITTED doesn't wait for plain reads) |
| t3 | | `UPDATE … status='CANCELLED', version=1 WHERE id=? AND version=0` **blocks** on the sweeper's row lock |
| t4 | COMMIT (row is EXPIRED, v1) | |
| t5 | | Lock released. The UPDATE re-checks its `WHERE` against the new row: version is 1, so **0 rows match** |
| t6 | | Hibernate: 0 rows → `ObjectOptimisticLockingFailureException` → retry re-reads EXPIRED → `cancel()` refuses → **409 INVALID_STATE_TRANSITION, "Payment is EXPIRED…"** |

**In simple words.** The sweeper got there first and held the door. The cancel waited at the door, then found its ticket was out of date, looked again, and told the merchant the truth: it already expired.

**The concept.** The two mechanisms compose: the row lock **serializes** the writers, and the version check **detects** that the second writer's read is stale. Exactly one terminal state, exactly one history row per transition.

**"Ohh, so this is that":** the lock makes them take turns; the version makes the loser notice.

---

## 8. Composite index column order

**Paystream example.** The sweeper's query is `WHERE status = 'CREATED' AND expires_at <= :now ORDER BY expires_at LIMIT 100`. In a year, `payments` has 10 million rows, 9.99 million of them CAPTURED or CANCELLED, and all of those also have an `expires_at` in the past.

**In simple words.** A phone book sorted by (city, surname) lets you open "Pune" and read surnames in order. A phone book sorted by (surname, city) makes you read every "A to M" surname in every city just to find the ones in Pune.

**The concept.**
- A B-tree index on `(a, b)` is sorted by `a`, then by `b` within each `a`.
- **Rule: equality columns first, the range or sort column last.** With `(status, expires_at)`, MySQL jumps to `status = 'CREATED'`, and those rows are already in `expires_at` order. It reads from the oldest and stops after 100 rows. The `ORDER BY` costs nothing, and `FOR UPDATE` touches only the rows it returns.
- With `(expires_at, status)`, the range `expires_at <= now` comes first. It covers almost every row in the table (every old captured payment), and MySQL must scan them and filter out non-CREATED ones. That's millions of index entries read, and briefly locked, to find 100.

**Where in the code.** `src/main/resources/db/migration/V2__payments.sql` (`idx_pay_status_expires`).

**"Ohh, so this is that":** put the column you test with `=` first, and the column you test with `<` or sort by last.

**Interview answer.** "For `WHERE status = ? AND expires_at <= ? ORDER BY expires_at`, the index is `(status, expires_at)`: the equality prefix narrows to one contiguous range that's already sorted, so the scan stops at the LIMIT. Reversed, the range leads and we'd scan every historical row."

---

## 9. CHECK constraints: the second line of defence

**Paystream example.** A future bug in refunds computes `amount_refunded = 130000` on a ₹1,250.00 capture. The Java code should catch it. If it doesn't, MySQL refuses the row with `Check constraint 'chk_pay_refunded' is violated`, and the impossible state is never stored.

**In simple words.** The code is the cashier who checks the math. The database is the safe that physically won't close on a wrong amount. You want both, because cashiers make mistakes.

**The concept.**
- **`CHECK` constraints** (enforced in MySQL since 8.0.16) state invariants about a row: `amount > 0`, `amount_captured <= amount_authorized`, `status IN (…13 values…)`.
- They protect against bugs, hand-written SQL fixes and future services sharing the code, not against users (the API validates users first).
- MySQL reports a violation as error **3819**, which Spring maps to `UncategorizedSQLException`, not `DataIntegrityViolationException`. It's a 500, which is correct: reaching it means *our* code is wrong.

**Where in the code.** `V2__payments.sql`, `PaymentRepositoryIT.checkConstraintsRejectImpossibleRows`.

**"Ohh, so this is that":** validation is for users, and constraints are for our own bugs.

---

## 10. Idempotency-Key: required today, enforced in Phase 4

**Paystream example.** A merchant's server sends `POST /v1/payments`, times out, and retries. Today that creates **two** CREATED payments. That's harmless now, because nothing moves money yet. Once `confirm` exists (Phase 6), two confirmed payments would mean a double charge.

**In simple words.** We already make every client put a "this is attempt #order-1001" label on the request, so their code is ready. The machine that recognises a repeated label arrives in Phase 4.

**The concept.** Requiring the header now means merchants integrate correctly from day one, and Phase 4 changes behaviour without changing the contract. **Hard rule: Phase 4 merges before Phase 6 adds `confirm`.** Shipping a money-moving endpoint without deduplication would be a real double-charge risk.

**Where in the code.** `api/IdempotencyKeys.java`, `docs/phases/phase-03-payment-core.md` §2.6.

**"Ohh, so this is that":** define the contract early, and enforce it before it matters.

---

## Self-check (answer in your own words, as a t0/t1/t2 timeline where it fits)

1. Why is the index `(status, expires_at)` and not `(expires_at, status)`?
2. In the cancel vs. sweeper race, which exact SQL condition makes the cancel lose, and what does the client receive?
3. From Phase 6, `confirm` will check `now >= expires_at` itself instead of trusting `status = 'EXPIRED'`. Why?
4. Why does the sweeper use a pessimistic lock while cancel uses an optimistic one?
5. A teammate proposes storing `amount` as `DECIMAL(19,4)` "to be safe". What do you say?

<details>
<summary>Model answers (try first)</summary>

1. See lesson 8. Equality first, range last: `status = 'CREATED'` selects one contiguous slice already sorted by `expires_at`, so the scan stops at LIMIT 100. Reversed, `expires_at <= now` matches nearly every historical row and they're all scanned and filtered.
2. See lesson 7. `UPDATE payments … WHERE id = ? AND version = 0` matches **0 rows**, because the sweeper committed version 1 while the cancel waited for the lock. Hibernate turns 0 rows into an optimistic-lock exception. The retry re-reads EXPIRED and the client gets **409 `INVALID_STATE_TRANSITION`** naming EXPIRED.
3. The sweeper is periodic (every 30 s) and can be slow or down. Between `expires_at` and the next sweep, the row still says CREATED. If `confirm` trusted the status, a payment ten minutes past its expiry could be charged. **Correctness is enforced where the decision is made; the background job only tidies up the status.**
4. Cancel touches one row and conflicts are rare, so optimistic is cheap. The sweeper processes batches where conflicts between instances are certain, so it claims rows up front and skips other instances' rows instead of wasting work.
5. Decimal is exact, so it's not *wrong*, but it allows fractions of a minor unit (`0.0005` INR) that can't exist, and the scale would differ per currency. A `long` of minor units plus the currency exponent makes invalid amounts unrepresentable.

</details>
