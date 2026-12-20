# Phase 14: Integration & failure testing (the whole system, broken on purpose, and still correct)

| | |
|---|---|
| **Status** | **Complete**: design #51, first finding fixed #52, 14a #53, second finding fixed #54 (P14-11), 14b #55: F5–F8, F11, F12, CI job (§12.5). **Exit criterion met: 12/12 green on two consecutive runs.** Decisions P14-1..10 (§11) taken with the recommended option under the standing instruction to continue autonomously; each can be overruled |
| **Branch** | `phase/14-failure-testing` (design), then `phase/14a-full-stack-suite`, `phase/14b-remaining-scenarios` |
| **Blueprint sections** | §2.2 NFR "Correctness", §2.4 failure scenarios F1–F12, §19.2 row 14 |
| **Exit criteria (blueprint §19.2)** | "All 10 scenarios automated and green". **Corrected (§2.1): §2.4 lists twelve (F1–F12); all twelve**, on one full stack, each followed by the global invariant check, green on two consecutive runs |
| **Planned PRs** | **14a** the suite: stack start/stop for all nine services, shared library, global invariants, report; scenarios F1, F2, F3, F4, F9, F10 · **14b** F5, F6, F7, F8, F11, F12 (simulator outage switch), CI job, learning doc, docs |
| **Headline challenges** | (1) **"10 scenarios" is twelve** (§2.1). (2) **Every scenario is already tested, but never with everything running at once**, and never followed by one question: *is the money still right?* (§2.2). (3) **MySQL failover can't happen on a laptop** (§2.6). (4) **Time has to be compressed** (72 h webhook schedule, 5 min shedding threshold) without testing a different system (§2.5) |

---

## 1. Business problem

Each phase proved its own feature under its own faults: idempotency with Redis down (Phase 4), the outbox with Kafka down (6), the saga with the bank timing out (7), the ledger down during captures (8), webhooks to a dead receiver (10), the bank down and a deploy (11). Each of those checks started **only the services it needed**, broke **one thing**, and checked **its own result**.

Production is not like that. Nine services run at once. One fault (Kafka down) touches all of them: payments, ledger, notifications, reporting and the gateway's revocation consumer. The business question isn't "did the outbox drain?"; it's **"after this went wrong, is every payment where it should be, is every rupee accounted for exactly once, and did every merchant hear about it?"**

- **Paystream example.** At 11:00 Kafka is down for two minutes. Payment-service keeps accepting payments (outbox). But does the ledger book each capture exactly once when Kafka returns? Does reporting show the same totals as payment-service? Does each merchant's webhook arrive? Does the gateway still revoke keys? Today each of those is checked in a different script, on a different day, with different services running.
- **In simple words.** Fire drills were done room by room. Now we pull the alarm with everyone in the building, and count heads afterwards.
- **The concept.** **System-level fault injection with global invariants.** One full stack, a fault per scenario, and after every scenario the same invariant check over every service's data.
- **Ohh, so this is that.** It's the blueprint's correctness NFR (0 duplicate captures, 0 unbalanced entries, 0 lost acknowledged payments), turned into a check that runs after every fault.

### 1.1 What Phase 14 delivers

- `scripts/e2e/full/`: one suite that starts **all nine services** (plus the webhook sample receiver) against Compose, runs the twelve scenarios F1–F12, and runs the **global invariants** (§2.3) after each.
- A **report** per run (markdown + JSON): environment specs, commit, per-scenario result and duration, invariant results. It's the evidence for the exit criterion.
- A small **simulator** addition: an outage switch where every operation answers 503 (F12 needs a bank that answers badly, not one that is gone), and call counters.
- A **CI job** that runs the suite (§2.8).
- `docs/learning/phase-14-concepts.md`.

---

## 2. System design

### 2.1 Challenge: "all 10 scenarios" — there are twelve

Blueprint §19.2 says "chaos scenarios for all 10 flows" and "all 10 scenarios automated and green". The blueprint's own failure list (§2.4) has **twelve** entries, F1–F12, and none of them is optional: F11 (poison message) and F12 (retry storm) are among the most common production incidents. "10" was written before §2.4 grew. **Correction: the exit criterion covers F1–F12.** The blueprint row is updated in this PR.

### 2.2 What already exists, and what's missing

