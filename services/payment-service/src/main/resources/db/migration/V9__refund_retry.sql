-- Phase 11 (design §2.3, P11-4): a refund the bank never received is sent again with a new request
-- id. request_try counts the tries; the request number is (request_try - 1) * 1000 + sequence, so
-- every try's id leads back to its refund, and a payment has at most 999 refunds.

ALTER TABLE refunds
  ADD COLUMN request_try INT NOT NULL DEFAULT 1 AFTER sequence;

ALTER TABLE refunds
  ADD CONSTRAINT chk_refund_try CHECK (request_try BETWEEN 1 AND 999999),
  ADD CONSTRAINT chk_refund_sequence_max CHECK (sequence BETWEEN 1 AND 999);
