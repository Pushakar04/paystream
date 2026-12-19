-- Phase 13c: who changed a webhook endpoint, and when (docs/phases/phase-13-security-hardening.md
-- §2.10, §4, G6, P13-10). Written in the same transaction as the change it records, so a change
-- that rolls back leaves no row, and a row means the change happened.
--
-- Append-only: notification_app gets SELECT and INSERT on this table, never UPDATE or DELETE
-- (deploy/docker-compose/mysql/init/03-notification-grants.sql, NotificationGrantsIT).
-- No foreign keys on purpose, as merchant-service's audit_events: the record must outlive what it
-- describes. Never a secret in details: field names and non-secret values only.

CREATE TABLE audit_events (
  id          BINARY(16)  NOT NULL,                 -- UUIDv7: time-ordered
  merchant_id BINARY(16)  NOT NULL,
  livemode    BOOLEAN     NOT NULL,
  actor_type  VARCHAR(16) NOT NULL,                 -- USER | API_KEY (from the passport)
  actor_id    BINARY(16)  NOT NULL,                 -- the user or the API key
  action      VARCHAR(48) NOT NULL,                 -- webhook_endpoint.created, ...
  target_type VARCHAR(32) NOT NULL,                 -- webhook_endpoint | webhook_delivery
  target_id   BINARY(16)  NOT NULL,
  details     JSON        NULL,
  client_ip   VARCHAR(45) NULL,
  request_id  VARCHAR(64) NULL,
  created_at  DATETIME(6) NOT NULL,
  CONSTRAINT pk_audit_events PRIMARY KEY (id),
  CONSTRAINT ck_audit_events_actor CHECK (actor_type IN ('USER', 'API_KEY'))
) ENGINE = InnoDB;

-- "this merchant's changes, newest first", the same keyset shape as merchant-service's.
CREATE INDEX ix_audit_events_merchant ON audit_events (merchant_id, id);
