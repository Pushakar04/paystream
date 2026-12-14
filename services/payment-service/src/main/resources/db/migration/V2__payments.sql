-- Phase 3: payments and their status history (docs/phases/phase-03-payment-core.md §4).
--
-- The CHECK constraints are a second line of defence: the domain model enforces these rules first,
-- and the database refuses an impossible state even if a bug slips through. Adding a status needs
-- a migration, on purpose.

CREATE TABLE payments (
  id                    BINARY(16)   NOT NULL,             -- UUIDv7, time-ordered
  merchant_id           BINARY(16)   NOT NULL,
  livemode              BOOLEAN      NOT NULL,
  status                VARCHAR(32)  NOT NULL,
  amount                BIGINT       NOT NULL,             -- minor units (paise, cents, yen)
  currency              CHAR(3)      NOT NULL,
  capture_method        VARCHAR(16)  NOT NULL,
  amount_authorized     BIGINT       NOT NULL DEFAULT 0,
  amount_captured       BIGINT       NOT NULL DEFAULT 0,
  amount_refunded       BIGINT       NOT NULL DEFAULT 0,
  payment_method_type   VARCHAR(16)  NOT NULL,
  payment_method_token  VARCHAR(64)  NOT NULL,             -- tok_...; never a card number
  card_brand            VARCHAR(16)  NULL,                 -- from the acquirer (Phase 6)
  card_last4            CHAR(4)      NULL,                 -- from the acquirer (Phase 6)
  merchant_reference    VARCHAR(64)  NULL,
  description           VARCHAR(255) NULL,
  customer_reference    VARCHAR(64)  NULL,
  metadata              JSON         NULL,
  cancellation_reason   VARCHAR(32)  NULL,
  failure_code          VARCHAR(48)  NULL,
  failure_message       VARCHAR(255) NULL,
  acquirer_reference    VARCHAR(64)  NULL,
  expires_at            DATETIME(6)  NOT NULL,
  authorized_at         DATETIME(6)  NULL,
  captured_at           DATETIME(6)  NULL,
  cancelled_at          DATETIME(6)  NULL,
  created_at            DATETIME(6)  NOT NULL,
  updated_at            DATETIME(6)  NOT NULL,
  version               INT          NOT NULL DEFAULT 0,   -- optimistic locking (JPA @Version)
  PRIMARY KEY (id),
  -- ExpirySweeper: WHERE status = 'CREATED' AND expires_at <= ?  (equality column first)
  KEY idx_pay_status_expires (status, expires_at),
  CONSTRAINT chk_pay_amount         CHECK (amount > 0),
  CONSTRAINT chk_pay_currency       CHECK (REGEXP_LIKE(currency, '^[A-Z]{3}$', 'c')),
  CONSTRAINT chk_pay_authorized     CHECK (amount_authorized >= 0 AND amount_authorized <= amount),
  CONSTRAINT chk_pay_captured       CHECK (amount_captured >= 0 AND amount_captured <= amount_authorized),
  CONSTRAINT chk_pay_refunded       CHECK (amount_refunded >= 0 AND amount_refunded <= amount_captured),
  CONSTRAINT chk_pay_status         CHECK (status IN (
      'CREATED', 'AUTHORIZATION_PENDING', 'AUTHORIZED', 'DECLINED', 'OUTCOME_UNKNOWN', 'FAILED',
      'CAPTURE_PENDING', 'CAPTURED', 'CAPTURE_UNKNOWN', 'PARTIALLY_REFUNDED', 'REFUNDED',
      'CANCELLED', 'EXPIRED')),
  CONSTRAINT chk_pay_capture_method CHECK (capture_method IN ('AUTOMATIC', 'MANUAL')),
  CONSTRAINT chk_pay_method_type    CHECK (payment_method_type IN ('card'))
) ENGINE=InnoDB;

CREATE TABLE payment_status_history (
  id                  BIGINT       NOT NULL AUTO_INCREMENT,  -- strict order within a payment
  payment_id          BINARY(16)   NOT NULL,
  from_status         VARCHAR(32)  NULL,                     -- NULL for the creation entry
  to_status           VARCHAR(32)  NOT NULL,
  reason              VARCHAR(64)  NULL,
  actor_type          VARCHAR(16)  NOT NULL,                 -- API_KEY | USER | SYSTEM
  actor_id            BINARY(16)   NULL,                     -- key or user id; NULL for SYSTEM
  causation_event_id  BINARY(16)   NULL,                     -- Phase 6: the event that caused it
  created_at          DATETIME(6)  NOT NULL,
  PRIMARY KEY (id),
  KEY idx_psh_payment (payment_id, id),
  CONSTRAINT fk_psh_payment FOREIGN KEY (payment_id) REFERENCES payments (id),
  CONSTRAINT chk_psh_actor  CHECK (actor_type IN ('API_KEY', 'USER', 'SYSTEM'))
) ENGINE=InnoDB;
