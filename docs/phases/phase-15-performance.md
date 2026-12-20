# Phase 15: Load & performance testing (how fast, measured, and still correct)

| | |
|---|---|
| **Status** | Design (this PR). Decisions P15-1..12 (§11) taken with the recommended option under the standing instruction to continue autonomously; each can be overruled |
| **Branch** | `phase/15-performance` (design), then `phase/15a-load-harness`, `phase/15b-find-the-limit`, `phase/15c-optimize` |
| **Blueprint sections** | §2.2 NFRs (latency, time to terminal, webhook latency, consumer lag, scalability), §4 capacity targets T1–T3, §13.6 predicted bottlenecks, §19.2 row 15 |
| **Exit criteria (blueprint §19.2)** | "Results documented with environment specs; **before/after** for each optimization". **Made precise (§2.9):** every number comes from a run in the report, with its environment, its commit and the correctness check that followed it; each optimization has a before/after table from the same script on the same machine, three runs each |
| **Planned PRs** | **15a** the harness: k6 workload, `load-tests/run.sh` (stack in load mode, merchants, k6, metrics, invariants, report), server-side latency histograms, Grafana load dashboard; smoke and the **T1** baseline measured · **15b** find the limit: step test to the knee, spike, soak, scale-out; bottleneck analysis against §13.6 · **15c** optimize: one change at a time with before/after; rate limits tuned from data; learning doc, docs |
| **Headline challenges** | (1) **"100 / 1k / 5k / 10k VUs" is not a load** (§2.1). (2) **Everything runs on one 4-CPU machine, k6 included**; the blueprint itself says that fabricates bottlenecks (§2.2). (3) **A fast wrong answer is worse than a slow right one**: every load run ends with the Phase 14 invariants (§2.6). (4) **The E2E JVM flags cripple the JIT** (§2.4). (5) **Per-merchant rate limits would cap a one-merchant test at 50 payments/s** (§2.5) |

---

## 1. Business problem

Phases 1–14 proved Paystream is **correct**: no double charge, no lost payment, every rupee booked once, under twelve kinds of failure. Nobody has asked yet **how much traffic it carries before it stops being fast, and what breaks first**.

The blueprint made promises it hasn't measured (§2.2): `POST /payments` p99 < 300 ms, confirm-to-terminal p95 < 3 s, ledger lag p99 < 5 s, first webhook attempt p95 < 5 s. It also made predictions: §13.6 says the first bottleneck will be MySQL commit latency, then the outbox relay, then webhook I/O. Those are guesses until a load test confirms or refutes them.

- **Paystream example.** A merchant runs a flash sale at 12:00. Their traffic goes from 7 payments/s to 67 (blueprint T2). Does checkout stay under 300 ms? Do payments still finish in under 3 s? Does the ledger fall minutes behind? Does one merchant's sale slow down every other merchant? And when the sale is over, is every payment still where it should be?
- **In simple words.** We built a bridge and proved it doesn't collapse when a truck breaks down on it. Now we drive more and more trucks over it, measure how long each crossing takes, find the lane that jams first, widen *that* lane, and measure again.
- **The concept.** **Load testing with an open workload model**, a **bottleneck analysis** (find the saturated resource), and **evidence-based optimization** (one change, before/after, repeated).
- **Ohh, so this is that.** "Never claim a TPS target without benchmark evidence": Phase 15 is where the evidence is produced, and where we write down the number we actually got, even if it's smaller than the blueprint's stretch target.

### 1.1 What Phase 15 delivers

- `load-tests/`: a k6 workload that behaves like merchants (create + confirm, polling, captures, refunds, dashboard reads), test profiles (smoke, T1, T2, step, spike, soak), and `run.sh` that runs one profile end to end and writes a report.
- **Measurements** of every blueprint performance NFR, each labelled with the environment it came from.
- **The limit of this machine** ("the knee"): the highest arrival rate at which the latency SLOs still hold and nothing errors, and which resource saturated there.
- **Optimizations**, each with a before/after table, and the rate limits re-derived from the measurements.
- `docs/learning/phase-15-concepts.md`.

---

## 2. System design

### 2.1 Challenge: "100 / 1k / 5k / 10k VUs" is not a load

A k6 **VU** (virtual user) is a loop: send a request, wait for the answer, maybe sleep, repeat. How much load 1,000 VUs create depends entirely on how long each answer takes and how long each VU sleeps:

```
1,000 VUs, 1 s sleep, 50 ms answers  →  ~950 requests/s
1,000 VUs, 1 s sleep, 5 s answers    →  ~170 requests/s   (the slower the system, the LESS load)
```

That second line is the trap, called **coordinated omission**. In a *closed* model (fixed VUs), a slow system slows the test down. The test sends less, the latency it records looks better than what real users would see, and the overload never builds. Real merchants don't wait for our previous answer before their next customer clicks "pay". Arrivals are **open**: they come at a rate whether we keep up or not.

**Proposal (P15-1):** every test is specified as an **arrival rate** (requests or payments per second), using k6's `constant-arrival-rate` and `ramping-arrival-rate` executors. VUs are only a pool k6 draws from. If the pool runs dry, k6 reports `dropped_iterations`. That metric is a test failure, never a footnote: it means the load we claim was not offered.

