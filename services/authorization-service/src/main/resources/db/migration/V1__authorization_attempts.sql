-- V1: authorization_attempts, one row per money operation at the acquirer (Phase 7 §4.2).
-- The UNIQUE acquirer_request_id is this service's idempotency guarantee (no inbox, P7-4): a
-- redelivered command finds its row and acts by its status, so nothing is ever POSTed twice.
--
-- Changes from the design table (phase-07 §13.2): currency is NULL for VOID (a void command has
-- no currency); result_amount and resolved_via record what the acquirer said and how we learned it,
-- so a re-reply is built from the row alone.

CREATE TABLE authorization_attempts (
  id                   BINARY(16)   NOT NULL,                  -- UUIDv7
  acquirer_request_id  VARCHAR(80)  NOT NULL,                  -- <payment_id>:<operation>:<attempt> (P7-2)
  payment_id           BINARY(16)   NOT NULL,
  merchant_id          BINARY(16)   NOT NULL,
  operation            VARCHAR(16)  NOT NULL,                  -- AUTHORIZE | CAPTURE | VOID
  amount               BIGINT       NULL,                      -- requested; NULL for VOID
  currency             CHAR(3)      NULL,                      -- NULL for VOID
  status               VARCHAR(16)  NOT NULL,                  -- PENDING | SUCCEEDED | DECLINED | FAILED | UNKNOWN
  outcome_code         VARCHAR(48)  NULL,                      -- decline / failure code, or the unknown reason
  result_amount        BIGINT       NULL,                      -- amount the acquirer authorized / captured
  acquirer_reference   VARCHAR(64)  NULL,
  authorization_code   VARCHAR(16)  NULL,
  card_brand           VARCHAR(16)  NULL,
  card_last4           CHAR(4)      NULL,
  resolved_via         VARCHAR(16)  NULL,                      -- REQUEST | INQUIRY, once the outcome is final
  first_sent_at        DATETIME(6)  NOT NULL,                  -- set just before the POST: the NOT_FOUND age rule (§2.5)
  completed_at         DATETIME(6)  NULL,
  created_at           DATETIME(6)  NOT NULL,
  updated_at           DATETIME(6)  NOT NULL,
  version              INT          NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_attempt_request (acquirer_request_id),
  KEY idx_attempt_payment (payment_id, id),
  KEY idx_attempt_status_created (status, created_at),       -- find PENDING / UNKNOWN (runbook, Phase 9)
  CONSTRAINT chk_attempt_operation CHECK (operation IN ('AUTHORIZE', 'CAPTURE', 'VOID')),
  CONSTRAINT chk_attempt_status CHECK (status IN ('PENDING', 'SUCCEEDED', 'DECLINED', 'FAILED', 'UNKNOWN')),
  CONSTRAINT chk_attempt_via CHECK (resolved_via IS NULL OR resolved_via IN ('REQUEST', 'INQUIRY')),
  CONSTRAINT chk_attempt_money CHECK ((operation = 'VOID') = (amount IS NULL AND currency IS NULL))
) ENGINE=InnoDB;
