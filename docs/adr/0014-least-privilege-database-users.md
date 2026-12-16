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

The ledger goes further in Phase 8: `ledger_app` gets only `SELECT, INSERT` on journal tables (immutability enforced by the database). Mechanism (Phase 8 §2.7, P8-7): `deploy/docker-compose/mysql/init/02-ledger-grants.sql` revokes `UPDATE, DELETE` on `ledger_db.*` and grants them back on the four mutable tables only (`account_balances`, outbox, outbox lease, inbox). Those table-level grants include `CREATE`, because MySQL accepts a grant on a not-yet-existing table only with `CREATE`, and the init script runs before Flyway. Existing volumes: `make db-grants`.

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

Phase 8 evidence (`LedgerGrantsIT`, against the real init scripts): `ledger_app` can INSERT into all ledger tables; gets ERROR 1142 on UPDATE/DELETE of `journal_entries`, `ledger_lines` and `accounts`, on `CREATE TABLE`, `DROP TABLE` and `ALTER TABLE … DROP CHECK`; ERROR 1044 on `USE payment_db`; can UPDATE `account_balances`. Re-running the grants file leaves `SHOW GRANTS` unchanged. Mutation (no `REVOKE`): 2 tests fail.

**Lesson from Phase 8c: test the service's own statements as the restricted user.** The checks above were hand-written SQL. The service itself opened accounts with `INSERT … ON DUPLICATE KEY UPDATE id = id`, and MySQL requires the **UPDATE** privilege for that clause even when it updates nothing. Every integration test connected as the container's all-powerful user and passed; the first end-to-end run on Compose dead-lettered every capture with ERROR 1142. Fixed with a plain `INSERT` plus duplicate-key handling, and `LedgerGrantsIT` now runs `PostingService` itself as `ledger_app` (phase doc §14.2). The same applies to `INSERT IGNORE` alternatives and `REPLACE` (which needs DELETE): check each write statement against the grants, not just each table.
