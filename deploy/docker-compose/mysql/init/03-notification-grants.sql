-- notification_app: no DELETE (Phase 10 design §4). An endpoint is deleted by a status change, and
-- the delivery log is kept; purging old deliveries is a later job with its own grant (Phase 14).
--
-- One exception: processed_events (the inbox, 10b). Its purge job deletes records older than the
-- retention, like every consumer's. MySQL privileges only add up, so DELETE comes back as a
-- table-level grant; CREATE is in it because this script runs before Flyway creates the table, and
-- MySQL accepts a grant on a missing table only with CREATE (see 02-ledger-grants.sql).
--
-- Idempotent: `make db-grants` re-applies it to an existing volume.
REVOKE IF EXISTS DELETE ON notification_db.* FROM 'notification_app'@'%';
GRANT SELECT, INSERT, UPDATE ON notification_db.* TO 'notification_app'@'%';
GRANT CREATE, DELETE ON notification_db.processed_events TO 'notification_app'@'%';  -- inbox purge (10b)
