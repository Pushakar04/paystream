-- Phase 2: API keys. The secret is never stored: only HMAC-SHA256(pepper, secret).
-- key_prefix is the public, random lookup id embedded in the key (ps_test_<prefix>_<secret>...).

CREATE TABLE api_keys (
    id             BINARY(16)  NOT NULL,
    merchant_id    BINARY(16)  NOT NULL,
    mode           VARCHAR(4)  NOT NULL,
    key_prefix     CHAR(12)    NOT NULL,
    secret_hash    CHAR(64)    NOT NULL,
    pepper_version SMALLINT    NOT NULL,
    name           VARCHAR(64) NOT NULL,
    status         VARCHAR(16) NOT NULL,
    expires_at     DATETIME(6) NULL,
    last_used_at   DATETIME(6) NULL,
    created_by     BINARY(16)  NOT NULL,
    replaced_by    BINARY(16)  NULL,
    created_at     DATETIME(6) NOT NULL,
    revoked_at     DATETIME(6) NULL,
    revoked_by     BINARY(16)  NULL,
    CONSTRAINT pk_api_keys PRIMARY KEY (id),
    CONSTRAINT uk_api_keys_prefix UNIQUE (key_prefix),
    CONSTRAINT fk_api_keys_merchant FOREIGN KEY (merchant_id) REFERENCES merchants (id),
    CONSTRAINT ck_api_keys_mode CHECK (mode IN ('TEST', 'LIVE')),
    CONSTRAINT ck_api_keys_status CHECK (status IN ('ACTIVE', 'EXPIRING', 'REVOKED')),
    CONSTRAINT ck_api_keys_expiring CHECK (status <> 'EXPIRING' OR expires_at IS NOT NULL)
) ENGINE = InnoDB;

-- Listing a merchant's keys and counting active keys per mode.
CREATE INDEX ix_api_keys_merchant ON api_keys (merchant_id, mode, status);
