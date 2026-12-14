-- Phase 2: audit trail. Written in the same transaction as the action it records.
-- No foreign keys on purpose: audit rows must outlive (and never block) changes to what they
-- describe. Append-only enforcement (REVOKE UPDATE, DELETE) comes with Phase 13 hardening.

CREATE TABLE audit_events (
    id          BINARY(16)  NOT NULL,
    merchant_id BINARY(16)  NOT NULL,
    actor_type  VARCHAR(16) NOT NULL,
    actor_id    BINARY(16)  NULL,
    action      VARCHAR(48) NOT NULL,
    target_type VARCHAR(32) NULL,
    target_id   BINARY(16)  NULL,
    ip_address  VARCHAR(45) NULL,
    request_id  VARCHAR(64) NULL,
    details     JSON        NULL,
    created_at  DATETIME(6) NOT NULL,
    CONSTRAINT pk_audit_events PRIMARY KEY (id),
    CONSTRAINT ck_audit_events_actor CHECK (actor_type IN ('USER', 'API_KEY', 'SYSTEM'))
) ENGINE = InnoDB;

-- UUIDv7 ids are time-ordered, so (merchant_id, id) serves "newest first" and keyset (cursor)
-- pagination: WHERE merchant_id = ? AND id < :cursor ORDER BY id DESC LIMIT n.
CREATE INDEX ix_audit_events_merchant ON audit_events (merchant_id, id);