The blueprint's own capacity targets (§4.2) are already rates, so the VU column maps onto them:

| Blueprint wording | What it means as a rate | Profile |
|---|---|---|
| "100 VUs" | T1: ~7 payments/s, ~50 API requests/s | `t1` |
| "1k VUs" | T2: ~67 payments/s, ~520 API requests/s | `t2` |
| "5k / 10k VUs" | T3: ~170 payments/s, ~5,000 API requests/s (stretch) | `step` climbs toward it and stops where this machine stops |

### 2.2 Challenge: one machine, k6 included

Blueprint §21: "**Never run k6 from the same box as the system under test**, because that fabricates bottlenecks." In this container there is one box: 4 vCPUs and 15.7 GB of RAM. It runs nine service JVMs, MySQL, Kafka, Redis, the simulator, the webhook receiver, and k6. The AWS setup with a separate k6 runner is Phase 17, and it costs money each day it runs.

What we do about it, in order:

1. **Measure here and label it.** Every report header says: single host, 4 vCPU, everything co-located, k6 limited to 1 CPU (`docker run --cpus 1`). These are numbers **for this machine**, a lower bound on what the design can do. They are **not** capacity claims for a production deployment.
2. **Watch the load generator.** The report records k6's own CPU use and `dropped_iterations`. If k6 is the thing that saturated, the run is marked **invalid** instead of reported as the system's limit.
3. **Record the CPU split** per process (`pidstat`) for every run. When the host CPU is at 100 %, the bottleneck analysis says "host CPU" and names who used it. On this machine that is the likely answer, and it is a real finding about co-location, not about Paystream's design.
4. **The same scripts run unchanged in Phase 17** against AWS, with k6 on its own instance. That run gives the deployment numbers.

### 2.3 The workload: what one merchant's customer does

From the blueprint's traffic model (§4.1): about 2.35 writes and 4 reads per payment attempt, 85 % successful, 30 % captured manually, 5 % refunded. One k6 **iteration** is one payment attempt:

| Step | Share | Request |
|---|---|---|
| 1 | 100 % | `POST /v1/payments` with `confirm: true` and an `Idempotency-Key` (the create and confirm in one call, as most merchants integrate) |
| 2 | 100 % | `GET /v1/payments/{id}` every 500 ms until terminal, at most 8 times (a merchant polling; webhooks are the other half, §2.7) |
| 3 | 30 % | `capture_method: MANUAL`, then `POST /v1/payments/{id}/capture` once AUTHORIZED |
| 4 | 5 % of captured | `POST /v1/payments/{id}/refunds`, partial amount |
| card mix | 85 / 10 / 5 % | `tok_visa` (approved) / `tok_decline_do_not_honor` / `tok_timeout_then_success` (the UNKNOWN path, so inquiries run under load too) |

A second, independent k6 scenario plays the **dashboard**: `GET /v1/payments` (list) and `GET /v1/reports/summary` at 1 request/s per 10 payments/s, so reads stay at the blueprint's ~2.2 : 1 ratio.

The **simulator latency** is the blueprint's assumption, 100–800 ms per call (its default), not the E2E suite's 10–50 ms. The time-to-terminal NFR was written against 100–800 ms.

### 2.4 The stack in load mode, and a challenge about JVM flags

`load-tests/run.sh` reuses Phase 14's `stack.sh` (same jars, same `local` profile, same Compose). Two things change, both on the command line:

- **Production timers.** No compressed webhook retries, no 20 s shedding threshold. Load mode runs the system as configured in `application.yml`.
- **JVM flags.** The E2E suite runs every JVM with `-Xmx384m -XX:+UseSerialGC -XX:TieredStopAtLevel=1`. That suits a functional suite (eleven JVMs on a CI runner, fast startup), but `TieredStopAtLevel=1` **turns off the optimizing JIT compiler (C2)**: hot code never gets fully compiled. Benchmarking with it would measure the wrong program. Load mode uses `-Xms512m -Xmx512m -XX:+UseG1GC`, full tiered compilation, and a heap per service chosen so the total fits in RAM with MySQL and Kafka. **This is the baseline, not an optimization**, and §12 records it that way.

Each run starts with **2 minutes of warm-up** at the profile's rate (JIT, connection pools, caches). Warm-up samples are excluded from the results.

### 2.5 Merchants, and why one merchant isn't enough

The gateway limits payment routes **per merchant**: a bucket of 100, refilled at 50/s (Phase 2, values marked "Phase 15 measures and tunes them"). T2 is about 67 payments/s × about 3 requests each. One merchant would hit the limit and the test would measure the rate limiter.

**Proposal (P15-4):** the harness registers **50 merchants**, each with a test API key and a webhook endpoint, and k6 spreads iterations across them evenly. That is also the realistic shape: a payment platform carries many merchants. One extra profile, **`noisy`**, drives one merchant far past its limit while the other 49 run at T1. It checks the property the limit exists for: the noisy merchant gets `429` with `Retry-After`, and the other merchants' latency doesn't move. **The limits are not raised to make a test pass.** 15c re-derives them from measurements and records the change as a decision.

### 2.6 Correctness under load: the invariants after every run

