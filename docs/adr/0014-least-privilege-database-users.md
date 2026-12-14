# ADR-0014: Two database users per service (migrator + app)

| | |
|---|---|
| **Status** | Accepted |
| **Date** | 2026-12-13 |
| **Phase** | 1 |

## Context

Each service owns a private schema (database-per-service, blueprint §8.1). Something must create and evolve tables (Flyway) and something must read and write rows at runtime (the application). If one user does both, every runtime vulnerability (SQL injection, a compromised dependency, a buggy native query) also gets `DROP TABLE` and `ALTER` rights.

## Decision

For every service `<svc>`:

| User | Grants | Used by |
|---|---|---|
| `<svc>_migrator` | `SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, DROP, INDEX, REFERENCES` on `<svc>_db.*` | Flyway at startup (`spring.flyway.user`) |
| `<svc>_app` | `SELECT, INSERT, UPDATE, DELETE` on `<svc>_db.*` | The running application (`spring.datasource.username`) |

Neither user has rights on any other service's schema. Isolation between services is **enforced by MySQL grants**, not only by convention.

The ledger goes further in Phase 8: `ledger_app` gets only `SELECT, INSERT` on journal tables (immutability enforced by the database).

## Alternatives considered

| Option | Pros | Cons |
|---|---|---|
| One user per service | Simple | Runtime has DDL rights |
| One shared user for all services | Simplest | Any service can read or corrupt any other's data. Defeats database-per-service |
| **Two users per service** | Least privilege, verifiable | More credentials to manage |
| Migrations as a separate pipeline job (no DDL creds in the app at all) | Strongest isolation | More deployment machinery. Planned for the ECS production design (one-off migration task) |

## Trade-offs

More secrets. Locally, the same placeholder password is used across services for convenience. In AWS each pair is a distinct secret in Secrets Manager.

## Failure implications

The migrator credentials are still loaded by the app at startup (portfolio deployment). In production, run migrations as a separate task so the app container never holds DDL credentials.

## Verification

Phase 1 evidence: `merchant_app` gets ERROR 1142 on `CREATE TABLE` and ERROR 1044 on `payment_db`; `flyway_schema_history.installed_by = merchant_migrator`.
