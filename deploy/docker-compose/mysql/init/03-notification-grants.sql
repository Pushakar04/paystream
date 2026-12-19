-- notification_app: no DELETE (Phase 10 design §4). An endpoint is deleted by a status change, and
-- the delivery log is kept; purging old deliveries is a later job with its own grant (Phase 14).
--
-- Phase 13c (docs/phases/phase-13-security-hardening.md §2.10, G6): audit_events is append-only,
-- so UPDATE is no longer schema-wide either. Same pattern as 02-ledger-grants.sql: MySQL
-- privileges only add up, so the schema-wide grant is cut to SELECT, INSERT and the rest comes back
-- table by table. A side effect, on purpose: the event bodies (webhook_events) and the record of
-- every attempt (webhook_delivery_attempts) become append-only too; nothing ever changed them.
--
--   webhook_endpoints   UPDATE   PATCH, rotate, delete-by-status, auto-disable
--   webhook_deliveries  UPDATE   claim, lease, outcome, redelivery (FOR UPDATE SKIP LOCKED needs it)
--   processed_events    DELETE   the inbox purge (10b)
--
-- CREATE is in each table grant because this script runs before Flyway creates the tables, and
-- MySQL accepts a grant on a missing table only with CREATE (it gives no ALTER or DROP).
-- A new table that the app changes needs a line here: NotificationGrantsIT fails if one is missing.
--
-- Idempotent: `make db-grants` re-applies it to an existing volume.
REVOKE IF EXISTS UPDATE, DELETE ON notification_db.* FROM 'notification_app'@'%';
GRANT SELECT, INSERT ON notification_db.* TO 'notification_app'@'%';
GRANT CREATE, UPDATE ON notification_db.webhook_endpoints TO 'notification_app'@'%';
GRANT CREATE, UPDATE ON notification_db.webhook_deliveries TO 'notification_app'@'%';
GRANT CREATE, DELETE ON notification_db.processed_events TO 'notification_app'@'%';  -- inbox purge (10b)
-- audit_events, webhook_events, webhook_delivery_attempts: SELECT and INSERT only.
