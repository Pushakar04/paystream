-- The ledger's books are append-only (Phase 8, docs/phases/phase-08-ledger.md §2.7, ADR-0014).
--
-- 01-create-service-databases.sh gives every <svc>_app SELECT, INSERT, UPDATE, DELETE on its whole
-- schema. For ledger_app that is cut down to SELECT, INSERT database-wide; UPDATE and DELETE come
-- back only on the tables that really change. journal_entries, ledger_lines and accounts get no
-- UPDATE and no DELETE: a mistake is fixed with a reversal entry, never by editing history.
--
-- Why CREATE appears below: MySQL privileges only add up, so the mutable tables need table-level
-- grants, and this script runs when the volume is created, BEFORE Flyway creates any table. MySQL
-- accepts a grant on a table that doesn't exist yet only if it includes CREATE. It lets ledger_app
-- create these four tables if they are missing, which is harmless; it gives no ALTER or DROP.
--
-- Idempotent: also run by `make db-grants` against an existing volume.

REVOKE IF EXISTS UPDATE, DELETE ON ledger_db.* FROM 'ledger_app'@'%';
GRANT SELECT, INSERT ON ledger_db.* TO 'ledger_app'@'%';

GRANT CREATE, UPDATE, DELETE ON ledger_db.account_balances   TO 'ledger_app'@'%';  -- running balances
GRANT CREATE, UPDATE, DELETE ON ledger_db.outbox_events      TO 'ledger_app'@'%';  -- published_at, cleanup (8b)
GRANT CREATE, UPDATE, DELETE ON ledger_db.outbox_relay_lease TO 'ledger_app'@'%';  -- relay leader lease (8b)
GRANT CREATE, UPDATE, DELETE ON ledger_db.processed_events   TO 'ledger_app'@'%';  -- inbox purge (8b)
