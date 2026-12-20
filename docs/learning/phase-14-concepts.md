# Phase 14: Concepts (breaking the whole system on purpose, and proving the money is still right)

Every lesson has the same shape, so you can connect the idea to its name:

1. **Paystream example**: something that actually happens in our system.
2. **In simple words**: the idea without jargon.
3. **The concept**: the technical name and how it works.
4. **Where in the code**: the file to open.
5. **"Ohh, so this is that"**: one line to remember it by.
6. **Interview answer**: how to say it in 30 seconds.

Design: [`docs/phases/phase-14-failure-testing.md`](../phases/phase-14-failure-testing.md) (decisions P14-1..11 in §11, what was built in §12). Run it: `make e2e-full`, `make e2e-full-selftest`.

---

## 1. Invariants, not examples: "is the money still right?"

**Paystream example.** F10 restarts MySQL while 15 merchants retry their payments. The scenario's own checks say "every key got a 2xx, 15 distinct payments". Then nine questions run that know nothing about F10: does the bank's file agree with payment_db (I1)? Are the books balanced (I2)? Is each capture booked exactly once (I4)? Was every captured payment notified (I8)? And so on.

**In simple words.** An example test checks one answer: "did this request return 202?". An invariant checks a rule that must hold whatever happened: "every rupee the bank captured is booked exactly once". You don't need to predict the bug to catch it.

**The concept.**
- An **invariant** is a property of the whole state that must always hold, such as conservation (debits = credits) or agreement (two systems of record match).
- Example-based checks find the bugs you imagined. Invariants find the ones you didn't. Phase 14's first finding (a commit failure dead-lettering a good event) was found by "is every event accounted for?", not by any scenario check.
- Invariants are only meaningful at **quiescence** (lesson 4), and only if they have been **seen failing** (lesson 5).

**Where in the code.** `scripts/e2e/full/invariants.sh` (I1–I9); `run.sh` runs them after every scenario.

**"Ohh, so this is that":** examples test answers; invariants audit the books.

**Interview answer.** "After each fault scenario we didn't just check the responses. We ran nine global invariants: the bank's file matches our payments, the ledger balances, each capture is booked once, refunds never exceed captures, nothing is stuck in an outbox or a dead-letter topic, the read model matches the source, every captured payment was notified, every service is healthy. They found bugs no scenario was written for."

---

## 2. Count from the source of truth, not from what the client saw

**Paystream example.** I8 first started from the list of payments the client had received an answer for. In F10 a payment can be made while its answer is lost to the MySQL restart, so I8 passed over *zero* payments. Now it counts every captured payment of the merchant in payment_db and compares that with the deliveries.

**In simple words.** To check that everyone who paid got a receipt, look at the till roll, not at the customers who happen to be standing at the counter.

**The concept.** An invariant must be measured from the **system of record**. A view that depends on what one observer saw (client acknowledgements, a log you sampled) has gaps exactly where failures happen. A check that passes "for all of zero items" is a classic silent failure; print the count.

**Where in the code.** `invariants.sh` `inv_I8`; its planted violation "a captured payment nobody acknowledged" in `selftest.sh`.

**"Ohh, so this is that":** audit the till roll, not the queue.

**Interview answer.** "Our notification invariant originally iterated over payments the client had acknowledged. That misses precisely the payments whose response was lost in a crash. We changed it to count from the payments table, and every check now reports how many items it covered, so 'passed on zero' is visible."

---

## 3. Fault injection vs chaos engineering

**Paystream example.** F4 stops every Kafka broker for exactly 60 s at a known moment; F12 flips the bank to "503 for everything" with one HTTP call. Each scenario knows what it broke, when, and what must be true afterwards.

**In simple words.** Fault injection is a fire drill with a script: "at 10:00 the alarm rings in room 3". Chaos engineering is pulling random alarms in production to see what you didn't plan for.

**The concept.**
- **Fault injection**: a chosen fault, at a chosen time, with expected behaviour written down. Deterministic, repeatable, runs in CI.
- **Chaos engineering**: random faults in a steady-state system (usually production), watching a business metric. It finds unknown unknowns, but it needs mature observability and a safe blast radius.
- Phase 14 is fault injection on purpose (P14-2). Chaos engineering needs production and SLOs (Phases 16–17).

**Where in the code.** `scripts/e2e/full/scenarios/f01…f12`; the simulator's `/_sim/outage` and `/_sim/stats` (`AcquirerController`, `Stats`).

**"Ohh, so this is that":** fire drill with a script vs random alarms.

