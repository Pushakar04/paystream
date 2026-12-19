-- merchant-service's audit trail is append-only (Phase 13, docs/phases/phase-13-security-hardening.md
-- §2.10, G5, P13-10). The V5 migration promised this "with Phase 13 hardening".
--
-- audit_events records who did what to a merchant's account (login, key created, key rotated...).
-- The app may add to it and read it, never change or delete it: someone who takes over the app's
-- database user can still add noise, but cannot erase the record of what they did.
--
-- Same pattern as 02-ledger-grants.sql: MySQL privileges only add up, so the schema-wide grant is
-- cut down to SELECT, INSERT and UPDATE/DELETE come back table by table. CREATE is in those grants
-- because this script runs before Flyway creates the tables (MySQL accepts a grant on a missing
-- table only with CREATE); it gives no ALTER or DROP.
-- SELECT ... FOR UPDATE (the merchant, refresh-token and API-key locks) needs UPDATE on that table.
--
-- A new mutable merchant table needs a line here: MerchantGrantsIT fails if one is missing.
-- Idempotent: also run by `make db-grants` against an existing volume.

REVOKE IF EXISTS UPDATE, DELETE ON merchant_db.* FROM 'merchant_app'@'%';
GRANT SELECT, INSERT ON merchant_db.* TO 'merchant_app'@'%';

GRANT CREATE, UPDATE, DELETE ON merchant_db.merchants          TO 'merchant_app'@'%';
GRANT CREATE, UPDATE, DELETE ON merchant_db.merchant_users     TO 'merchant_app'@'%';
GRANT CREATE, UPDATE, DELETE ON merchant_db.api_keys           TO 'merchant_app'@'%';  -- rotate, revoke
GRANT CREATE, UPDATE, DELETE ON merchant_db.refresh_tokens     TO 'merchant_app'@'%';  -- rotate, revoke, purge
GRANT CREATE, UPDATE, DELETE ON merchant_db.outbox_events      TO 'merchant_app'@'%';  -- published_at, cleanup
GRANT CREATE, UPDATE, DELETE ON merchant_db.outbox_relay_lease TO 'merchant_app'@'%';  -- relay leader lease
-- audit_events: deliberately absent. SELECT and INSERT only.
