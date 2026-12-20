# Convenience targets. Every target is a thin wrapper: the underlying commands are listed in
# README.md for Windows users without `make`.
COMPOSE      = docker compose --project-directory deploy/docker-compose -f deploy/docker-compose/compose.yml
COMPOSE_FULL = $(COMPOSE) -f deploy/docker-compose/compose.kafka-cluster.yml

.PHONY: help up up-lite down reset ps logs build test fmt run-merchant run-payment run-gateway run-acquirer run-authorization run-ledger run-recon run-notification run-reporting db-grants e2e e2e-full e2e-full-selftest e2e-12 e2e-11 e2e-10 e2e-09 e2e-08 e2e-07 e2e-06 e2e-05 e2e-04 e2e-03 e2e-02

help:           ## Show targets
	@grep -E '^[a-z-]+:.*##' $(MAKEFILE_LIST) | awk -F':.*## ' '{printf "  %-14s %s\n", $$1, $$2}'

up:             ## Infra with 3-broker Kafka (~4 GB RAM)
	$(COMPOSE_FULL) up -d

up-lite:        ## Infra with 1 Kafka broker (~2.5 GB RAM)
	$(COMPOSE) up -d

down:           ## Stop infra, keep data
	$(COMPOSE_FULL) down

reset:          ## Stop infra and DELETE all local data volumes
	$(COMPOSE_FULL) down -v

db-grants:      ## Re-apply the per-service grants (ledger append-only, notification no DELETE, reporting archive append-only, merchant audit append-only) to an existing MySQL volume (idempotent)
	$(COMPOSE) exec -T mysql sh -c 'mysql -uroot -p"$$MYSQL_ROOT_PASSWORD"' < deploy/docker-compose/mysql/init/02-ledger-grants.sql
	$(COMPOSE) exec -T mysql sh -c 'mysql -uroot -p"$$MYSQL_ROOT_PASSWORD"' < deploy/docker-compose/mysql/init/03-notification-grants.sql
	$(COMPOSE) exec -T mysql sh -c 'mysql -uroot -p"$$MYSQL_ROOT_PASSWORD"' < deploy/docker-compose/mysql/init/04-reporting-grants.sql
	$(COMPOSE) exec -T mysql sh -c 'mysql -uroot -p"$$MYSQL_ROOT_PASSWORD"' < deploy/docker-compose/mysql/init/05-merchant-grants.sql

ps:             ## Container status
	$(COMPOSE_FULL) ps

logs:           ## Follow infra logs
	$(COMPOSE_FULL) logs -f --tail=100

build:          ## Format check + unit + integration tests (needs Docker)
	./mvnw -B spotless:check verify

test:           ## Unit tests only (fast, no Docker)
	./mvnw -B test

fmt:            ## Auto-format all Java code
	./mvnw -B spotless:apply

run-merchant:   ## Run merchant-service against local infra
	./mvnw -B -pl services/merchant-service -am -DskipTests install && \
	java -jar services/merchant-service/target/merchant-service-0.1.0-SNAPSHOT.jar --spring.profiles.active=local

run-payment:    ## Run payment-service against local infra
	./mvnw -B -pl services/payment-service -am -DskipTests install && \
	java -jar services/payment-service/target/payment-service-0.1.0-SNAPSHOT.jar --spring.profiles.active=local

run-gateway:    ## Run api-gateway against local infra (needs merchant :8081, payment :8082)
	./mvnw -B -pl services/api-gateway -am -DskipTests install && \
	java -jar services/api-gateway/target/api-gateway-0.1.0-SNAPSHOT.jar --spring.profiles.active=local

run-acquirer:   ## Run the acquirer-simulator (fake bank, :8090; local-only API key)
	./mvnw -B -pl simulators/acquirer-simulator -am -DskipTests install && \
	java -jar simulators/acquirer-simulator/target/acquirer-simulator-0.1.0-SNAPSHOT.jar --spring.profiles.active=local

run-authorization: ## Run authorization-service against local infra (needs the acquirer-simulator :8090)
	./mvnw -B -pl services/authorization-service -am -DskipTests install && \
	java -jar services/authorization-service/target/authorization-service-0.1.0-SNAPSHOT.jar --spring.profiles.active=local

