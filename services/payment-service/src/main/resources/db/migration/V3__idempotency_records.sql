-- Phase 4: the authoritative idempotency guard (docs/phases/phase-04-idempotency.md §2.1, §4).
--
-- A row is inserted in the SAME transaction as the business change it describes, so:
--   a row exists  <=>  that work committed  <=>  its response is final.
-- The primary key makes a second commit for the same (merchant, mode, key) impossible, whatever
-- Redis does. There is deliberately no IN_PROGRESS state here: an uncommitted row is invisible to
-- every other transaction, so "in progress" can only be observed in Redis (PR 4b).

CREATE TABLE idempotency_records (
  merchant_id          BINARY(16)   NOT NULL,
  livemode             BOOLEAN      NOT NULL,
  -- ascii_bin: keys are exact strings. The default collation is case-insensitive and would make
  -- 'Order-1' and 'order-1' the same key.
  idempotency_key      VARCHAR(64)  CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  request_method       VARCHAR(10)  NOT NULL,          -- for support; the fingerprint is compared
  request_path         VARCHAR(255) NOT NULL,
  request_fingerprint  CHAR(64)     CHARACTER SET ascii COLLATE ascii_bin NOT NULL,  -- SHA-256 hex
  resource_type        VARCHAR(32)  NOT NULL,          -- 'payment'; 'refund' from Phase 9
  resource_id          BINARY(16)   NOT NULL,          -- no FK: may point at payments or refunds
  response_status      SMALLINT     NOT NULL,
  -- TEXT, not JSON: MySQL's JSON type normalises what it stores (reorders keys, adds spaces), so a
  -- replay would differ byte-for-byte from the first response. JSON_VALID keeps the guarantee.
  response_body        TEXT         CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
  created_at           DATETIME(6)  NOT NULL,
  expires_at           DATETIME(6)  NOT NULL,          -- created_at + retention (7 days)
  PRIMARY KEY (merchant_id, livemode, idempotency_key),
  KEY idx_idem_expires (expires_at),
  -- Only committed successes are ever recorded (design §2.4).
  CONSTRAINT chk_idem_status CHECK (response_status BETWEEN 200 AND 299),
  CONSTRAINT chk_idem_fp     CHECK (REGEXP_LIKE(request_fingerprint, '^[0-9a-f]{64}$', 'c')),
  CONSTRAINT chk_idem_key    CHECK (REGEXP_LIKE(idempotency_key, '^[A-Za-z0-9_-]{1,64}$', 'c')),
  CONSTRAINT chk_idem_body   CHECK (JSON_VALID(response_body)),
  CONSTRAINT chk_idem_expiry CHECK (expires_at > created_at)
) ENGINE=InnoDB;
