# Phase 15: Concepts (how fast, measured honestly, and still correct)

Every lesson has the same shape, so you can connect the idea to its name:

1. **Paystream example**: something that actually happened in our system.
2. **In simple words**: the idea without jargon.
3. **The concept**: the technical name and how it works.
4. **Where in the code**: the file to open.
5. **"Ohh, so this is that"**: one line to remember it by.
6. **Interview answer**: how to say it in 30 seconds.

Design and results: [`docs/phases/phase-15-performance.md`](../phases/phase-15-performance.md) (decisions P15-1..16 in §11, what was built and measured in §12, what was deferred in §13). Run it: `bash load-tests/run.sh t1`, `bash load-tests/selftest.sh`.

---

## 1. Open vs closed workload: a slow system must not slow the test down

**Paystream example.** T1 is "7 payments per second", not "50 virtual users". When authorization fell behind, k6 kept starting 7 new payments every second anyway, and the backlog showed up as minutes of time-to-terminal.

**In simple words.** A closed test is 50 people who each wait for their answer before asking again: when the shop slows down, they ask less often, and the shop looks fine. An open test is customers arriving at the door at a fixed rate, whatever happens inside. Real customers behave like the second.

**The concept.**
- A **closed model** has a fixed number of VUs. Throughput falls when latency rises, which hides overload. That is **coordinated omission**: the test stops measuring exactly when it matters.
- An **open model** has a fixed **arrival rate** (k6 `constant-arrival-rate`, `ramping-arrival-rate`). If k6 runs out of VUs to start an arrival, it counts `dropped_iterations`. Then the stated load wasn't offered, and the run is **INVALID**.

**Where in the code.** `load-tests/k6/paystream.js` (scenarios, preallocated VU pool); `load-tests/report.sh` (`dropped_iterations` → INVALID).

**"Ohh, so this is that":** set how many arrive, not how many are waiting.

**Interview answer.** "We used an open workload model: arrival rates, not VU counts, so the generator doesn't back off when the system slows down. Any dropped iteration invalidates the run, because the load we claim wasn't actually offered."

---

## 2. Little's law: why fast answers can still mean a growing queue

**Paystream example.** Every HTTP answer took under 60 ms, yet a confirmed payment took 5 minutes to be authorized. The authorization consumer had 4 threads, and each bank call holds its thread for ~450 ms.

**In simple words.** 4 cashiers, 0.45 s per customer: at most about 9 customers a second. If 11 arrive every second, the queue grows forever, however polite and quick each cashier is.

**The concept.**
- **Little's law:** items in the system = arrival rate × time each spends there (L = λW). Turned around: capacity = concurrency / service time.
- 4 / 0.45 s ≈ 8.9 calls/s against ~11 needed (7 authorizations plus captures, refunds and inquiries). A queue fed faster than it drains grows without bound.
- The fix was 12 threads (one per partition): 12 / 0.45 ≈ 27 calls/s. Terminal p95 went from 308 s to 2.5 s.
- The same arithmetic predicts the next wall: T2 needs ~110 calls/s, and partitions cap the threads. Past that point the answer is more partitions or asynchronous bank calls, not more threads.

**Where in the code.** `services/authorization-service/src/main/resources/application.yml` (`concurrency`); `ThreadBudget.java` (inquiries never take every thread).

**"Ohh, so this is that":** throughput = threads ÷ time per call; watch the queue, not only the latency.

**Interview answer.** "Our load test showed fast HTTP responses but minutes of time-to-authorization. Consumer lag grew all window while CPU sat at 10 %. Little's law explained it: 4 threads times a 450 ms synchronous bank call gives about 9 calls a second, below the 11 we needed. Going to 12 threads, one per partition, brought p95 from 308 seconds to 2.5."

---

## 3. Find the saturated resource before you change anything

**Paystream example.** The blueprint (§13.6) predicted MySQL would be the first bottleneck. The resource view said otherwise: MySQL ~38 %, host ~52 %, authorization JVM 9 %, and one consumer group thousands of messages behind while all the others stayed near zero.

**In simple words.** Don't guess which pipe is clogged: measure where water is piling up.

**The concept.**
- The **USE method**: for each resource, look at Utilization, Saturation (queueing) and Errors.
- A thread budget, a connection pool or a partition count is a resource too, and it can saturate at 10 % CPU.
- **One change at a time, with the hypothesis written first.** Then before/after, three runs each. A difference inside the spread between runs is "no change".

