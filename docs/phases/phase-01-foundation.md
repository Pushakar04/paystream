# Phase 1 — Project Setup & Architecture Foundation

| | |
|---|---|
| **Status** | ✅ Complete (exit criteria verified 2026-12-13, see §9) |
| **Branch / PR** | `phase/01-foundation` → `main`, tag `phase-01` |
| **Builds on** | [System Design Blueprint](../00-system-design-blueprint.md) v1.0 |

---

## 1. Business problem

None directly: Phase 1 delivers no merchant-visible feature. It removes three risks that would otherwise slow down every later phase:

1. **Inconsistency.** Eight services written over months drift apart in error formats, ID formats, logging and config, and clients integrating against them suffer.
2. **"Works on my machine."** Without reproducible infrastructure and tests against real databases, bugs in SQL, isolation levels and Kafka configuration appear only in production.
3. **Unsafe defaults.** A shared database user with DDL rights, secrets in Git, or `open-in-view` lazy loading are easy to introduce early and expensive to remove later.

## 2. System design

```mermaid
flowchart TB
    subgraph REPO["Maven multi-module repository"]
        PARENT["paystream-parent<br/>Boot 4.2 + Cloud 2026.0 BOMs,<br/>Surefire, Failsafe, Spotless, Enforcer"]
        COMMON["libs/paystream-common<br/>pure Java: UuidV7, PublicIds, ErrorCode"]
        WEB["libs/paystream-web-starter<br/>auto-config: problem+json, X-Request-Id"]
        TS["libs/paystream-test-support<br/>Testcontainers: MySQL, Kafka, Redis"]
        MER["services/merchant-service<br/>skeleton: actuator, JPA, Flyway"]
    end
    PARENT --> COMMON
    PARENT --> WEB
    PARENT --> TS
    PARENT --> MER
    WEB --> COMMON
    MER --> WEB
    MER -.test scope.-> TS
```

**Local development topology (Phase 1)**

```mermaid
flowchart LR
    subgraph HOST["Your laptop"]
        IDE["IDE / mvnw<br/>merchant-service :8081<br/>profile=local"]
        subgraph DC["Docker Compose: project paystream"]
            MY[("MySQL 8.4 :3306<br/>7 schemas, 14 users")]
            RE[("Redis 7.4 :6379")]
            K1[("kafka-1 :9092")]
            K2[("kafka-2 :9094<br/>cluster overlay")]
            K3[("kafka-3 :9095<br/>cluster overlay")]
            PR["Prometheus :9090"]
            GR["Grafana :3000"]
            KU["Kafka UI :8089<br/>profile tools"]
        end
    end
    IDE -->|"merchant_app (DML)<br/>merchant_migrator (DDL)"| MY
    PR -->|"scrape /actuator/prometheus<br/>via host.docker.internal"| IDE
    GR --> PR
    KU --> K1
```

