-- Phase 2: merchants and their dashboard users.
--
-- Conventions (blueprint §8, ADR-0014):
--   * ids are UUIDv7 in BINARY(16): time-ordered, so inserts append to the B-tree instead of
--     splitting random pages; exposed publicly as prefixed Base32 ids (mer_..., usr_...).
--   * enums are VARCHAR + CHECK: readable in SQL, and adding a value is a cheap ALTER.
--   * timestamps are DATETIME(6) in UTC (the JDBC session time zone is forced to UTC).
--   * `version` is the optimistic-locking column used by JPA @Version.

CREATE TABLE merchants (
    id                BINARY(16)   NOT NULL,
    display_name      VARCHAR(100) NOT NULL,
    legal_name        VARCHAR(200) NULL,
    country           CHAR(2)      NOT NULL,
    default_currency  CHAR(3)      NOT NULL,
    status            VARCHAR(16)  NOT NULL,
    live_mode_enabled BOOLEAN      NOT NULL DEFAULT FALSE,
    created_at        DATETIME(6)  NOT NULL,
    updated_at        DATETIME(6)  NOT NULL,
    version           INT          NOT NULL DEFAULT 0,
    CONSTRAINT pk_merchants PRIMARY KEY (id),
    CONSTRAINT ck_merchants_status CHECK (status IN ('ACTIVE', 'SUSPENDED'))
) ENGINE = InnoDB;

CREATE TABLE merchant_users (
    id                 BINARY(16)   NOT NULL,
    merchant_id        BINARY(16)   NOT NULL,
    -- Stored trimmed + lower-cased by the application; UNIQUE makes the database the arbiter of
    -- duplicates (two concurrent registrations with one email: exactly one INSERT wins).
    email              VARCHAR(254) NOT NULL,
    password_hash      VARCHAR(255) NOT NULL,
    role               VARCHAR(16)  NOT NULL,
    status             VARCHAR(16)  NOT NULL,
    failed_login_count INT          NOT NULL DEFAULT 0,
    locked_until       DATETIME(6)  NULL,
    last_login_at      DATETIME(6)  NULL,
    created_at         DATETIME(6)  NOT NULL,
    updated_at         DATETIME(6)  NOT NULL,
    version            INT          NOT NULL DEFAULT 0,
    CONSTRAINT pk_merchant_users PRIMARY KEY (id),
    CONSTRAINT uk_merchant_users_email UNIQUE (email),
    CONSTRAINT fk_merchant_users_merchant FOREIGN KEY (merchant_id) REFERENCES merchants (id),
    CONSTRAINT ck_merchant_users_role CHECK (role IN ('OWNER', 'ADMIN', 'DEVELOPER', 'VIEWER')),
    CONSTRAINT ck_merchant_users_status CHECK (status IN ('ACTIVE', 'DISABLED')),
    CONSTRAINT ck_merchant_users_failed CHECK (failed_login_count >= 0)
) ENGINE = InnoDB;

CREATE INDEX ix_merchant_users_merchant ON merchant_users (merchant_id, role, status);