| # | Failure (blueprint §2.4) | Already tested in | Missing |
|---|---|---|---|
| F1 | Merchant retries the same request | Phase 4 E2E, `IdempotencyIT` | with the whole saga running behind it |
| F2 | Two identical requests at once, **different instances** | Phase 4 E2E: 20 at once, **one** instance | two gateway + payment-service instances |
| F3 | Crash after commit, before publish | Phase 6 E2E (kill -9, relay off) | the payment then goes all the way: captured, booked, notified, reported |
| F4 | Kafka down for minutes | Phase 6, 11 E2E | every consumer catching up, checked by invariants |
| F5 | Acquirer timeout, outcome unknown | Phase 7 E2E (`tok_timeout_then_success`) | "never re-authorize with a new id" checked against the bank's own call log |
| F6 | Duplicate or out-of-order event | Phase 8 E2E (replay to ledger), unit tests | duplicates to **every** consumer at once (ledger, notification, reporting); an older revision after a newer one |
| F7 | Ledger posting fails after capture | Phase 8 E2E (ledger down) | the capture is never compensated; booked once; invariants |
| F8 | Webhook endpoint down for hours | Phase 10 E2E (compressed schedule) | in the full system, during other traffic |
| F9 | Redis down | Phase 4 E2E (idempotency), Phase 11 ITs (rate-limit fallback) | both at once, on the real gateway |
| F10 | MySQL primary failover | Phase 11 ITs (DB unavailable → 503) | the real MySQL restarted under traffic; clients retry with the same key (§2.6) |
| F11 | Poison message | Phase 6, 7 ITs (DLT) | a real malformed record on a real topic; the partition keeps moving |
| F12 | Retry storm against a degraded acquirer | Phase 11 E2E: bank **stopped** (connection refused) | a bank that **answers 503**; the breaker cuts the call rate, measured at the bank |