**Port map** (reserved now, so later phases don't collide):

| Port | Component | | Port | Component |
|---|---|---|---|---|
| 8080 | api-gateway | | 8086 | reconciliation-service |
| 8081 | merchant-service | | 8087 | reporting-service |
| 8082 | payment-service | | 8089 | Kafka UI |
| 8083 | authorization-service | | 8090 | acquirer-simulator |
| 8084 | ledger-service | | 3000 / 9090 | Grafana / Prometheus |
| 8085 | notification-service | | 3306 / 6379 / 9092,9094,9095 | MySQL / Redis / Kafka |

## 3. Technology choices made in this phase

| Choice | Why | Alternative rejected |
|---|---|---|
| **Spring Boot 4.2 / Spring Cloud 2026.0** | Supported line in Dec 2026 ([ADR-0013](../adr/0013-spring-boot-4.md)) | Boot 3.5: outside free OSS support |
| **Maven multi-module monorepo** | One build, atomic cross-module changes, shared CI; services stay independently deployable artifacts | Repo-per-service: version-sync overhead for a single developer |
| **Shared libs = technical only** | IDs, error contract, test infra are true cross-cutting concerns | Shared domain entities: the "distributed monolith" trap |
| **Custom Spring Boot starter** | Zero-code adoption: add the dependency and get the contract. Services can override any bean | Copy-paste per service: drift guaranteed |
| **RFC 9457 `ProblemDetail`** | Standard, built into Spring 7, supported by client tooling | Ad-hoc `{ "error": "..." }`: every client writes a custom parser |
| **UUIDv7 + Crockford Base32 public IDs** | Time-ordered keys (InnoDB-friendly), globally unique, typed, not enumerable | Auto-increment: leaks business volume and is guessable |
| **Testcontainers 2 + `@ServiceConnection`** | Tests hit real MySQL 8.4 with production flags | H2: different SQL dialect, locking and isolation behaviour, so false confidence |
| **Flyway** | Versioned SQL, simple, plain SQL is reviewable | Liquibase: more power than we need; Hibernate `ddl-auto=update`: never for production |
| **Two DB users per service** | Least privilege ([ADR-0014](../adr/0014-least-privilege-database-users.md)) | One all-powerful user |
| **Spring Boot native structured logging** (`logstash` JSON) | No extra dependency; MDC fields (request_id) included automatically | logstash-logback-encoder: no longer necessary |
| **Spotless + google-java-format (AOSP)** | Formatting is enforced by CI, so code review focuses on design | Checkstyle-only: style arguments in reviews |
| **Kafka KRaft, 1 or 3 brokers** | No ZooKeeper (removed in Kafka 4). 3 brokers let us test real replication | ZooKeeper-based images: obsolete |
| **Platform threads for now** | Java 21 virtual threads can *pin* carrier threads inside `synchronized`; we will measure before enabling (Phase 15) | Enabling virtual threads blindly |

## 4. Database design in this phase

No business tables yet. What exists:

| Database | Migrator user (Flyway, DDL) | App user (runtime, DML only) |
|---|---|---|
| merchant_db | merchant_migrator | merchant_app |
| payment_db | payment_migrator | payment_app |
| authorization_db | authorization_migrator | authorization_app |
| ledger_db | ledger_migrator | ledger_app |
| notification_db | notification_migrator | notification_app |
| recon_db | recon_migrator | recon_app |
| reporting_db | reporting_migrator | reporting_app |

Server settings (in `compose.yml`, mirrored in `MySqlContainerConfig`): `READ-COMMITTED` isolation (ADR-0012), `innodb_flush_log_at_trx_commit=1` + `sync_binlog=1` (no committed transaction lost on crash), UTC, utf8mb4, slow-query log at 100 ms.

**Migration rules** (apply to every service from now on):
1. Never edit a migration that has been merged to `main`. Add a new one.
2. **Expand → migrate → contract:** never drop or rename a column in the same release that stops using it.
3. Each migration must be safe while the previous app version is still serving traffic (rolling deploys).

## 5. API & contract decisions

**Error contract** (all services, via `paystream-web-starter`):

```json
{
  "type": "https://docs.paystream.dev/errors/resource-not-found",
  "title": "Resource not found",
  "status": 404,
  "detail": "No static resource v1/nope.",
  "code": "RESOURCE_NOT_FOUND",
  "request_id": "req_01M9R4SB3VEEY851GVG838WNKJ"
}
```
(That is a real response captured from the running service.)

**ID contract:** `<prefix>_<26 chars Crockford Base32 of a UUIDv7>`. Prefixes: `mer usr key pay re evt whe req`. Lexicographic order = creation order.

**Request ID contract:** `X-Request-Id` accepted if it matches `^[A-Za-z0-9_-]{1,64}$`, otherwise replaced; always echoed; present in every log line and error body.

## 6. Code walkthrough

### `paystream-common` (no Spring allowed)

| Class | Role | Points to understand |
|---|---|---|
| `UuidV7` | Generates RFC 9562 v7 UUIDs | Why time-ordered keys matter for a *clustered* index (InnoDB stores rows in PK order). Why we use a library instead of hand-rolling it |
| `PublicIds` | UUID ↔ `pay_...` | Bit manipulation over a 128-bit value held in two `long`s; `>>>` (unsigned shift) vs `>>`; the 5-bit group that straddles the two longs; why the first char must be ≤ 7 (26×5 = 130 bits); strict decoding |
| `IdPrefix` | Public prefixes | Prefixes are API contract: never rename |
| `ErrorCode` | Stable error catalogue | Clients branch on `code`, never on `detail`. `fromHttpStatus` maps framework errors |
| `PaystreamException` | Base for expected errors | Expected (4xx: log INFO, no stack trace) vs unexpected (5xx: log ERROR with stack trace, generic message to the client) |

### `paystream-web-starter`

| Class | Role | Points to understand |
|---|---|---|
| `PaystreamWebAutoConfiguration` | Registers the beans | `@AutoConfiguration` + the `AutoConfiguration.imports` file; `@ConditionalOnWebApplication(SERVLET)` (the reactive gateway won't load it); `@ConditionalOnMissingBean` lets services override |
| `RequestIdFilter` | Request ID lifecycle | `OncePerRequestFilter` (runs once even on error dispatches); `HIGHEST_PRECEDENCE` order; **MDC cleanup in `finally`**, because Tomcat reuses threads and a stale MDC would mislabel the next request's logs; header validation prevents **log injection** (a newline in a header could forge log lines; there's a test for it) |
| `ProblemDetailsExceptionHandler` | Error contract | Extends `ResponseEntityExceptionHandler` so *framework* errors (405, 415, malformed JSON, 404) get the same shape. `handleExceptionInternal` is the single enrichment point. 5xx details are replaced so internals never leak (the test asserts that a password in an exception message does not reach the client) |
| `JsonNames` | camelCase → snake_case | Validation errors name the field the client actually sent |

### `paystream-test-support`

`ContainerImages` pins the same image tags as Compose. `MySqlContainerConfig`, `KafkaContainerConfig` and `RedisContainerConfig` are `@TestConfiguration` classes exposing containers as beans with `@ServiceConnection`, which wires Boot's `DataSource`, Kafka and Redis connection details automatically. Spring's test-context caching means one container per distinct context, shared across test classes.

### `merchant-service` (skeleton)

`application.yml` choices worth defending in an interview:

- `spring.jpa.open-in-view: false`: Boot's default (`true`) keeps a DB connection for the *whole* HTTP request, including JSON serialization, and hides N+1 lazy loading. Under load that exhausts the connection pool.
- `hibernate.ddl-auto: validate`: Flyway owns the schema; Hibernate only verifies that entities match.
- Hikari pool of 10 with a 2 s `connection-timeout`: fail fast rather than queue requests forever (blueprint §13.1).
- `server.shutdown: graceful`: in-flight requests finish on SIGTERM during rolling deploys.
- Placeholders without defaults (`${DB_HOST}`) make a misconfigured environment **fail at startup**, not at the first payment.
- `percentiles-histogram` for `http.server.requests` publishes histogram buckets, so p95/p99 can be computed *across instances* in Prometheus. Client-side percentiles can't be aggregated.

## 7. Tests

| Module | Test | Kind | What it proves |
|---|---|---|---|
| common | `PublicIdsTest` (14) | Unit | Round-trip of 10k random + extreme UUIDs; known vectors; ordering preserved; v7 version/variant bits; strict rejection of 7 malformed forms; wrong-type prefix rejected |
| common | `ErrorCodeTest` (3) | Unit | Slugs, status mapping, all codes are 4xx/5xx |
| web-starter | `PaystreamWebAutoConfigurationTest` (8) | Spring context + MockMvc | Auto-config activates without component scan; request ID generate/propagate/sanitize; business error, validation error (snake_case fields), malformed JSON, 404, 405 all share the contract; no leakage on 500 |
| web-starter | `JsonNamesTest` (1) | Unit | Nested path conversion |
| merchant-service | `MerchantServiceSmokeIT` (4) | Integration (Testcontainers MySQL 8.4, real HTTP) | Boot + Flyway against real MySQL; readiness UP; Prometheus metrics incl. Hikari; problem+json over real Tomcat |

**Total: 30 tests, all green.** Run: `./mvnw verify` (needs Docker), or `./mvnw test` for unit tests only.

## 8. Failure scenarios (local platform)

| Scenario | What happens | Mitigation |
|---|---|---|
| MySQL not ready when a service starts | Hikari fails → startup fails | Compose healthchecks; services retry by restarting (Phase 16 adds `depends_on: service_healthy`) |
| You change `mysql/init/*.sh` | Nothing! Init scripts run only on an **empty** volume | `make reset` (deletes data) |
| Switching lite ↔ cluster Kafka | KRaft metadata records the voter set; reusing a volume with a different quorum fails | The cluster overlay uses a separate volume for kafka-1 |
| Laptop memory pressure | Containers OOM-killed, Kafka unstable | Memory limits per container; use `make up-lite` (~2.5 GB) when running many services |
| Port already in use (3306, 6379...), e.g. a Windows MySQL service | `bind: Only one usage of each socket address` and the container fails to start | Stop the other program, **or** set `MYSQL_HOST_PORT=3307` (etc.) in `.env` and run the service with `DB_PORT=3307` |
| Redis full | Writes **fail** (`noeviction`) rather than silently dropping idempotency keys | Monitor memory (Phase 4) |
| Kafka broker dies (cluster mode) | Verified: with RF=3 / min ISR=2, `acks=all` writes still succeed with 2 brokers; ISR shrinks to {1,2} and returns to {1,2,3} when the broker rejoins | Phase 14 adds automated broker-kill tests |
| Prometheus can't reach a host-run service | Target DOWN | `host.docker.internal:host-gateway` mapping (works on Linux, macOS, Windows) |

## 9. Exit criteria — evidence

| Criterion | Evidence (2026-12-13, Linux container: 4 vCPU, 15 GB) |
|---|---|
| `docker compose up` healthy | All containers healthy, lite and 3-broker modes |
| DB isolation enforced | `merchant_app` → `CREATE TABLE` denied (ERROR 1142); `merchant_app` → `payment_db` denied (ERROR 1044); `flyway_schema_history.installed_by = merchant_migrator` |
| Service runs against Compose | merchant-service started in 3.9 s; readiness `UP` |
| Observability wired | Prometheus target `up`; dashboard provisioned. Screenshot: `docs/images/phase-01-grafana-service-overview.png` |
| Kafka cluster tolerates one broker loss | RF=3 topic, broker 3 stopped, `acks=all` produce/consume succeeded, ISR recovered |
| Tests green | 30/30 via `mvn verify` |
| CI green | ✅ GitHub Actions run 49139579630: build + tests, compose validation, secret scan all passed (first attempt failed downloading Maven from repo.maven.apache.org on the runner; re-run passed) |

![Grafana service overview](../images/phase-01-grafana-service-overview.png)

## 10. Interview questions for this phase

The concepts behind these questions are taught in [learning/phase-01-concepts.md](../learning/phase-01-concepts.md).

1. Why does InnoDB care whether your primary key is random (UUIDv4) or time-ordered (UUIDv7)? What is a page split?
2. `open-in-view` defaults to `true` in Spring Boot. What problem does it cause under load, and how would you detect it in Grafana?
3. Why do client-side (in-JVM) percentiles not aggregate across 3 instances, while Prometheus histograms do?
4. Why is H2 a poor substitute for MySQL in integration tests for *this* project specifically? Name two concrete differences.
5. What could go wrong if `RequestIdFilter` didn't clear the MDC in `finally`?
6. Your Hikari pool is 10 and you run 6 instances of each of 8 services against one MySQL with `max_connections=300`. Is that safe? What's the formula, and what would you change?
7. Redis is configured `noeviction`. Argue for and against `allkeys-lru` for an idempotency store.