**Where in the code.** `load-tests/lib.sh` (samplers: CPU per JVM, Hikari, outbox age, Kafka lag per group, MySQL status); `report.md` → "Resources".

**"Ohh, so this is that":** the bottleneck is where things queue, not where the CPU is hot.

**Interview answer.** "We sampled utilization and queueing for every resource, including Kafka lag per consumer group and connection pools. The bottleneck wasn't the database the design predicted: it was a consumer thread budget. We fixed only that, with a written hypothesis and three runs before and after."

---

## 4. A memory-starved container doesn't crash: it thrashes

**Paystream example.** One baseline run refused every payment. MySQL was at 100 % CPU, load average was 28 on 4 CPUs, and disks read 500 MB/s. Yet InnoDB served nearly everything from memory, and all data fit in the buffer pool. The container was at 1,020 of its 1,024 MiB limit.

**In simple words.** A desk too small for your papers: you spend all day putting papers in the drawer and taking them out again, and real work stops.

**The concept.**
- A cgroup memory limit counts the process's own memory plus its file pages. Near the limit, the kernel keeps evicting file pages (the binary, logs) and the process immediately reads them back: **thrashing**.
- Nothing fails cleanly. Every query slows, connection pools run out, and the layers above start timing out (merchant-service 503s, the gateway refusing API keys).
- Our cause: `temptable_max_ram` defaults to 1 GiB, the whole container limit on its own. Fix: limit 1.5 GiB and temp tables capped at 128 MB.
- **Detect it with major page faults, not memory %.** Kafka sits near its limit by design (page cache) while faulting ~0/s. The first rule we tried, "≥ 95 % of the limit", flagged the wrong container.

**Where in the code.** `deploy/docker-compose/compose.yml` (MySQL limit and flags); `load-tests/lib.sh` (`majfaults`, `thrashing`).

**"Ohh, so this is that":** at its memory limit a database doesn't die; it crawls, and everything above it times out.

**Interview answer.** "A load run collapsed with pool timeouts everywhere. The database wasn't slow on data: it was thrashing against its container memory limit, re-reading its own pages at 500 MB/s. We resized it, capped temp-table memory, and made the harness invalidate any run where a container averages over 200 major page faults per second. Memory percentage alone is misleading for page-cache-heavy services like Kafka."

---

## 5. Honest numbers: invalid, failed, missed and passed are different things

**Paystream example.** Our verdicts are INVALID (the load wasn't offered, or the environment starved), FAIL (an invariant or ≥ 1 % errors), MISSED (correct, but an NFR target missed: a finding) and PASS. T1 was MISSED ×3 before the fix and PASS ×3 after.

**In simple words.** "The test was broken", "the system was wrong", "the system was slow" and "it's fine" need different reactions. Mixing them up is how bad numbers get published.

**The concept.**
- Validity comes first: dropped iterations, a saturated generator or a thrashing container all mean the numbers describe the test rig, not the system.
- **Correctness under load:** the Phase 14 invariants run after every load run. A fast run that loses money is a failure.
- **Labelling:** one host with k6 co-located gives numbers for that machine, never a capacity claim.
- **Like-for-like:** after the fix, HTTP p99 rose 54 → 82 ms, because the workload now really captured and refunded. Comparing different work is not a regression.
- **Deferred is not done:** Phase 15 closed without the knee, T2, spike or soak runs, and §13 says so.

**Where in the code.** `load-tests/report.sh` (verdict order); `load-tests/selftest.sh` (each verdict seen, 8 mutants caught).

**"Ohh, so this is that":** a benchmark's first job is to prove it measured the system, not itself.

**Interview answer.** "Every run gets a verdict with a fixed precedence: invalid, then failed, then missed, then passed. Invariants must hold after the load, numbers are labelled single-host, and the harness itself is mutation-tested so a broken check can't produce a green run."

---

## Self-check

1. Why can a closed-model test (50 VUs) report good latency while real users would see a meltdown?
2. A consumer has 12 threads and each call takes 0.45 s. What's its capacity, and what happens at 30 calls/s?
3. CPU is at 10 % but the lag is growing. Name three resources that can saturate without CPU.
4. Why did "memory ≥ 95 % of the limit" flag Kafka wrongly, and what signal is right?
5. Before the fix POST p99 was 54 ms, after it 82 ms. Why isn't that a regression?
6. What can't we claim about Paystream's performance yet, and why?