A system that gets faster by losing a webhook or booking a capture twice hasn't got faster. After every load run, once the system is quiet, the harness runs Phase 14's `invariants.sh` I1–I9. Then the **report is green only if both the SLOs and all nine invariants hold**:
- bank file = payment_db;
- the ledger balances;
- every acknowledged payment is present;
- each capture is booked once;
- refunds ≤ captures;
- outboxes drained;
- read model = payments;
- one SUCCEEDED webhook per capture;
- every service UP.

The acknowledged-payments list comes from k6: every `201`/`202` it received is written to a file the invariants read (§5).

### 2.7 What is measured, and where

Two kinds of numbers, never mixed up:

| Kind | Measured by | Examples |
|---|---|---|
| **Client-side** latency, error rate, throughput | k6 (includes queueing in the gateway, excludes internet round-trip because client and server are on one host) | `POST /payments` p50/p95/p99, `http_req_failed`, `dropped_iterations` |
| **Server-side** latency | the gateway's and payment-service's own `http.server.requests` histograms, **enabled in 15a** (`percentiles-histogram`). The harness reads `/actuator/prometheus` on loopback before and after the measured window and computes percentiles from the bucket deltas | the NFR "server-side, excludes internet RTT" |
| **Pipeline** times (asynchronous: no HTTP request to time) | SQL over timestamps that all come from the one MySQL clock | see below |

Pipeline times, per payment in the measured window:

