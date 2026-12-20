# Load tests (Phase 15)

How fast Paystream is, **measured**, and whether it is **still correct** afterwards.
Design and decisions: [`docs/phases/phase-15-performance.md`](../docs/phases/phase-15-performance.md).

## Run one profile

```bash
docker compose --project-directory deploy/docker-compose -f deploy/docker-compose/compose.yml up -d
./mvnw -B -DskipTests package
bash load-tests/run.sh t1
```

On Windows, run it from Git Bash: `& "C:\Program Files\Git\bin\bash.exe" load-tests/run.sh t1`.

The script does all of this:
1. Starts all nine services in **load mode**, using the configured timers and `-Xms512m -Xmx512m -XX:+UseG1GC` with the full JIT.
2. Registers 50 merchants.
3. Runs k6 in Docker, capped at 1 CPU.
4. Samples CPU, connection pools, outbox age and MySQL every 5 s.
5. Waits until the system is quiet.
6. Runs the Phase 14 invariants I1–I9 over everything the load created.
7. Writes `var/load-report/<run>/report.md`.

| Profile | Load | Measured for |
|---|---|---|
| `smoke` | 1 payment/s | 1 min (30 s warm-up) |
| `t1` | 7 payments/s (blueprint T1, normal peak) | 10 min (2 min warm-up) |
| `t2` | 67 payments/s (T2, flash sale) | 10 min |
| `step` | +10 payments/s every 2 min from 10 | until the knee (15b) |
| `spike` | 7 → 70 → 7 payments/s | 6 min (15b) |
| `noisy` | 49 merchants at T1 + 1 merchant at 250/s | 5 min (15b) |
| `soak` | `SOAK_RATE` (70 % of the knee) | 60 min (15b) |

### The load model

One iteration is one customer paying (blueprint §4.1):
1. `POST /v1/payments` with `confirm: true`.
2. A `GET` every 500 ms until the payment is terminal, at most 8 times.
3. 30 % of payments use manual capture.
4. 5 % of captured payments get a partial refund.
5. The card mix is 85 % `tok_visa`, 10 % declined, and 5 % `tok_timeout_then_success`, which takes the UNKNOWN → inquiry path.

A dashboard scenario reads the payment list and the daily summary.

Loads are **arrival rates** (k6 `constant-arrival-rate` / `ramping-arrival-rate`), not a number of virtual users. A slow system does not slow the test down (no coordinated omission). If k6 runs out of VUs it counts `dropped_iterations`, and the run is **INVALID**.

## Reading a report

The verdict comes first:

| Verdict | Exit | Meaning |
|---|---|---|
| PASS | 0 | every invariant held, < 1 % of requests failed, every blueprint NFR target met |
| MISSED | 2 | correct, but at least one NFR target missed: a finding, recorded as such |
| FAIL | 1 | an invariant failed, or ≥ 1 % of requests failed |
| INVALID | 1 | the load was not offered (dropped iterations), k6 itself was saturated, or a container was thrashing (>= `THRASH_FAULTS_PER_S`, default 200, major page faults/s over the window: memory-starved, so the numbers describe the starvation) |

Then come:
- **the load actually served;**
- **the six blueprint NFRs** (§2.2), each with its source;
- **client-side latency** per request, from k6;
- **server-side latency** from Micrometer histograms (bucket deltas over the measured window);
- **asynchronous pipeline times** from database timestamps: confirm → decision, capture → ledger, event → read model, event → first webhook attempt;
- **outcomes per card;**
- **resources;**
- **the invariants.**

**Every report says where it ran.** In this repository's own runs, everything (nine JVMs, MySQL, Kafka, Redis, k6) shares one 4-vCPU machine. Those numbers describe **that machine**. They are not a capacity claim for a deployment. Phase 17 runs the same scripts against AWS, with k6 on its own instance.

## Self-test

```bash
bash load-tests/selftest.sh             # ~8 min, starts the stack twice
bash load-tests/selftest.sh --offline   # seconds
```

The harness has to be able to say no. The self-test checks the percentile arithmetic and every verdict branch. It also runs two real loads that must fail:
- 1 VU for 5 payments/s must come out **INVALID**;
- an acknowledgement for a payment that doesn't exist must make **I3** fail, and the run **FAIL**.

## Grafana

When the Compose Prometheus accepts remote write (it does, with `--web.enable-remote-write-receiver`), k6 sends its metrics there. Open Grafana → *Paystream / Load test (k6)* and pick the run's `testid`.

On laptops, the services' management ports stay on loopback (P13-3), so service panels are empty there. The report's own samples are the record.
