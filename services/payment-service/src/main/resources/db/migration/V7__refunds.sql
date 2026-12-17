-- Phase 9a: refunds (design §2.2, §4.1).
--
-- A refund in flight already "uses" its amount: amount_refund_pending holds the sum of refunds the
-- bank hasn't answered yet, so two concurrent refunds can't each see the whole captured amount.
-- The rule refunded + pending <= captured is enforced three times: by Payment.reserveRefund, by the
-- payment row lock every refund takes, and by chk_pay_refunded below (the last line of defence: a
-- bug that skipped the first two can't commit an over-refund).
--
-- refund_count numbers a payment's refunds (1, 2, ...): the n of the bank request id
-- <payment>:refund:<n> (P9-4), assigned under the payment lock.

ALTER TABLE payments
  ADD COLUMN amount_refund_pending BIGINT NOT NULL DEFAULT 0 AFTER amount_refunded,
  ADD COLUMN refund_count          INT    NOT NULL DEFAULT 0 AFTER amount_refund_pending;

ALTER TABLE payments DROP CHECK chk_pay_refunded;

ALTER TABLE payments
  ADD CONSTRAINT chk_pay_refunded CHECK (
      amount_refunded >= 0
      AND amount_refund_pending >= 0
      AND amount_refunded + amount_refund_pending <= amount_captured),
  ADD CONSTRAINT chk_pay_refund_count CHECK (refund_count >= 0);

-- Phase 9a creates refunds and keeps them PENDING; 9b sends them to the bank and adds the columns
-- that processing needs (bank request state, next action), in their own migration.
CREATE TABLE refunds (
  id             BINARY(16)   NOT NULL,                -- UUIDv7 behind re_
  payment_id     BINARY(16)   NOT NULL,
  merchant_id    BINARY(16)   NOT NULL,                -- copied from the payment: ownership checks
  livemode       BOOLEAN      NOT NULL,                -- without loading the payment
  sequence       INT          NOT NULL,                -- n in <payment>:refund:<n>
  amount         BIGINT       NOT NULL,
  currency       CHAR(3)      NOT NULL,
  reason         VARCHAR(32)  NULL,
  status         VARCHAR(16)  NOT NULL,
  failure_code   VARCHAR(48)  NULL,
  metadata       JSON         NULL,
  created_at     DATETIME(6)  NOT NULL,
  completed_at   DATETIME(6)  NULL,
  updated_at     DATETIME(6)  NOT NULL,
  version        INT          NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_refund_sequence (payment_id, sequence),  -- one bank operation per refund
  CONSTRAINT fk_refund_payment  FOREIGN KEY (payment_id) REFERENCES payments (id),
  CONSTRAINT chk_refund_amount  CHECK (amount > 0),
  CONSTRAINT chk_refund_seq     CHECK (sequence > 0),
  CONSTRAINT chk_refund_currency CHECK (REGEXP_LIKE(currency, '^[A-Z]{3}$', 'c')),
  CONSTRAINT chk_refund_reason  CHECK (reason IN ('REQUESTED_BY_CUSTOMER', 'DUPLICATE', 'FRAUDULENT')),
  CONSTRAINT chk_refund_status  CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED')),
  CONSTRAINT chk_refund_done    CHECK ((status = 'PENDING') = (completed_at IS NULL)),
  CONSTRAINT chk_refund_failure CHECK ((status = 'FAILED') = (failure_code IS NOT NULL))
) ENGINE=InnoDB;
