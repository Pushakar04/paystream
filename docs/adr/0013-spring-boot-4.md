# ADR-0013: Spring Boot 4.2 instead of Spring Boot 3

| | |
|---|---|
| **Status** | Accepted |
| **Date** | 2026-12-13 |
| **Phase** | 1 |

## Context

The project brief specified Spring Boot 3. When implementation started (Dec 2026), the current release line was Spring Boot 4.2 (with Spring Framework 7, Jackson 3, Hibernate 7, Spring Cloud 2026.0). Spring Boot 3.5, the final 3.x line, is past its open-source support window, so new 3.x patches are only available under commercial support.

## Decision

Use **Spring Boot 4.2.0** with **Spring Cloud 2026.0.0** (the release train built for Boot 4.2), on Java 21.

## Alternatives considered

| Option | Pros | Cons |
|---|---|---|
| Spring Boot 3.5.x | Matches the brief and most tutorials | No free security patches; a new project would start with an upgrade on its backlog; a weak interview signal |
| **Spring Boot 4.2** | Supported; current APIs (`RestClient`, `ProblemDetail`, structured logging, modular starters) | Fewer tutorials; some renamed artifacts and packages |

## Differences to keep in mind (vs Boot 3 material online)

- **Modular starters:** `spring-boot-starter-webmvc` (not `-web`), `spring-boot-starter-flyway`, `spring-boot-starter-webmvc-test`. Test annotations moved, e.g. `org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc`.
- **Jackson 3:** package `tools.jackson.*` instead of `com.fasterxml.jackson.*` (annotations stay in `com.fasterxml.jackson.annotation`).
- **Testcontainers 2:** artifacts are prefixed `testcontainers-*`; classes like `org.testcontainers.mysql.MySQLContainer` are non-generic.
- **Spring Cloud Gateway** (Phase 2): the server starter is `spring-cloud-starter-gateway-server-webflux`.

## Trade-offs

We accept occasional friction translating Boot 3 examples, in exchange for a supported platform.

## Failure implications

A very new minor release (4.2.0) can carry early bugs. Mitigation: Dependabot proposes patch releases weekly; CI must pass before merging.

## Revisit when

Boot 4.2 leaves OSS support, or a later version blocks a dependency we need.
