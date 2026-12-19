-- reporting-service's event archive is append-only (Phase 12, docs/phases/phase-12-cqrs-reporting.md
-- §2.4, §4, P12-2).
--
-- event_log is the source every rebuild replays. reporting_app may add to it and read it, never
-- change or delete it: a bug in the projector can then always be fixed by fixing the code and
-- rebuilding, because the facts are still there. The projections themselves are updated in place.
--
-- Same pattern as 02-ledger-grants.sql: cut reporting_app down to SELECT, INSERT database-wide,
-- then give UPDATE and DELETE back on the tables that change. CREATE is needed because this runs
-- before Flyway creates the tables (MySQL accepts a grant on a missing table only with CREATE).
--
-- Idempotent: also run by `make db-grants` against an existing volume.

REVOKE IF EXISTS UPDATE, DELETE ON reporting_db.* FROM 'reporting_app'@'%';
GRANT SELECT, INSERT ON reporting_db.* TO 'reporting_app'@'%';

GRANT CREATE, UPDATE, DELETE ON reporting_db.payment_read_model TO 'reporting_app'@'%';  -- merged rows
GRANT CREATE, UPDATE, DELETE ON reporting_db.merchant_stats_15m TO 'reporting_app'@'%';  -- counters
