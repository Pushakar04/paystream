-- Phase 2: refresh tokens (opaque, rotated on every use). Only SHA-256(token) is stored: the
-- token has 256 bits of entropy, so a fast hash is safe here (no brute force is possible), unlike
-- passwords, which need a slow hash.
-- family_id groups every token descended from one login, so reuse of an old token can revoke the
-- whole chain (refresh-token rotation with reuse detection, OAuth 2.0 Security BCP).

CREATE TABLE refresh_tokens (
    id         BINARY(16)  NOT NULL,
    user_id    BINARY(16)  NOT NULL,
    family_id  BINARY(16)  NOT NULL,
    token_hash CHAR(64)    NOT NULL,
    status     VARCHAR(16) NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    used_at    DATETIME(6) NULL,
    CONSTRAINT pk_refresh_tokens PRIMARY KEY (id),
    CONSTRAINT uk_refresh_tokens_hash UNIQUE (token_hash),
    CONSTRAINT fk_refresh_tokens_user FOREIGN KEY (user_id) REFERENCES merchant_users (id),
    CONSTRAINT ck_refresh_tokens_status CHECK (status IN ('ACTIVE', 'USED', 'REVOKED'))
) ENGINE = InnoDB;

CREATE INDEX ix_refresh_tokens_family ON refresh_tokens (family_id, status);
CREATE INDEX ix_refresh_tokens_user ON refresh_tokens (user_id, status);