**First finding, before any Phase 14 code (PR #52).** This design PR's own CI went red on `LedgerFaultIT`. The cause was a timing race in the test: the reset could fire before the consumer had its partitions. Fixing the same race in `ReportingFaultIT` exposed a real bug in every consumer. When the database connection breaks **during COMMIT**, Spring throws the failed *rollback* with no trace of the commit failure, and the classifier dead-lettered a good event (seen: a ledger event missing between offsets 1 and 3). Fixed in `TemporaryFailures`, test first. It's exactly the kind of failure this phase exists for: each component "worked" in its own tests, and only the question "is every event accounted for?" found it.

**Second finding, from F12 (PR 14b's first run).** After a bank outage the first unknown payments' inquiries all fell due within a second. authorization-service refused most of them **locally**: its inquiry bulkhead admits 2 at a time (P11-5), and before that its status breaker was open. Such an inquiry never reaches the bank, yet each one spent a step of the inquiry backoff (2 s, 10 s, 60 s, 5 m). In the run, 2 of 10 payments waited for the 5-minute step; if that one is refused too, the payment goes STUCK and only the end-of-day file resolves it. No money was at risk, since the bank is only ever asked and never charged again, but resolution slipped from about 75 s to minutes or a day, right after an outage. **Fix (P14-11, its own PR, test first):** an inquiry answered `acquirer_unreachable` (for an inquiry, exactly "not sent") spends no step. It is asked again after 5 s ±50 % jitter, which also spreads the herd, at most 30 times per inquiry phase; past that it counts as a try, so a status API that stays unreachable still ends STUCK and reaches a person.

The existing phase scripts stay as they are: they're each phase's evidence, and rewriting them would change what was proven (P14-9).

### 2.3 Global invariants: the question after every scenario

After every scenario, once the system is quiet again, the suite checks:

| # | Invariant | How it's checked |
|---|---|---|
| I1 | **No duplicate capture**: per payment at most one successful capture at the bank; captured ≤ authorized | payment_db + the simulator's per-request call log |
| I2 | **Every journal entry balances**; balances match their lines | ledger-service's own `InvariantChecker` (gauges = 0), run every 5 s in the suite |
| I3 | **No lost acknowledged payment**: every payment the suite got 201/202 for exists, and every confirmed one reaches a terminal state (or `AUTHORIZED` for MANUAL) | suite's own log of acknowledged ids vs payment_db |
| I4 | **Ledger agrees with payments**: per suite merchant, captured − refunded in payment_db = the ledger's merchant balance movement | payment_db vs ledger_db |
| I5 | Refunded ≤ captured, per payment | payment_db |
| I6 | **Nothing stuck in transit**: no unpublished outbox row older than 30 s in any service; dead-letter topics hold only what a scenario planted | each service's `outbox_events`; DLT offsets before/after |
| I7 | **Reporting agrees**: projection verify reports 0 differences | reporting `/actuator/projections` (operator token) |
| I8 | **Merchants were told**: every captured payment of the webhook merchant has a SUCCEEDED delivery | notification_db |
| I9 | **Everything healthy again** without a manual restart (except what the scenario restarted on purpose) | every `/actuator/health` |

The checks read the databases as root, read-only, through `docker exec` (like the Phase 13 grant checks). The ledger check reuses the product's own checker rather than repeating its SQL in bash.

### 2.4 One stack, scenarios in order

```mermaid
flowchart LR
  subgraph suite["scripts/e2e/full/run.sh"]
    S[stack.sh: start 9 services + receiver] --> L{{for each scenario}}
    L --> F[scenario fN.sh: inject fault, drive traffic, restore]
    F --> Q[quiesce: outboxes drained, consumers caught up]
    Q --> I[invariants.sh: I1..I9]
    I --> L
    L --> R[report: var/e2e-report/&lt;time&gt;/report.md + .json]
  end
  S -.-> C[(Compose: MySQL, Kafka, Redis)]
```

- **One stack for all scenarios** (P14-3): it's what production looks like, and it's ~2 minutes of start-up paid once. Each scenario restores what it broke in a `trap`, even if a check fails, so later scenarios start healthy. I9 catches a scenario that didn't.
- **A fresh merchant per scenario**, so the invariants of one scenario can be read on its own data, while still checking global properties (I2, I6, I7) over everything.
- `run.sh F3 F7` runs selected scenarios; `run.sh` runs all twelve.

### 2.5 Compressed time, stated openly

Some timers are hours in production. The suite starts services with shorter values, passed as command-line arguments (nothing changes in `application.yml`):

| Timer | Production | Suite |
|---|---|---|
| Webhook retry schedule | up to 72 h, 11 attempts | `1s,2s,2s` (4 attempts) |
| Outbox shedding threshold (confirms refused) | 5 min | 20 s |
| Saga timeout sweep / inquiry delays | seconds to minutes | short, as in the Phase 7 E2E |
| Ledger invariant run | every few minutes | 5 s |
| Breaker windows | production values | short, as in the Phase 11 E2E |

**What this tests:** the same code paths and state transitions. **What it doesn't:** behaviour that only shows at the real durations (connection pools idling out over hours, clock drift). That's named in the report.

### 2.6 Challenge: MySQL failover on one machine

F10 asks for "MySQL primary failover: brief write unavailability; clients retry with the same idempotency key". Multi-AZ failover needs two database hosts and DNS that moves: AWS RDS, Phase 17. What one machine can do: **restart the MySQL container under traffic** (`docker restart`: 10–30 s of refused connections, then the same data). That tests what the *services* must do (fail fast with 503 + `Retry-After`, reconnect without a restart, no duplicate on client retry). It doesn't test DNS failover or a replica that is slightly behind. **The real drill is Phase 17** (the restore drill is already an exit criterion there). The report says "restart, not failover".

### 2.7 Two instances for F2

The blueprint's F2 is "two identical requests arrive simultaneously **on different instances**". Locally the gateway has one payment-service URL. The suite starts a **second gateway (port 8070) pointed at a second payment-service (port 8092)**. Both share MySQL and Redis, and requests are split between the two gateways. That's the real race: two JVMs, one database, one idempotency key.

### 2.8 CI

The suite is only "automated" if something runs it without a person. A GitHub-hosted runner (4 vCPU, 16 GB) can hold Compose (lite: 1 broker) plus 11 JVMs if each heap is capped. **Decision P14-6:** a `full-stack` workflow, on `workflow_dispatch`, weekly on `main`, and on PRs to `main`, **if** the suite runs in under 25 minutes there. Measured in 14b; if it's slower, PRs drop out and it stays weekly + manual. Recorded either way.

### 2.9 What Phase 14 deliberately doesn't do

- **Load.** Faults at low traffic here; faults under load are Phase 15's.
- **Network partitions between services** (Toxiproxy on every link). Phase 11's fault ITs cover the links that matter; a partition matrix on the full stack would multiply the run time for little new information.
- **Random chaos** (kill something at a random moment). Scenarios are deterministic so a failure can be reproduced. Each one names its fault and its timing.

---

## 3. Technology choices

| Need | Choice | Why |
|---|---|---|
| The suite | **bash + curl + docker**, like every phase E2E (P14-2) | Runs where the user runs (Git Bash on Windows, Linux, macOS, CI); no new tool. Alternative: JUnit with every service in Testcontainers (would need images: Phase 16) |
| Kafka faults (F6, F11) | `kafka-console-producer` / `kafka-console-consumer` inside the broker container | Already in the image; a real record on a real topic |
| Report | markdown + JSON written by the suite into `var/` (git-ignored) | Human-readable evidence + machine-readable for CI |
| Degraded bank | simulator `/_sim/outage` (every operation 503) + `/_sim/stats` (calls per operation) | A test tool, not product code; the existing `/_sim/*` pattern |

No new dependency in any service.

---

## 4. Database design

None. The suite only reads.

## 5. Contracts

Simulator test endpoints only (not part of the public API, same as the existing `/_sim/*`):

```
POST /_sim/outage   {"enabled": true}   → every /authorize, /capture, /void, /refund, /status answers 503
GET  /_sim/stats                        → {"authorize": n, "capture": n, "void": n, "refund": n, "status": n, "rejected_503": n}
POST /_sim/reset                        → also clears the outage switch and the counters
```

Suite report (`var/e2e-report/<UTC time>/report.json`):

```json
{"commit":"beb84b5","started_at":"…","environment":{"os":"…","cpus":4,"memory_gb":15,"docker":"…","java":"21.0.13"},
 "scenarios":[{"id":"F3","result":"pass","seconds":41,"checks":12,"invariants":{"I1":"pass","I2":"pass",…}}]}
```

---

## 6. Scenario specifications

Each scenario: **fault → traffic → expected behaviour → restore**, then I1–I9.

| # | Fault | Traffic and checks |
|---|---|---|
| F1 | Client retries | Same `Idempotency-Key` + body ×3, one during the saga → same payment id, same status code; different body → 422 `IDEMPOTENCY_KEY_REUSED`; one capture at the bank |
| F2 | Race on two instances | 20 identical creates at the same instant, 10 to each gateway → exactly 1 payment; the rest are the replayed 201 or `409 REQUEST_IN_PROGRESS`; then confirm → one authorization at the bank |
| F3 | kill -9 after commit, before publish | payment-service A restarted with its relay off; create + confirm (202, committed); kill -9; start normally → the payment reaches CAPTURED, is booked, its webhook delivered, its report row present |
| F4 | Kafka down 60 s | Creates answer 201 throughout (they never shed); confirms answer 202 until the oldest unpublished outbox row passes the suite's 20 s threshold, then 503 + `Retry-After`; payments stay PENDING. After recovery: every accepted payment captured, booked, notified, reported; the refused confirms succeed on retry |
| F5 | Bank times out | `tok_timeout_then_success` → UNKNOWN → inquiry → CAPTURED; the bank's call log shows **one** authorize request id for the payment, no second one |
| F6 | Duplicates / out of order | Every event of a captured payment published again to its topic (copied from Kafka) → ledger posts once, one webhook delivery per event, reporting unchanged; an older revision published after the newer one → reporting row unchanged |
| F7 | Ledger down during captures | ledger-service stopped; 5 payments captured; started → each booked exactly once; no payment cancelled or refunded to "compensate" |
| F8 | Receiver down | Sample receiver stopped; payments captured → attempts follow `1s,2s,2s`, then DEAD; receiver started; redelivery → SUCCEEDED, signature valid |
| F9 | Redis down | 10 identical creates at once → exactly 1 payment (DB idempotency); login rate limit still enforced (local buckets); Redis back → normal |
| F10 | MySQL restarted under traffic | A client loop creates with fixed keys, retrying each key until 2xx; MySQL restarted mid-loop → every key ends with exactly one payment; services healthy without restart; 503s during the gap carry `Retry-After` |
| F11 | Poison message | A malformed record on `paystream.payment.events.v1` → each consumer dead-letters it after its bounded retries; a real payment published after it is still booked, notified and reported |
| F12 | Bank answers 503 | `/_sim/outage` on; 20 confirms → the acquirer breaker opens; the bank's call rate falls (measured with `/_sim/stats`); no payment gets a second authorization id; outage off → the breaker closes, payments complete or end in a stated state |

---

## 7. Code structure

```
scripts/e2e/full/
  run.sh             entry point: run.sh [F1 F2 …]; restores what a scenario broke, then I1..I9
  lib.sh             shared helpers (call, check, sql, hexid, kafka, docker_stop/start, wait_until)
  stack.sh           start/stop the nine services + receiver (+ second gateway/payment for F2)
  PassportKey.java   one LOCAL-ONLY passport signing key per run, shared by both gateways (§12.3)
  invariants.sh      I1..I9, plus quiescence (when is the system "done"?)
  selftest.sh        T14-b: every invariant against planted violations in throwaway schemas
  report.sh          report.md + report.json under var/e2e-report/<run>/
  scenarios/f01-retries.sh … f12-…
simulators/acquirer-simulator/…/AcquirerController   /_sim/outage, /_sim/stats (14b)
.github/workflows/full-stack.yml                       (14b)
```

---

## 8. Test plan

| # | What | Expected | PR |
|---|---|---|---|
| T14-a | Suite on a fresh Compose volume, all scenarios | 12/12 pass, every invariant pass, twice in a row | 14a (6), 14b (12) |
| T14-b | **The invariants can fail** (otherwise "pass" means nothing): each invariant run against a planted violation (an unbalanced journal row, an extra capture row, an unpublished outbox row, a stuck payment, a reporting row changed) in a throwaway database | each one reports FAIL naming the offender | 14a |
| T14-c | A scenario that breaks something and fails a check still restores the stack (trap) | the next scenario starts healthy (I9) | 14a |
| T14-d | Simulator `/_sim/outage` and `/_sim/stats` | unit/IT tests in the simulator | 14b |
| T14-e | CI job | green; duration recorded | 14b |

The "invariants can fail" test (T14-b) is the most important one here. A checker that is never seen failing proves nothing: the same lesson as the OSV self-check in Phase 13.

---

## 9. Failure scenarios and limits

| Limit | Consequence | Where it's covered instead |
|---|---|---|
| MySQL restart ≠ Multi-AZ failover | DNS move and replica lag untested | Phase 17 drill |
| Compressed timers | long-duration effects untested | named in the report |
| Kafka lite (1 broker) by default | broker failover within the cluster untested here | Phase 1/5 3-broker checks; `make up` runs the suite on 3 brokers too |
| Windows Git Bash `kill` is always a hard kill | F3 needs exactly that (a crash), so it works; no scenario needs SIGTERM | Phase 11 (graceful shutdown) |
| Low traffic | contention-only bugs may not show | Phase 15 |

---

## 10. Learning topics (→ `docs/learning/phase-14-concepts.md`, with 14b)

Invariants vs examples (why "check the books" beats "check this response") · fault injection vs chaos engineering · deterministic scenarios and reproducibility · quiescence (when is the system "done"?) · compressed time and its blind spots · a checker that must be seen failing · test pyramid: where full-stack tests belong and why they stay few.

---

## 11. Decisions

| # | Decision | Alternatives considered |
|---|---|---|
| P14-1 | **Scope: F1–F12 (twelve), not "10"**; exit = all twelve green twice in a row on one full stack, each followed by the invariants (§2.1) | the ten from the original wording (which ten?) |
| P14-2 | **bash suite on Compose**, same tools as every phase E2E | JUnit + Testcontainers for every service (needs images, Phase 16); a separate chaos tool (Chaos Mesh, Toxiproxy everywhere) |
| P14-3 | **One stack, scenarios in order, each restoring what it broke**; fresh merchant per scenario | a fresh stack per scenario (~2 min × 12) |
| P14-4 | **Global invariants I1–I9 after every scenario**, the ledger check through the product's own checker (§2.3) | per-scenario checks only |
| P14-5 | **Report (md + JSON) with environment specs** in `var/e2e-report/` | console output only |
| P14-6 | **CI job: manual + weekly + PRs to main if < 25 min** (§2.8) | manual only; every push |
| P14-7 | **Simulator outage switch + counters** for F12 (§5) | stop the simulator (that's connection refused, already Phase 11) |
| P14-8 | **F10 as a MySQL restart**, labelled as such; failover drill in Phase 17 (§2.6) | skip F10 locally |
| P14-9 | **Existing phase scripts unchanged** (§2.2) | refactor them onto the new library |
| P14-10 | **F2 with a second gateway + payment-service** (§2.7) | one instance (not what F2 says) |
| P14-11 | **A never-sent inquiry spends no backoff step** (second finding above): asked again after `inquiry-not-sent.delay` 5 s ±50 %, at most `limit` 30 per phase, then counted; same for refunds; counter `inquiry_not_sent` (V10) | jitter on the whole backoff (fixes the herd, not the wasted step); unlimited free retries (a dead status API would never reach STUCK); a reply contract change (not needed: `acquirer_unreachable` already means "not sent" for an inquiry) |

---

## 12. Built in 14a

### 12.1 How to run it

```bash
make up-lite                                   # or make up (3 brokers)
./mvnw -B -DskipTests install                  # every jar from this branch
bash scripts/e2e/full/selftest.sh              # T14-b: the invariants can fail (about 10 s)
bash scripts/e2e/full/run.sh                   # all scenarios; or run.sh F3 F10
```

Nothing else may run on the services' ports: the suite starts its own stack (about 20 s) and refuses to start beside another one. The report is written to `var/e2e-report/<run>/report.md` (and `.json`), along with every service's log.

### 12.2 Evidence

| Test | Result |
|---|---|
| T14-b invariant self-test | **33/33 as expected**: nine passes on clean data, 23 planted violations each reported as FAIL naming the offender, and no query failed |
| T14-b, the checker's own mutants | 7 deliberate bugs in `invariants.sh` (I1 ignores a duplicate capture; I2 reads a missing gauge as 0; I3 skips missing payments; I4 compares counts only; I6 ignores the DLT delta; I7 skips verify; I8 accepts any delivery status): **7/7 caught** by the self-test |
| T14-a, six scenarios, existing volume | **two consecutive green runs**: `20261220T050856Z-32335`, then `20261220T051550Z-1634` on the PR's commit; 55 scenario checks plus 54 invariant checks per run, about 5.5 min |
| T14-a, fresh volume | **green**: `20261220T052304Z-8786`, right after `docker compose down -v` and `up` (Flyway built every schema from nothing) |
| T14-c restore after failure | exercised for real: the first runs failed checks in F2, F3, F4, F9 and F10, and every following scenario still started healthy (I9) |

Measured on this run's machine (Linux, 4 CPUs, 15.7 GB, one Kafka broker). F2 showed both outcomes the design allows: `20 × 201` in one run, `19 × 201 + 1 × 409 REQUEST_IN_PROGRESS` in another, always one payment. F10 saw 38–39 answers of 503, every one with `Retry-After`, and no 500.

### 12.3 What the first runs found

None of these was a product bug. They are listed because a suite that is green the first time it runs has never been tested.

| Found | Cause | Fix |
|---|---|---|
| F2: gateway B answered **401** to every request | In the local profile each gateway makes its own **ephemeral** passport signing key, and payment-service fetches the JWKS from gateway A only. In a deployment every gateway instance shares one configured key (`PASSPORT_SIGNING_JWK`) | The suite generates one LOCAL-ONLY key per run (`PassportKey.java`, under `var/`, never committed) and gives it to both gateways, as a deployment would |
| F3: the events were published 350 ms after commit, so the relay was never off | `SVC_ENV=(…) start_svc`: bash ignores an array assignment as a prefix to a function call | The property is passed as an argument (`--paystream.outbox.enabled=false`), and the scenario now waits 3 s before checking, so a working relay would be caught |
| F3: CAPTURED took about 76 s after the restart | **Expected Kafka behaviour, not a delay in Paystream.** The killed instance never left its consumer groups, so its partitions, the bank's answer included, stay assigned to it until `session.timeout.ms` (45 s) passes. The answer waits in Kafka and nothing is lost | The window is 120 s, with the reason written next to the check |
| F4: "outbox drained" failed at second 68 | The outbox did drain, but the resumed sagas immediately wrote new events | The check now asks the real question: was every event written **during** the outage published (`created_at <=` the moment Kafka came back)? |
| I8 passed with "0 captured payments" in F10 | I8 started from the client's acknowledged list, so a payment whose answer was lost (exactly F10's case) would never be checked | I8 now counts every captured payment of the merchant in payment_db, keeps the per-payment check, and has a new planted violation (the 33rd self-test case) |
| The first run hung after F2's race | A bare `wait` also waited for the service JVMs this shell had started | Each race waits for its own request pids; `finish` ignores a second Ctrl-C so the stack is always stopped |

### 12.4 Built in 14a, finished in 14b

Everything §12.4 listed in 14a is now built; see §12.5.

### 12.5 Built in 14b

| Scenario | What it injects | What it proved (the run's own numbers) |
|---|---|---|
| F5 bank timeout | `tok_timeout_then_success`: approved, answer after the 2 s read timeout | AUTHORIZATION_PENDING → OUTCOME_UNKNOWN → CAPTURED in about 6 s; the bank saw `:authorize:1` once and never `:authorize:2` |
| F6 duplicates, out of order | every event of a captured payment read back and **published again, newest first** | ledger, notification, reconciliation, reporting all read the copies (lag 0); one booking, one webhook per event, the same reporting row (checksum) |
| F7 ledger down | ledger-service stopped, 5 payments captured | captures don't wait for the books; restarted, 5 bookings, one each; no refund or cancel to "compensate" |
| F8 receiver down | the sample receiver stopped | every delivery DEAD after 4 attempts (`schedule_exhausted`); redelivered → all SUCCEEDED, every signature verified |
| F11 poison message | a malformed `payment.captured` on the payment's own partition, ahead of its next events | each of the 4 consumers dead-lettered it exactly once (`<topic>.<group>.dlt`); the payment behind it captured and booked; I6 accepts exactly these 4 dead letters |
| F12 bank 503s | `/_sim/outage`: every operation 503, before anything is recorded | the breaker opened after 10 calls, so **10 of 20** authorizations reached the bank (measured at the bank, `/_sim/stats`); 10 FAILED at once (never sent), 10 UNKNOWN resolved DECLINED within 115 s (P14-11); no authorization sent again; the breaker closed after its probes |

**Simulator:** `POST /_sim/outage {"enabled":true|false}` and `GET /_sim/stats` (§5), test first, two mutants caught (the outage left on by reset; a call recorded before the 503).

**Suite fixes found on the way:**
- **A false pass in the tooling.** Under `set -o pipefail`, `! producer | grep -q x` is *true* when `x` is present: grep stops at its first match and the producer dies of SIGPIPE. It made F12's "wait until resolved" return at once. Every such pipeline now captures the output first, then matches (§12.3 lists the 14a ones).
- `pubid` (hexid's inverse) to turn rows back into public ids, with a round-trip self-test (35/35).

**Evidence**

| Test | Result |
|---|---|
| T14-a, twelve scenarios, two consecutive runs | **green**: `20261220T070859Z-3239` and `20261220T072116Z-6880` (on commit 018377e, the 14b code), about 11 min each, 0 failed checks, every invariant OK after every scenario |
| T14-b self-test | 35/35 |
| T14-d simulator | `AcquirerSimulatorIT` +3 tests; module 28 unit + 15 IT |
| T14-e CI | `.github/workflows/full-stack.yml` green on PR #55, 13 min 32 s; it stays on every PR (§12.6) |
| Second finding | P14-11, PR #54: F12 resolution from 74–1,622 s down to 95–115 s |

### 12.6 Second run and CI

- **Run #2**, `20261220T072116Z-6880`, on the 14b code: 12/12 pass, 96 checks, every invariant OK after every scenario. F12 took 148 s; during the outage 10 FAILED + 10 OUTCOME_UNKNOWN; afterwards 10 DECLINED + 10 FAILED, a new payment CAPTURED 1 s after the outage ended. The 2 runs are consecutive, which meets the exit criterion.
- **CI:** `full-stack.yml` on PR #55 (run 50597047633), green: **13 min 32 s** in total (jars 25 s, Compose 41 s, self-test 8 s, 12 scenarios 12 min 3 s). That is under the 25 min limit, so P14-6 keeps the pull_request trigger alongside the weekly run and the manual one.