| NFR (blueprint §2.2) | Computed as |
|---|---|
| Time to terminal: p95 < 3 s | first `payment_status_history` row reaching AUTHORIZED/DECLINED/FAILED minus the confirm row |
| Ledger lag: p99 < 5 s | `journal_entries.created_at − effective_at` (booked minus captured) |
| Read-model lag: p99 < 10 s | `event_log.received_at − occurred_at` in reporting |
| First webhook attempt: p95 < 5 s | first `webhook_delivery_attempts.started_at` minus `webhook_events.created_at` (the event's `occurred_at`) |

Plus the resource view for the bottleneck analysis, sampled every 5 s:
- host CPU per process (`pidstat`);
- Hikari active and pending connections;
- outbox oldest age (the Phase 11 gauge);
- Kafka consumer lag per group;
- MySQL `Threads_running`, `Innodb_row_lock_waits` and redo-log fsyncs (`SHOW GLOBAL STATUS` deltas);
- the JVM's GC pause time.

**The Grafana load dashboard (P15-8).** k6 sends its metrics to Prometheus through remote write: the Compose Prometheus gets `--web.enable-remote-write-receiver`, and k6 runs on the Compose network. A new provisioned dashboard, `load-test.json`, shows:
- arrival rate;
- latency percentiles per route;
- errors and dropped iterations;
- the pipeline gauges the services already export.

Service metrics only reach the dashboard where Prometheus can scrape them. On laptops, Phase 13 bound management ports to loopback (P13-3), and **that is not loosened for a load test**. The harness's own snapshots are the record. In containers (Phases 16–17) Prometheus scrapes everything.

### 2.8 Test profiles

| Profile | Shape | Duration (after 2 min warm-up) | Question it answers |
|---|---|---|---|
| `smoke` | 1 payment/s | 1 min | does the harness work; are the invariants green after load? |
| `t1` | 7 payments/s (~50 RPS) | 10 min | do the NFRs hold at the normal peak? |
| `t2` | 67 payments/s (~520 RPS) | 10 min | do they hold at a flash sale? |
| `step` | +10 payments/s every 2 min from 10 until a stop condition | until stopped | **where is the knee** on this machine, and what saturates there? |
| `spike` | T1, then 10× for 60 s, then T1 | 6 min | do we shed cleanly (429/503 with `Retry-After`, not timeouts), and how long until latency recovers? |
| `soak` | 70 % of the knee | 60 min | does anything grow without bound: heap, outbox, lag, the idempotency table? |
| `noisy` | 49 merchants at T1, 1 merchant at 5× its limit | 5 min | per-merchant isolation (§2.5) |
| `scale` | the knee rate, with a second payment-service and gateway | 10 min | does scaling out help **on this box**? |

**Stop condition for `step`:** a step fails when any of these happens:
- client p99 > 1 s;
- the error rate is above 1 %;
- `dropped_iterations` > 0;
- time-to-terminal p95 > 10 s.

The **knee** is the last step that passed.

**Repetitions (P15-7):** `t1`, `t2`, `scale` and every before/after comparison run **three times**. The report gives the median and the min–max of each percentile. A difference smaller than the spread between repeats is reported as "no measurable change", not as an improvement.

### 2.9 How optimization is done (and what the exit criterion means)

The loop, for each candidate:
1. **Find the saturated resource** in the `step` run at the knee:
   - CPU at 100 %?
   - Hikari pending > 0?
   - outbox age growing?
   - lock waits?
   - GC?

   Compare it with the blueprint's prediction (§13.6).
2. **Hypothesis**, written down before the change. For example (illustrative, not a measurement): "at the knee the outbox age grows while payment_db CPU is low, so the relay's batch size limits it; doubling the batch keeps the age flat".
3. **One change.** Nothing else moves between before and after: same commit except the change, same profile, same machine, three runs each.
4. **Before/after table** (median, min–max), plus the invariants green on both. If it didn't help, or it broke an invariant, it's reverted and **the negative result is kept** in the doc.

Things that are **off the table** even if they'd produce a better number:
- `innodb_flush_log_at_trx_commit=2`: it trades durability, and RPO = 0 is an NFR.
- Turning off idempotency, the outbox or webhook signing.
- Raising timeouts to hide errors.
- Removing the per-request audit.

### 2.10 What Phase 15 deliberately doesn't do

- **No production capacity claim.** The T3 stretch target (5,000 RPS) won't be reached on 4 shared CPUs. The doc states the measured knee and the resource that stopped it. The AWS run (Phase 17) is where a deployment number can come from.
- **No new infrastructure.** No load-balancer, no read replica, no Kafka cluster in load mode (1 broker, as Compose). Those are deployment choices for Phase 17.
- **No micro-benchmarks (JMH)** unless a profile points at a specific hot method; then one, with its result in the doc.

---

## 3. Technology choices

| Need | Choice | Why | Alternatives |
|---|---|---|---|
| Load generator | **k6** (Grafana), the `grafana/k6` image pinned by digest | Open-model executors, thresholds, JS scenarios, Prometheus remote-write output; the blueprint names it | Gatling (JVM: would compete with nine JVMs for the same CPUs), JMeter (closed model by default, GUI-oriented), wrk2 (one request shape only) |
| Running it | `docker run --cpus 1 --network host` | No install on Windows, Linux or CI; CPU-capped so the generator's share is known | a k6 binary download (not reachable here, and an extra tool on Windows) |
| Server percentiles | Micrometer `percentiles-histogram` on `http.server.requests`, bucket deltas | Server-side numbers without trusting the client; works without Prometheus | `percentiles` (client-side quantiles: can't be combined across instances) |
| Pipeline times | SQL over existing timestamps | Already there, one clock, per payment | new metrics in every service (more code to measure what the data already says) |
| Resource sampling | `pidstat`, `SHOW GLOBAL STATUS`, actuator | Standard, scriptable, no agents | async-profiler (only for a specific hypothesis in 15c) |
| Dashboard | Grafana, existing Compose, a new provisioned JSON | Already in the stack | Grafana Cloud k6 (external, needs an account) |

---

## 4. Database design

No schema change is planned. If 15c finds a missing index or a hot row (§13.6 row 4: `account_balances` for system accounts), the fix comes with its own migration, before/after evidence, and a decision row.

The harness **reads** the tables in §2.7 the way Phase 14's invariants do: `docker exec` into the Compose MySQL with its LOCAL-ONLY root password (Compose is laptop-only; Phase 17 gives the harness a read-only user).

---

## 5. Contracts

No API or event contract changes. Harness interfaces:

| Interface | Contents |
|---|---|
| `load-tests/k6/paystream.js` | env in: `BASE_URL`, `MERCHANTS_FILE` (one `key` per line, LOCAL-ONLY test keys generated per run), `PROFILE`, `RATE`; out: k6 summary JSON + `acked.txt` (`<pay_id> <expected>` per acknowledged payment, the format I3 already reads) |
| `load-tests/run.sh PROFILE` | starts the stack in load mode (or reuses a running one with `--reuse`), registers merchants, warms up, runs k6, samples resources, waits for quiet, runs invariants, writes `var/load-report/<run>/report.md`, `report.json`, `k6-summary.json`, `samples.csv` |
| Report header | commit, profile, environment (CPU model and count, RAM, OS, Docker, Java, k6 versions), JVM flags, simulator latency, merchants, warm-up and measured window, **"single host, k6 co-located on 1 CPU"** |

---

## 6. Test specifications

| # | Test | Pass when | PR |
|---|---|---|---|
| T15-a | `smoke` | 0 errors, 0 dropped iterations, I1–I9 green | 15a |
| T15-b | `t1` × 3 | every §2.2 NFR within target **or the miss recorded**; I1–I9 green | 15a |
| T15-c | harness self-check | a planted slow simulator (+2 s) makes time-to-terminal fail; a planted `dropped_iterations` (pool of 1 VU) marks the run invalid; a lost acknowledgement (one id removed from the DB) fails I3 | 15a |
| T15-d | `t2` × 3 | as T15-b | 15b |
| T15-e | `step` | knee identified, saturated resource named, compared with §13.6 | 15b |
| T15-f | `spike` | sheds with 429/503 + `Retry-After`, no 5xx timeouts, p99 back under 300 ms within 60 s of the spike ending; I1–I9 green | 15b |
| T15-g | `soak` | no unbounded growth (heap after GC, outbox age, lag flat ± noise over the last 30 min); I1–I9 green | 15b |
| T15-h | `noisy` | noisy merchant gets 429 with `Retry-After`; the other 49 merchants' p99 within the spread of `t1` | 15b |
| T15-i | `scale` × 3 | measured, compared with the same rate on one instance; reported whichever way it goes | 15b |
| T15-j | each optimization | before/after × 3 each, invariants green on both | 15c |

If a test fails, the failure gets the treatment Phase 14 gave F12: understand it, then fix the system or record why the target is wrong. **Thresholds aren't relaxed to make a run green.**

---

## 7. Code structure

```
load-tests/
├── README.md                    how to run, what each profile means, how to read a report
├── run.sh                       one profile end to end (§5)
├── lib.sh                       merchants, sampling, pipeline SQL, report (reuses scripts/e2e/full/lib.sh,
│                                stack.sh and invariants.sh; nothing there changes behaviour)
├── k6/
│   ├── paystream.js             the workload (§2.3) and the scenarios per profile (§2.8)
│   └── lib/{payments,dashboard}.js
└── selftest.sh                  T15-c
observability/grafana/dashboards/load-test.json
services/api-gateway, payment-service: percentiles-histogram on http.server.requests (application.yml)
```

---

## 8. Test plan for the harness itself

- **T15-c** (above): the harness must fail when the system is slow, when the load wasn't offered, and when a payment is lost. A harness that only ever says "green" proves nothing (the Phase 14 pipefail lesson).
- **Percentile arithmetic:** a unit check of the bucket-delta → percentile computation against a known histogram, inside `selftest.sh`.
- **Mutation runs** on the threshold and invalid-run logic, as in earlier phases.

---

## 9. Failure scenarios and limits

| Risk | Effect | Mitigation |
|---|---|---|
| k6 starves the services (or the reverse) | wrong bottleneck | k6 on 1 CPU; its CPU and `dropped_iterations` in the report; invalid-run rule (§2.2) |
| Disk fills during the soak (MySQL, Kafka, logs) | run dies, or numbers skew as the disk slows | soak sized to the free allowance; log level INFO; free space sampled; the run stops itself below 2 GB free |
| The container's disk is not a production disk | MySQL fsync times differ from EBS gp3 | stated in the report; Phase 17 measures on AWS |
| Warm-up too short | first-run numbers worse than steady state | 2 min warm-up, three repetitions; a repeat far from the others is investigated, not averaged in |
| Noise between runs (shared cloud host) | false "improvements" | three runs, min–max reported, the §2.8 rule |
| Rate-limit tokens leak across merchants | wrong isolation result | `noisy` profile checks it directly |

---

## 10. Learning topics (→ `docs/learning/phase-15-concepts.md`, with 15c)

1. Open vs closed workload models, and coordinated omission.
2. Little's Law applied: from 100k users to requests in flight to the connection-pool size.
3. Percentiles: why p99 and not the average; why percentiles can't be averaged across instances, and histograms can.
4. The knee of the latency curve: utilization vs queueing (why latency explodes near 100 %).
5. USE (utilization, saturation, errors) for resources, RED (rate, errors, duration) for services.
6. Amdahl and the serial part: why a second instance on the same 4 CPUs may not help.
7. Load shedding vs queueing: a fast 429 beats a slow 200.
8. JIT warm-up, GC, and why benchmarks need warm-up and repeats.
9. Durability is not a tuning knob: `flush_log_at_trx_commit`, and what RPO = 0 costs in latency.

---

## 11. Decisions

| # | Decision | Alternatives considered |
|---|---|---|
| P15-1 | **Open model: arrival-rate executors; `dropped_iterations` > 0 invalidates a run** (§2.1). The blueprint's VU counts are mapped to its own rate targets T1/T2/T3 | fixed VUs as written (closed model: coordinated omission) |
| P15-2 | **Measure on this machine, labelled single-host with k6 co-located on 1 CPU; the same scripts run on AWS in Phase 17** (§2.2) | no numbers until AWS (nothing to analyse or optimize now); unlabelled numbers (would be a capacity claim we can't back) |
| P15-3 | **Workload from blueprint §4.1**: create+confirm, polling, 30 % manual capture, 5 % refunds, 85/10/5 card mix incl. the UNKNOWN path, a dashboard scenario at the §4.1 read ratio (§2.3) | create-only (measures one endpoint, not the system) |
| P15-4 | **50 merchants; rate limits unchanged until 15c re-derives them from data; a `noisy` profile for isolation** (§2.5) | one merchant with raised limits (measures a configuration we don't run) |
| P15-5 | **Load mode = production timers and production-style JVM flags** (G1, full JIT, fixed heaps); the E2E flags are not used for benchmarks (§2.4) | the E2E flags (C2 off: benchmarks the wrong program) |
| P15-6 | **Invariants I1–I9 after every load run; a run is green only if SLOs and invariants hold** (§2.6) | latency only |
| P15-7 | **Three repetitions for every compared number; median and min–max; differences inside the spread are "no change"** (§2.8) | single runs |
| P15-8 | **Grafana load dashboard fed by k6 remote write; service metrics via the harness's loopback snapshots locally**; P13-3 loopback binding not loosened for tests (§2.7) | open management ports to the Compose network during tests |
| P15-9 | **Pipeline NFRs (terminal, ledger, read model, webhook) from DB timestamps on one clock** (§2.7) | new timing metrics in each service |
| P15-10 | **Durability, idempotency, outbox, signing, audit and timeouts are not tuning knobs** (§2.9) | "whatever gives the best number" |
| P15-11 | **Simulator at the blueprint's 100–800 ms** for load runs (§2.3) | the E2E suite's 10–50 ms (would flatter time-to-terminal) |
| P15-12 | **k6 from the official image, pinned by digest, CPU-capped** (§3) | a downloaded binary; Gatling/JMeter |
| P15-13 | *(15a)* **The authorization-service concurrency fix ships in its own PR right after 15a**, with T1 ×3 before (this baseline) and after. 15a measures; it does not tune (§12.4) | fix it inside 15a (the harness PR would carry a behaviour change nobody measured in isolation) |
| P15-14 | *(15a)* **MySQL container: limit 1536M, `temptable_max_ram` 128M** (was 1G and the 1 GiB default), buffer pool unchanged at 512M so runs stay comparable (§12.5) | keep 1G (the database thrashes under the invariants' GROUP BYs); a larger buffer pool (changes what is measured) |
| P15-15 | *(15a)* **A run with a thrashing container is INVALID**: ≥ 200 major page faults/s over the window, read from the container's own cgroup. Memory % alone is reported, not judged (§12.5) | "≥ 95 % of the memory limit" (tried: it fired on Kafka, which keeps its limit full of page cache by design, while faulting ~0/s) |
| P15-16 | *(close)* **Close Phase 15 with 15a and the authorization fix; 15b and 15c deferred** (owner's decision; §13 lists what is therefore unknown) | finish 15b and 15c first |

---

## 12. Built

### 12.1 15a: the harness

| Piece | Where |
|---|---|
| k6 workload: create+confirm, polling, 30 % manual capture, 5 % refunds, 85/10/5 card mix, dashboard reads; `SHAPE` constant/step/spike/noisy; warm-up and measure as separate tagged scenarios | `load-tests/k6/paystream.js` |
| Runner: profiles smoke/t1/t2/step/spike/noisy/soak, stack in load mode, 50 merchants, samplers, k6 in Docker, invariants, report | `load-tests/run.sh`, `load-tests/lib.sh` |
| Report and verdict (INVALID → FAIL → MISSED → PASS) | `load-tests/report.sh` → `var/load-report/<run>/report.md` + `report.json` |
| Self-test of the harness (§8) | `load-tests/selftest.sh` |
| Grafana dashboard fed by k6 remote write | `observability/grafana/dashboards/load-test.json` |
| Usage | `load-tests/README.md` |

### 12.2 Corrections to the design, found while building

| Design said | Built | Why |
|---|---|---|
| enable `percentiles-histogram` on `http.server.requests` in the gateway and payment-service (§2.7) | payment-service already had it; the gateway needed **`spring.cloud.gateway.requests`** instead | proxied requests show up as `uri="UNKNOWN"` in the gateway's `http.server.requests`: the route is the only useful tag |
| NFR latency judged server-side | judged on **k6's client-side number**, server-side shown beside it | on one host there is no network between k6 and the gateway, so client ≥ server: the stricter reading of the same NFR |
| time-to-terminal over all payments | over the **normal paths**; the injected-timeout card (UNKNOWN → inquiry) reported on its own row | the UNKNOWN path waits for the inquiry schedule by design; mixing it in would make the NFR measure the schedule |
| merchants created through the gateway | registered and logged in **directly at merchant-service**, API key and endpoint through the gateway | the gateway's per-IP sign-up limit (Phase 13) is right; a seed step is not a sign-up flood. The limit is not loosened |
| VUs created on demand | the **whole VU pool preallocated** | lazy VU creation dropped 14 iterations in the first warm-up: an INVALID run |
| Kafka lag "per group" | sampled every 15 s into `lags.csv` | the first T1 run showed why: every HTTP answer fast, one consumer group 2,000 messages behind |
| invariants as written in Phase 14 | **I1, I3, I5, I8 rewritten as one-pass joins** (one query per side, joined in awk) | per-payment queries took minutes at 5,000 payments; failure messages unchanged; Phase 14 self-test 36/36, 5 mutants caught |
| reporting verify with the E2E 120 s timeout | `VERIFY_TIMEOUT_S` (1800 s in load mode) | verify of 77,565 events took 131 s: about 1.7 ms per event, linear. The assertion is unchanged; only the wait. (A finding for 15c: verify cost grows with the archive) |
| JVM flags | recorded in every report, including the **`_JAVA_OPTIONS` this machine sets** for every JVM | it changes what runs; a reader of the numbers has to know |

### 12.3 Self-test (§8)

`bash load-tests/selftest.sh`: **13/13**.
- Offline (11): nearest-rank percentiles, "no data" is not 0 ms, histogram percentiles from bucket deltas summed across series and interpolated, and the verdict on synthetic inputs (PASS, MISSED, FAIL ×2, INVALID ×3, thrashing → INVALID, near the limit but not faulting → PASS).
- On the stack (2): 1 VU for 5 payments/s → **INVALID, exit 1**; a planted lost acknowledgement → **I3 names `pay_00000000000000000000000000:missing`, FAIL, exit 1**.
- **8 mutants, all caught**: dropped iterations ignored, error limit 5 %, NFR never missed, k6 saturation at 99 %, invariant failures uncounted, no interpolation, rank rounding, thrashing limit out of reach.

Smoke (`20261220T093403Z-smoke`): PASS, 91 payments, every invariant OK.

### 12.4 T1 baseline and the first finding: authorization can't keep up

**T1 ×3** (7 payments/s, 2 min warm-up, 10 min measured; runs `20261220T123406Z-t1`, `20261220T130114Z-t1`, `20261220T132658Z-t1`; single host, k6 on 1 CPU; commit `bc22981` plus this PR's changes). Median (min–max) of the three runs, P15-7:

| | Median (min–max) | Target | |
|---|---|---|---|
| Payments acknowledged in the window | 4,201 each (7.0/s) | | |
| Request failure rate · dropped iterations | 0 % · 0 in every run | < 1 % · 0 | ✅ |
| Invariants I1–I9 after the load | 9/9 in every run | all | ✅ |
| POST /v1/payments p99, k6 | **53.6 ms** (49.7–56.0) | < 300 ms | met |
| … payment-service alone (server histogram) | 40.6 ms (40.0–42.0) | | |
| GET /v1/payments/{id} p99, k6 | **26.7 ms** (25.5–27.4) | < 100 ms | met |
| … payment-service alone | 15.2 ms (14.9–16.0) | | |
| confirm → AUTHORIZED/DECLINED p95, normal paths | **308 s** (302–367) | < 3 s | **missed** |
| … p50 | 151 s (146–190) | | |
| … injected bank timeout path (UNKNOWN → inquiry), p95 | 512 s (505–597) | | (reported, not judged) |
| ledger lag p99 | 142 ms (139–144) | < 5 s | met |
| read-model lag p99 | 155 ms (154–155) | < 10 s | met |
| first webhook attempt p95 | 150 ms (149–153) | < 5 s | met |
| host CPU avg · authorization JVM · MySQL container | 52 % · 9 % · 38 % | | |
| authorization consumer lag at the end of the window | 2,034 (2,025–2,377) messages, growing all window | | |
| every other consumer group, max lag | ≤ 11 messages | | |
| major page faults/s (MySQL · Kafka) | 0.0 · ≤ 3.5 | < 200 | valid |

Verdict of each run: **MISSED** (exit 2): correct, one NFR target missed, recorded as a finding. The runs shared one database, growing from 23,253 to 33,337 payments; nothing drifted with it. (The "MB in all schemas" figure in these three reports is stale: `information_schema` caches table statistics for 24 h. The harness now reads them fresh: 805 MB after the runs, larger than the 512 MB buffer pool, a fact for the soak test.)

Earlier attempts, kept for the record:
- `20261220T100722Z-t1` INVALID: 14 dropped iterations in the warm-up (lazy VUs; fixed by preallocating);
- `20261220T103147Z-t1` MISSED with the same picture (terminal p95 318 s);
- `20261220T105454Z-t1` FAIL on I7 only: verify took 131 s against a 120 s wait (data correct; `VERIFY_TIMEOUT_S`);
- `20261220T111846Z-t1` broken by the database thrashing (§12.5).

**The finding.** Every HTTP answer is fast and every invariant holds, but a confirmed payment takes **minutes** to reach AUTHORIZED: the NFR is 3 s. The resource view says why:
- authorization-service JVM ~9 % CPU, host CPU ~55 %, MySQL ~40 %: nothing is saturated;
- the authorization consumer group's lag grows for the whole window (2,068 messages at the end of the first run) and drains for ~7 minutes after the load stops.

**Little's law.** Concurrency = throughput × time per call. The consumer has **4 threads** (`concurrency: 4`) and each holds its thread for the bank call: 100–800 ms, ~450 ms average. So its capacity is 4 / 0.45 s ≈ **8.9 calls/s**. T1 needs ~11 bank calls/s (7 authorizations, ~2 captures, ~0.4 refunds, plus inquiries). A queue that receives more than it can serve grows without bound, however fast each answer is.

This contradicts blueprint §13.6, which predicted MySQL as the first bottleneck. It's neither CPU nor the database: a **thread budget** sized below the arrival rate. The topic has 12 partitions, so 12 threads fit without any other change. That's P15-13: its own PR, measured before and after.

### 12.5 A second finding: the database container was too small (run 3 of the first baseline)

The third run of the first baseline broke: all 4,201 creates in its window refused. Evidence:
- merchant-service: `Connection is not available, request timed out after 2000ms (total=10, active=10, idle=0, waiting=12)`, then 503s; the gateway's API-key checks timed out, so every create was refused;
- payment-service: every scheduler and consumer failing to get a connection;
- MySQL at 80–105 % CPU (runs 1 and 2: ~40 %), and even `SET autocommit` piling up hundreds of seconds of wait: every statement was queueing;
- **load average 28 on 4 CPUs, IO pressure 95 %, ~500 MB/s of disk reads, mysqld the only process in D state**;
- but InnoDB served almost everything from memory (1,707 disk reads of 45 M), and all data is 366 MB, well inside the 512 MB buffer pool.

The cause: the MySQL container's **1 GiB limit**. mysqld's memory grows with temp tables (the invariants' GROUP BYs; `temptable_max_ram` defaults to 1 GiB on its own), ~200 pooled connections and performance_schema, and it doesn't give memory back. It went 844 MB (run 1) → 1,019 MB (end of run 2) → 1,020 of 1,024 MiB. At the limit the kernel keeps evicting mysqld's file pages and mysqld reads them straight back. **A database at its memory limit doesn't fail: it thrashes**, and everything above it times out.

Fixed in Compose (P15-14). The harness now reads each container's major page faults over the window and calls such a run **INVALID** (P15-15). A first attempt judged memory % instead. It fired on Kafka (one sample at 99.9 %) although Kafka was faulting ~0/s: Kafka fills its limit with page cache by design. The fault rate is the signal; memory % is reported only.

### 12.6 The authorization fix, measured (P15-13)

**One change:** authorization-service `consumer.concurrency` 4 → 12 (the command topic's partitions) and the inquiry bulkhead 2 → 6, keeping P11-5's share: inquiries take at most half. `ThreadBudget` now refuses at startup a bulkhead that could take every thread. A test pins the shipped budget: operations keep at least half, and there are no more threads than partitions. Nothing else moved: same machine, same profile, same harness, three runs each.

**Hypothesis, written before the runs:** capacity ≈ 12 / 0.45 s ≈ 27 calls/s against ~11 needed, so the authorization lag stays flat and time-to-terminal falls to the bank's latency plus the saga hops, about 1–3 s.

| T1, median (min–max) of 3 | Before (4 threads) | After (12 threads) | Target |
|---|---|---|---|
| Verdict | MISSED ×3 | **PASS ×3** | |
| confirm → AUTHORIZED/DECLINED p95, normal paths | 308 s (302–367) | **2.52 s** (2.46–2.58) | < 3 s ✅ |
| … p50 · p99 | 151 s · 342 s | 0.86 s · 3.52 s | |
| injected-timeout path (UNKNOWN → inquiry) p95 | 512 s | 9.0 s (8.6–9.4) | (reported) |
| create → terminal as a polling merchant sees it, p95 | none reached it (pollers gave up) | 3.6 s | |
| authorization consumer lag, max | 2,034–2,377, growing | 45–60, flat | |
| captures · refunds in the window | 0 · 0 | ~1,090 · ~170 | |
| POST /v1/payments p99, k6 | 53.6 ms (49.7–56.0) | 81.5 ms (68.9–95.1) | < 300 ms ✅ |
| GET /v1/payments/{id} p99, k6 | 26.7 ms (25.5–27.4) | 41.0 ms (31.8–52.1) | < 100 ms ✅ |
| ledger p99 · read model p99 · first webhook p95 | 142 · 155 · 150 ms | 154 · 184 · 166 ms | ✅ |
| host CPU · authorization JVM · MySQL (avg) | 52 % · 9 % · 38 % | 59 % · 14 % · 50 % | |
| payment-service Hikari pending, max | 0 (light workload) | 3–36 | |
| invariants I1–I9 | 9/9 ×3 | 9/9 ×3 | |

Runs: before `20261220T123406Z`, `…130114Z`, `…132658Z`; after `20261220T141122Z`, `…143158Z`, `…145339Z` (all `-t1`).

**Reading it honestly:**
- **The hypothesis held.** Lag stays flat; terminal p95 dropped by two orders of magnitude, well outside the spread. The finding is fixed at T1.
- **The margin is thin:** p95 2.5 s against 3 s, p99 3.5 s. Most of it is the simulator's 100–800 ms per bank call plus the saga's Kafka hops. T2 (10× the rate) needs ~110 calls/s, beyond 27. Synchronous calls on consumer threads won't get there by adding threads alone (partitions cap them). That's 15b's question.
- **HTTP latency rose: 54 → 82 ms POST p99, 27 → 41 ms GET.** That's *not* a regression of this change. Before, payments never reached terminal, so the workload never captured or refunded (0 of each), and ~1,100 captures, ~170 refunds and their events now run in the same window. The two columns are different amounts of work. Both are inside their targets, with the after-column the honest T1 number.
- **New signal for 15b:** payment-service's Hikari pool (10) had up to 36 threads waiting for a connection in one run. Nothing failed and nothing timed out, but it's the next candidate resource.


---

## 13. Phase closed (15b and 15c deferred, by decision)

**Decision P15-16 (owner's call, 2026-12-20):** Phase 15 closes with 15a and the authorization fix. 15b and 15c are **deferred, not done**, and the project moves to Phase 16.

**Exit criterion (blueprint §19, row 15): met.** Results documented with the environment's specs in every report; a before/after for the one optimization made (§12.6), three runs each, invariants green after every run.

**What is measured, on this single host and labelled so:**
- T1 (7 payments/s, the normal peak): **PASS ×3** after P15-13. Every blueprint NFR met; invariants 9/9.

**What is NOT measured, so no document may claim it:**

| Deferred | So we don't know |
|---|---|
| `step` to the knee (15b) | the maximum rate this machine sustains, and what saturates first |
| `t2` (67 payments/s, 15b) | whether the NFRs hold at a flash sale. By §12.6's arithmetic they **won't**: T2 needs ~110 bank calls/s and 12 synchronous threads give ~27 |
| `spike` (15b) | whether 10× bursts are shed cleanly (429/503 with `Retry-After`) and how fast latency recovers |
| `soak` (15b) | whether anything grows without bound over an hour (heap, outbox, idempotency table, verify cost) |
| `noisy`, `scale` (15b) | per-merchant isolation under one hot merchant; whether a second payment-service and gateway help on one box |
| optimizations and rate limits from data (15c) | candidates found but not tried: payment-service Hikari pending (up to 36), reporting verify cost (~1.7 ms per event, linear), asynchronous bank calls for T2 |

The harness for all of them exists and is self-tested (`load-tests/run.sh step|t2|spike|soak|noisy`). Picking them up later needs no new code, only the runs and their write-up. Phase 17 runs the same scripts on AWS, with the generator on its own machine (blueprint §18.2).

Learning doc: [`docs/learning/phase-15-concepts.md`](../learning/phase-15-concepts.md).