**Interview answer.** "We did deterministic fault injection: each of twelve scenarios injects one named fault, such as Kafka down 60 s, MySQL restart, bank 503s, a poison message or duplicates, and asserts behaviour plus global invariants. Chaos engineering is the next step once you have production SLOs; you can't run it without knowing what 'healthy' looks like."

---

## 4. Quiescence: when is a distributed system "done"?

**Paystream example.** After F7 the ledger is started again. Checking the books immediately would fail: the ledger is still reading the captures that waited in Kafka. `quiesce` waits until no payment is between states, no refund is pending, every outbox is drained, every consumer group's lag is 0 and no webhook delivery is pending. Only then do the invariants run.

**In simple words.** Don't count the money while people are still carrying it to the vault.

**The concept.** In an eventually consistent system, invariants hold at **quiescence** (no work in flight), not at every instant. You need an explicit, observable definition of "nothing in flight": outbox rows, consumer lag, scheduled retries, pending sagas. A test that sleeps a fixed time instead is either slow or flaky.

**Where in the code.** `invariants.sh` `quiescent` / `quiesce`; F6 waits for lag 0 so that "unchanged" means "consumed and ignored", not "never received".

**"Ohh, so this is that":** count the vault when the carriers stop moving.

**Interview answer.** "Our invariants run only once the system is quiescent, which we define observably: outboxes drained, consumer lag zero, no transitional payment states, no pending deliveries. Fixed sleeps are either too long or too short; waiting on a condition is neither."

---

## 5. A checker that has never failed proves nothing

**Paystream example.** Before trusting I1–I9, `selftest.sh` builds throwaway schemas, plants 23 violations (a duplicate capture, an unbalanced journal, a DEAD webhook, a missing read-model row…) and requires each invariant to fail and name the offender. Then 7 deliberate bugs were put into the checker itself, and the self-test caught all 7.

**In simple words.** Test the smoke alarm with smoke before you trust its silence.

**The concept.** A test suite is code too. **Mutation testing** changes the code under test and expects a test to fail; a surviving mutant means a blind spot. For a checker, plant the violation and expect it to be reported. The same applies to tooling: under `set -o pipefail`, `producer | grep -q` can return failure when grep stops early and the producer dies of SIGPIPE. Under `!` that's a **false pass**. We found exactly that in F12's wait and fixed it in every script.

**Where in the code.** `scripts/e2e/full/selftest.sh`; the pipefail note in `stack.sh` (`is_up`).

**"Ohh, so this is that":** test the alarm with smoke.

**Interview answer.** "Every invariant has a planted-violation test, and we ran mutants against the checker itself. A green check you've never seen red might be checking nothing. We also caught a false pass in our own shell tooling: `!` over a pipeline with `grep -q` under `pipefail`."

---

## 6. Local rejection is not remote failure (the F12 finding)

**Paystream example.** After a bank outage ten inquiries fell due in the same second. authorization-service's inquiry bulkhead admits 2; it refused the rest **locally** (`bulkhead_full`), and earlier ones hit the open status breaker (`short_circuited`). Those inquiries never reached the bank, yet each one used up a step of the 2 s → 10 s → 60 s → 5 m backoff. Two payments slid to the 5-minute step, one took 27 minutes to resolve. Fix (P14-11): a never-sent inquiry is asked again after 5 s ±50 % and spends no step, at most 30 times. Result: every payment resolved within 115 s.

**In simple words.** "I couldn't get through to ask" is not "I asked and got no answer". Don't count a busy signal as a failed conversation.

**The concept.**
- A **retry budget** (backoff steps, max attempts) exists to limit how often you bother the remote system. Rejections by your *own* guards (bulkhead, circuit breaker, rate limiter) didn't bother it, so they shouldn't spend that budget.
- They still need a **bound**, or a permanently open breaker means retrying forever and never escalating.
- **Jitter** breaks synchronized retries (a "thundering herd"): things that failed together otherwise retry together and fail together again.

**Where in the code.** `PaymentSaga.stillUnknown`, `neverSent`, `notSentDelay`; `RefundProcess.unknown`; `V10__inquiry_not_sent.sql`; `paystream.saga.inquiry-not-sent`.

**"Ohh, so this is that":** a busy signal isn't a failed call.

**Interview answer.** "Our failure suite found that inquiries refused by our own bulkhead or breaker consumed backoff steps as if the bank had failed. After an outage, some payments took 27 minutes to resolve instead of about 90 seconds. We now treat locally-rejected attempts separately: a short jittered retry that doesn't spend the budget, with a cap so a dead dependency still escalates. Resolution dropped to under two minutes."

