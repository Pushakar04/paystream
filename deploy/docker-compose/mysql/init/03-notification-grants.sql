-- notification_app: no DELETE (Phase 10 design §4). An endpoint is deleted by a status change, and
-- the delivery log is kept; purging old deliveries is a later job with its own grant (Phase 14).
-- Idempotent: `make db-grants` re-applies it to an existing volume.
REVOKE IF EXISTS DELETE ON notification_db.* FROM 'notification_app'@'%';
GRANT SELECT, INSERT, UPDATE ON notification_db.* TO 'notification_app'@'%';
