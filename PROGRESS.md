# Paystream — Progress Checklist

Legend: ⬜ not started · 🟨 in progress · ✅ done (tested + documented)

| # | Phase | Status | Exit criteria met | Docs updated |
|---|---|---|---|---|
| 0 | System design blueprint | ✅ approved v1.0 | ✅ all decisions resolved | ✅ `docs/00-system-design-blueprint.md` |
| 1 | Project setup & foundation | ✅ merged, tagged `phase-01` | ✅ local (30 tests, Compose healthy, broker-kill test) | ✅ `docs/phases/phase-01-foundation.md` |
| 2 | Merchant & authentication | ✅ merged, tagged `phase-02` | ✅ local: 121 tests, E2E 13/13 (revocation in 38 ms) | ✅ `docs/phases/phase-02-merchant-auth.md`, `docs/learning/phase-02-concepts.md` |
| 3 | Payment service & DB design | ✅ merged, tagged `phase-03` | ✅ local: 346 tests (169-pair state-machine test, MySQL repository + sweeper ITs), E2E 21/21, Phase 2 E2E 13/13 | ✅ `docs/phases/phase-03-payment-core.md`, `docs/learning/phase-03-concepts.md` |
| 4 | Redis-based idempotency | ✅ merged, tagged `phase-04` | ✅ local: 392 tests; 50 parallel identical creates → 1 payment (Redis up, and Redis paused); E2E 18/18 incl. Redis stopped | ✅ `docs/phases/phase-04-idempotency.md`, `docs/learning/phase-04-concepts.md` |
| 5 | Kafka integration & event contracts | ✅ merged, tagged `phase-05` | ✅ local: 551 tests; schema-compat + round-trip (library and real broker); E2E 18/18 on 3 brokers incl. one broker stopped | ✅ `docs/phases/phase-05-kafka-contracts.md`, `docs/learning/phase-05-concepts.md` |
| 6 | Transactional outbox & reliable consumers | ✅ merged (#21, #22, #23), tagged `phase-06` | ✅ local: 642 tests; kill -9 after commit → delivered; all brokers down → APIs 2xx, drained in order; revocation via Kafka (134 ms, single E2E run); E2E 33/33 | ✅ `docs/phases/phase-06-outbox.md`, `docs/learning/phase-06-concepts.md`, ADR-0005, `docs/runbooks/outbox.md` |
| 7 | Authorization & saga orchestration | ✅ design approved (P7-1..14); 7a #24, 7b #25, 7c #26, 7d #27 merged; tag `phase-07`; exit criteria met | ✅ contracts 381, inbox 14, simulator 24, authorization-service 40, payment-service 266 unit + 87 IT; full build 1037; E2E 46 checks incl. kill -9 of authorization-service | ✅ `docs/phases/phase-07-authorization-saga.md` (§12–§15), `docs/learning/phase-07-concepts.md` |
| 8 | Double-entry ledger | ✅ design approved (P8-1..12); 8a #28, 8b #29, 8c #30 merged; tag `phase-08`; exit criteria met (random postings balance; duplicate events post once, incl. a full topic replay on Compose) | ✅ ledger-service 36 unit (5 jqwik properties, 6,300 cases) + 29 IT; 9 mutations caught across 8a–8c; E2E 34 checks incl. kill -9 and consumer-group rewind; full build 1119 | ✅ `docs/phases/phase-08-ledger.md` (§12–§14), `docs/learning/phase-08-concepts.md` |
| 9 | Refunds & reconciliation | ✅ design approved (P9-1..14); 9a #31, 9b #32, 9c #33, 9d #34 merged; tag `phase-09` (`reconciliation.outcome_resolved` with the file's details; payment-service resolution consumer, group `payment-service-resolutions`, applies it to STUCK sagas and refunds by request id; E2E `scripts/e2e/phase-09.sh`; learning doc); both exit criteria met | ✅ concurrent refunds never exceed captured (RefundApiIT, RefundPropertyTest 1,000 histories, E2E 10 parallel → 6 × 202 / 4 × 422); UNKNOWN resolved from the file (ReconciliationIT, ResolutionIT 3, E2E: STUCK payment → CAPTURED 1–2 s after the file closed, STUCK refund → SUCCEEDED via RECONCILIATION); E2E 29/29 twice; 8 mutations caught across 9a–9d; full build 1,339 | ✅ `docs/phases/phase-09-refunds-reconciliation.md` (§12–§15), `docs/learning/phase-09-concepts.md` |
| 10 | Webhooks & notification service | ✅ design approved (P10-1..15); 10a #35, 10b #36, 10c #37 merged (delivery log + redelivery API, README verification sample + sample receiver, E2E `scripts/e2e/phase-10.sh`, learning doc); both exit criteria met; tagged `phase-10` | ✅ failing endpoint follows the schedule: `DeliveryIT` (production table, test clock: on time, never early, DEAD after 11, disabled at 72 h) and E2E (503, 503, 200 at 1 s / 2 s gaps; DEAD → redelivered); README sample compiled and tested (`SampleReceiverTest`) and verifying every E2E delivery; notification-service 112 unit + 43 ITs; E2E 30/30 twice; 22 mutations caught across 10a–10c; full build 1,499 | ✅ `docs/phases/phase-10-webhooks.md` (§12–§14), `docs/learning/phase-10-concepts.md` |
| 11 | Reliability & fault tolerance | ✅ design approved (P11-1..12); ✅ **11a** merged (acquirer breakers, inquiry bulkhead, connect retry, never-received capture/refund retried); ✅ **11b** merged (database unavailable → 503 + `Retry-After`, query timeouts, confirm shedding, gateway breaker per route, local rate limit without Redis); relay query fix (`FORCE INDEX`) merged; ✅ **11c** merged (graceful shutdown: readiness DOWN + drain delay before the web server stops; F11-n fix: a DB reset mid-transaction is retried, not dead-lettered, in all five consumers; fault runner, E2E, learning doc); tagged `phase-11` | ✅ fault suite F11-a..n all pass (`scripts/fault/phase-11.sh`); E2E `phase-11.sh` 30/30 on Compose (Linux; on Windows part 3 is skipped: no SIGTERM) | ✅ `docs/phases/phase-11-reliability.md` (§12–§14), `docs/learning/phase-11-concepts.md` |
| 12 | CQRS & reporting | ✅ design approved (P12-1..12; **P12-5 withdrawn in 12a**: it contradicted P5-6, no free text in events); ✅ **12a** merged (reporting-service: event archive + inbox, order-independent projector, payment read model, 15-min stats, lag metrics; append-only archive grants); ✅ **12b** merged (`GET /v1/payments` keyset list with `starting_after`, `GET /v1/reports/summary` per IANA zone, gateway route + breaker); ✅ **12c** merged; E2E `phase-12.sh` passed on Windows (Compose) (verify/rebuild from the archive: shadow tables, gap-aware replay, projection lock row, atomic swap; `/actuator/projections`; E2E `phase-12.sh`; learning doc) | ✅ 12a: 15 unit/property + 12 ITs, 13 mutations; ✅ 12b: +8 unit + 6 ITs (F12-f with `EXPLAIN`, F12-g) + 2 gateway ITs (F12-h); 17 mutations, all caught; ✅ 12c: 12 ITs (F12-i/j exit criteria, F12-k, F12-l) + 2 grants ITs; 12 mutations, all caught (4 after new tests) | ✅ `docs/phases/phase-12-cqrs-reporting.md` (§12–§14), `docs/learning/phase-12-concepts.md` |
| 13 | Security hardening | ✅ design approved (P13-1..12; STRIDE threat model, 8 gaps); 🟡 **13a** in review (operator tokens + audit on every actuator endpoint; reconciliation was open, reporting's ops endpoint unusable since 12b, §12.1; P13-3 loopback not built, §12.3) · ⬜ 13b log masking, secrets · ⬜ 13c supply chain, audit, gateway headers | 🟡 13a: 15 unit + 6 starter ITs + 3 service ITs (full build 1,661 tests); 10 mutations, all caught (3 after new tests) | 🟡 `docs/phases/phase-13-security-hardening.md`, `docs/security/threat-model.md`, `docs/security/checklist.md` |
| 14 | Integration & failure testing | ⬜ | ⬜ | ⬜ |
| 15 | Load & performance testing | ⬜ | ⬜ | ⬜ |
| 16 | Dockerization & CI/CD | ⬜ | ⬜ | ⬜ |
| 17 | Cloud deployment | ⬜ | ⬜ | ⬜ |
| 18 | Monitoring, optimization & documentation | ⬜ | ⬜ | ⬜ |

## Backlog (not yet scheduled in a phase)
| Item | Origin | Notes |
|---|---|---|
| Per-merchant settings (model, API, `merchant.settings_changed` event, payment-service projection) | Phase 3 P3-4, deferred by Phase 6 P6-10 | Schedule together with merchant suspension (Phase 13 at the latest). Until then amount limits are platform config |
| Outbox/DLT admin endpoints (`/admin/v1/outbox/stats`, DLT replay) | Blueprint FR-12, deferred by Phase 6 P6-11 | Needs the admin identity model (Phase 13). Metrics + runbook meanwhile |

## Benchmark evidence log
No benchmarks have been run yet. Every capacity figure in the docs is a **theoretical estimate**.

| Date | Environment (local/cloud/simulated) | Scenario | Result | Link |
|---|---|---|---|---|
| 2026-12-13 | Local (cloud dev container, 4 vCPU / 15 GB) | Kafka 3-broker: stop 1 broker, produce acks=all | Succeeded with ISR {1,2}; ISR back to {1,2,3} after restart (functional, not a performance figure) | [Phase 1 §9](docs/phases/phase-01-foundation.md) |

## ADR index (to be written as files in `docs/adr/`)
Written: [ADR-0005 Transactional outbox](docs/adr/0005-transactional-outbox.md) · [ADR-0013 Spring Boot 4](docs/adr/0013-spring-boot-4.md) · [ADR-0014 Least-privilege DB users](docs/adr/0014-least-privilege-database-users.md)

Still summarized in the blueprint §20 (each gets its own file in the phase that implements it):
ADR-001 Kafka vs RabbitMQ · ADR-002 MySQL vs MongoDB · ADR-003 Redis + DB idempotency · ADR-004 Saga vs 2PC · ADR-006 CQRS · ADR-007 Event-driven ≠ event sourcing · ADR-008 Async confirm · ADR-009 UUIDv7 · ADR-010 Kubernetes deferred · ADR-011 DB-scheduled webhook retries · ADR-012 READ COMMITTED