---

## 7. What a crash really leaves behind (kill -9 and Kafka groups)

**Paystream example.** F3 commits a payment with the outbox relay off, then `kill -9`s payment-service. Restarted, it publishes the events; but the bank's answer takes about 76 s to come back. Timeline: at t0 the process dies without leaving its consumer groups. At t1 the new instance starts and joins. Until t2 = t0 + 45 s (`session.timeout.ms`), Kafka still assigns the partitions to the dead member, and the answer waits in the topic. Nothing is lost.

**In simple words.** If someone leaves without handing in their keys, the office waits a fixed time before giving the keys to the next person.

**The concept.**
- A **graceful** shutdown leaves the group at once (Phase 11). A **crash** is only detected by missed heartbeats, after the session timeout.
- The **outbox** guarantees that what was committed is published eventually; the **consumer group** guarantees that it is processed once someone owns the partition. Recovery time is the sum of both.
- Lowering the session timeout speeds this up but causes false evictions under GC pauses; it's a trade-off, not a free win.

**Where in the code.** `scenarios/f03-crash-before-publish.sh` (the comment by the 120 s wait).

**"Ohh, so this is that":** a crash doesn't hand in its keys; the timeout takes them back.

**Interview answer.** "After a hard kill, our recovery time was dominated by Kafka's session timeout, not our code: the dead consumer kept its partitions for 45 seconds. The outbox guarantees the events get published, and the group guarantees they get processed once reassigned, so nothing is lost, only delayed. We documented the bound instead of hiding it with a longer sleep."

---

## 8. Compressed time, and its blind spots

**Paystream example.** The real webhook retry schedule spans 72 hours, and payment-service sheds confirms after 5 minutes of stuck outbox. The suite uses `1s,2s,2s` and 20 s. Every report prints these values.

**In simple words.** A crash-test dummy at 60 km/h tells you a lot about 60 km/h, and nothing about metal fatigue after 10 years.

**The concept.** Timers are configuration, so tests can shrink them and exercise the same code paths. What they *don't* test: behaviour that depends on real durations, such as clock drift, token expiry mid-retry, or a 72-hour backlog. Name those blind spots instead of implying coverage.

**Where in the code.** `stack.sh` (`PAYMENT_ARGS`, notification arguments); the report's "Timers" row and "Limits" section.

**"Ohh, so this is that":** a short test track says nothing about long trips.

**Interview answer.** "We compressed timers through configuration, never code branches, so the production logic runs unchanged. The report states every compressed value and the effects it can't show, for example 72-hour backlogs and real failover timing, which are left to the AWS drills."

---

## 9. Where full-stack tests belong in the pyramid

**Paystream example.** Paystream has about 1,800 unit and integration tests that run in minutes, and twelve full-stack scenarios that need eleven JVMs and take about 15 minutes. The full-stack suite runs weekly, manually, and on PRs only while it stays under 25 minutes (P14-6).

**In simple words.** Check each brick in the factory; drive the whole car around the track only occasionally.

**The concept.** The **test pyramid**: many fast, isolated tests at the bottom; few slow, broad ones at the top. Full-stack tests catch integration failures nothing else can (the passport key that differed between gateways, the herd of inquiries). But they are slow and harder to debug, so they stay few, they focus on cross-service properties, and each finding is pushed *down* into a unit test (P14-11's tests are unit tests).

**Where in the code.** `.github/workflows/full-stack.yml` vs `ci.yml`.

**"Ohh, so this is that":** test bricks often, the whole car rarely.

**Interview answer.** "Twelve full-stack scenarios sit on top of about 1,800 unit and integration tests. They're expensive, so each one targets a cross-service failure, and when one finds a bug we reproduce it as a unit test before fixing. The bottom of the pyramid then guards it on every commit."

---

## Self-check

1. F10 passes its own checks, but I8 reports "0 captured payments". What is wrong, and with which part?
2. Why must the invariants wait for consumer lag 0, and what would F6 prove without that wait?
3. A circuit breaker is open for 30 s and a payment's next inquiry is in 2 s. Before P14-11, what happened to its budget? After?
4. Why is the never-sent retry jittered, and why is it bounded?
5. `! cmd | grep -q x` passes under `set -o pipefail` even when `x` is present. Why?
6. After `kill -9`, what decides how long the bank's answer waits, and why not just lower it?
