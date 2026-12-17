-- Phase 10a: webhook endpoints (design §4). Events, deliveries and the inbox come with 10b, in their
-- own migrations, when the code that writes them exists.

CREATE TABLE webhook_endpoints (
  id                   BINARY(16)     NOT NULL,                  -- UUIDv7 behind whe_
  merchant_id          BINARY(16)     NOT NULL,
  livemode             BOOLEAN        NOT NULL,
  url                  VARCHAR(2048)  NOT NULL,
  description          VARCHAR(255)   NULL,
  enabled_events       JSON           NOT NULL,                  -- ["payment.captured", ...] or ["*"]
  status               VARCHAR(16)    NOT NULL,                  -- ENABLED | DISABLED | DELETED
  disabled_reason      VARCHAR(16)    NULL,                      -- MANUAL | FAILING (10b)
  secret_ciphertext    VARBINARY(128) NOT NULL,                  -- AES-GCM: nonce ‖ ciphertext ‖ tag
  secret_key_id        VARCHAR(16)    NOT NULL,                  -- which encryption key
  previous_ciphertext  VARBINARY(128) NULL,                      -- during a rotation only
  previous_key_id      VARCHAR(16)    NULL,
  previous_expires_at  DATETIME(6)    NULL,
  failing_since        DATETIME(6)    NULL,                      -- first failure since a success (10b)
  created_at           DATETIME(6)    NOT NULL,
  updated_at           DATETIME(6)    NOT NULL,
  version              INT            NOT NULL DEFAULT 0,        -- optimistic lock for PATCH/rotate
  PRIMARY KEY (id),
  KEY ix_endpoints_merchant (merchant_id, livemode, status),     -- fan-out (10b) and listing
  CONSTRAINT chk_endpoint_status   CHECK (status IN ('ENABLED', 'DISABLED', 'DELETED')),
  CONSTRAINT chk_endpoint_reason   CHECK ((status = 'DISABLED') = (disabled_reason IS NOT NULL)),
  CONSTRAINT chk_endpoint_reasons  CHECK (disabled_reason IN ('MANUAL', 'FAILING')),
  CONSTRAINT chk_endpoint_rotation CHECK ((previous_ciphertext IS NULL) = (previous_expires_at IS NULL)
                                          AND (previous_ciphertext IS NULL) = (previous_key_id IS NULL)),
  CONSTRAINT chk_endpoint_events   CHECK (JSON_TYPE(enabled_events) = 'ARRAY' AND JSON_LENGTH(enabled_events) > 0)
);