run-ledger:     ## Run ledger-service against local infra (after `make db-grants` on an older volume)
	./mvnw -B -pl services/ledger-service -am -DskipTests install && \
	java -jar services/ledger-service/target/ledger-service-0.1.0-SNAPSHOT.jar --spring.profiles.active=local

run-notification: ## Run notification-service against local infra (webhooks, Phase 10; after `make db-grants` on an older volume)
	./mvnw -B -pl services/notification-service -am -DskipTests install && \
	java -jar services/notification-service/target/notification-service-0.1.0-SNAPSHOT.jar --spring.profiles.active=local

run-recon:      ## Run reconciliation-service against local infra; reads ./var/acquirer-files (the simulator's activity files)
	./mvnw -B -pl services/reconciliation-service -am -DskipTests install && \
	java -jar services/reconciliation-service/target/reconciliation-service-0.1.0-SNAPSHOT.jar --spring.profiles.active=local

run-reporting:  ## Run reporting-service against local infra (CQRS read models, Phase 12; after `make db-grants` on an older volume)
	./mvnw -B -pl services/reporting-service -am -DskipTests install && \
	java -jar services/reporting-service/target/reporting-service-0.1.0-SNAPSHOT.jar --spring.profiles.active=local

e2e:            ## End-to-end check of the latest phase: security hardening, operator tokens on the management port, masked JSON logs, the local-profile guard, gateway headers + 413/431, audit rows and append-only grants on the live MySQL (starts its own notification- and reporting-service; make up-lite + db-grants + merchant + gateway)
	bash scripts/e2e/phase-13.sh

e2e-full:       ## Phase 14 full-stack failure suite: starts all nine services + the sample receiver, breaks one thing per scenario (stops Kafka, Redis, MySQL on purpose and restores them), checks invariants I1-I9 after each; report in var/e2e-report/ (make up-lite + install; nothing else on the service ports)
	bash scripts/e2e/full/run.sh

e2e-full-selftest: ## Phase 14: proves each invariant check can fail (planted violations in throwaway schemas; needs only MySQL)
	bash scripts/e2e/full/selftest.sh

e2e-12:         ## End-to-end check of Phase 12: CQRS reporting, the list and the summary through the gateway, lag metrics, verify/rebuild, reporting down and catching up (starts its own simulator, authorization-, payment-, ledger- and reporting-service; make up-lite + merchant + gateway)
	bash scripts/e2e/phase-12.sh

e2e-11:         ## End-to-end check of Phase 11: reliability on the real stack
	bash scripts/e2e/phase-11.sh

e2e-10:         ## End-to-end check of Phase 10: signed webhooks to the README's sample receiver, the retry schedule, DEAD + redelivery, secret rotation (starts its own simulator, authorization-, payment- and notification-service and the sample receiver; make up-lite + merchant + gateway)
	bash scripts/e2e/phase-10.sh

e2e-09:         ## End-to-end check of Phase 9: concurrent refunds, STUCK payment and refund resolved from the acquirer's file, discrepancies (starts its own simulator, authorization-, payment-, ledger- and reconciliation-service; make up-lite + merchant + gateway)
	bash scripts/e2e/phase-09.sh

e2e-08:         ## End-to-end check of Phase 8: captures into the ledger, balances, replay of every event (starts its own simulator, authorization-, payment- and ledger-service; make up-lite + merchant + gateway)
	bash scripts/e2e/phase-08.sh

e2e-07:         ## End-to-end check of Phase 7: the payment saga incl. chaos (starts its own simulator, authorization- and payment-service, kills one; make up-lite + merchant + gateway)
	bash scripts/e2e/phase-07.sh

e2e-06:         ## End-to-end check of Phase 6 (kills/starts its own payment-service, stops/starts all Kafka brokers and Redis; make up + merchant + gateway)
	bash scripts/e2e/phase-06.sh

e2e-05:         ## End-to-end check of Phase 5 (stops/starts one Kafka broker; make up + merchant + payment)
	bash scripts/e2e/phase-05.sh

e2e-04:         ## End-to-end check of Phase 4 (stops/starts Redis; infra + all services)
	bash scripts/e2e/phase-04.sh

e2e-03:         ## End-to-end check of Phase 3 only
	bash scripts/e2e/phase-03.sh

e2e-02:         ## End-to-end check of Phase 2 only
	bash scripts/e2e/phase-02.sh
