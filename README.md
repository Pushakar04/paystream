# Paystream

[![ci](../../actions/workflows/ci.yml/badge.svg)](../../actions/workflows/ci.yml)

A distributed payment processing platform built as an engineering portfolio project: idempotent payment APIs, orchestrated sagas, transactional outbox, double-entry ledger, signed webhooks and reconciliation.

**Stack:** Java 21 · Spring Boot 4.2 · Kafka 4 (KRaft) · MySQL 8.4 · Redis 7 · Testcontainers · Prometheus/Grafana · Docker · AWS

> **Status:** Phase 1 of 18 (foundation). See [PROGRESS.md](PROGRESS.md).
> **No performance claims** are made until benchmarks are recorded in `docs/benchmarks/`.

## Documentation

| Doc | |
|---|---|
| [System Design Blueprint](docs/00-system-design-blueprint.md) | Requirements, capacity estimates, HLD/LLD, events, saga, security, deployment, roadmap |
| [Phase docs](docs/phases/) | What each phase built, why, how it was tested |
| [ADRs](docs/adr/) | Architecture decision records |
| [Git workflow](docs/git-workflow.md) | Branching, commits, what (not) to push |
| [Learning notes](docs/learning/) | The concepts behind each phase, explained from first principles, with interview answers |

## Quick start (local)

Prerequisites: Java 21, Docker (Docker Desktop: give it ≥ 6 GB RAM), ~16 GB RAM machine recommended.

```bash
cp deploy/docker-compose/.env.example deploy/docker-compose/.env
```
```bash
make up          # infra with 3 Kafka brokers; or `make up-lite` for 1 broker
```
**MySQL volume created before Phase 8 (or Phase 10)?** The ledger's append-only grants and notification-service's no-DELETE grants are set when the volume is first created. Apply them once to an existing volume (idempotent):
```bash
make db-grants
```
```bash
make build       # format check + all tests (Testcontainers needs Docker)
```
```bash
make run-merchant   # terminal 1: merchant-service on :8081
```
```bash
make run-payment    # terminal 2: payment-service on :8082
```
```bash
make run-gateway    # terminal 3: api-gateway on :8080, the public entry point
```
```bash
make e2e            # terminal 4: payments through the authorization saga against the fake bank, incl. authorization-service killed mid-POST (Phase 7)
```
The Phase 7 check runs **its own** payment-service, authorization-service and acquirer-simulator (with short timeouts; it `kill -9`s and restarts authorization-service, about 3 minutes in all), so stop the one in terminal 2 first; merchant-service and the gateway stay up. Build everything first (`./mvnw -DskipTests install`). Earlier phases:
```bash
make e2e-06         # events through the outbox (kills its own payment-service, stops all brokers and Redis) and key revocation over Kafka (Phase 6)
```
```bash
make e2e-05         # Kafka topics + broker round trip, incl. one broker stopped (Phase 5)
```
```bash
make e2e-04         # idempotency through the gateway, incl. a Redis outage (Phase 4)
```

Without `make` (e.g. Windows):

```bash
docker compose --project-directory deploy/docker-compose -f deploy/docker-compose/compose.yml -f deploy/docker-compose/compose.kafka-cluster.yml up -d
```
```bash
./mvnw spotless:check verify
```

**Port 3306 (or 6379, 3000...) already in use?** Set e.g. `MYSQL_HOST_PORT=3307` in `deploy/docker-compose/.env`, then run services with the environment variable `DB_PORT=3307`.

| URL | What |
|---|---|
| http://localhost:8080 | **api-gateway**: the public API (`/v1/...`). Clients call this, not the services |
| http://localhost:8180/actuator/health | api-gateway health (management port, never public) |
| http://localhost:8081/actuator/health | merchant-service health |
| http://localhost:8082/actuator/health | payment-service health |
| http://localhost:8184/actuator/health | ledger-service health (`make run-ledger`). Books captures from Kafka; `GET /v1/balances` goes through the gateway (start ledger-service before checking balances) |
| http://localhost:8185/actuator/health | notification-service health (`make run-notification`). Webhook endpoints: `/v1/webhook-endpoints` through the gateway. The local profile allows `http://localhost` URLs for **test-mode** endpoints only. Since 10b it consumes `payment.events` (needs Kafka, `make up`) and POSTs signed webhooks; how to verify a signature comes with 10c |
| http://localhost:3000 | Grafana (admin / `GRAFANA_ADMIN_PASSWORD` from `.env`) → *Paystream / Service Overview* |
| http://localhost:9090 | Prometheus |
| http://localhost:8089 | Kafka UI (start with `--profile tools`) |

## Repository layout

```
libs/        shared technical libraries (ids, error contract, event contracts, outbox, inbox, test containers)
services/    deployable Spring Boot services
simulators/  stand-ins for external systems (acquirer-simulator: the fake bank, port 8090)
deploy/      docker-compose (and later terraform, k8s)
observability/  prometheus + grafana dashboards as code
docs/        blueprint, phases, ADRs
```
