-- Phase 9b: sending refunds to the bank (design §2.3, P9-3; as built §13.2).
--
-- A refund is one operation at the bank, not a saga: its processing state lives on its own row,
-- next to the outcome. status stays the merchant's view (PENDING | SUCCEEDED | FAILED, P9-5);
-- step says what Paystream is doing while it is PENDING:
--   REFUND   the refund command is in flight (next_action AWAIT: overdue after the deadline)
--   INQUIRE  the outcome was unknown: an inquiry is due (SEND) or awaited (AWAIT)
--   STUCK    the inquiry budget is spent; reconciliation (9d) or a person ends it
-- step is NULL once the refund ended.
--
-- Refunds created by 9a were never sent (9a had no bank call). They are marked STUCK with reason
-- created_before_9b instead of being sent now: sending money days later, without anyone asking,
-- is a decision for a person (runbook), not for a migration.

ALTER TABLE refunds
  ADD COLUMN step                VARCHAR(16) NULL AFTER failure_code,
  ADD COLUMN current_command_id  BINARY(16)  NULL AFTER step,     -- event_id a reply must answer (P7-2)
  ADD COLUMN step_attempt        INT         NOT NULL DEFAULT 0 AFTER current_command_id,
  ADD COLUMN next_action         VARCHAR(8)  NULL AFTER step_attempt,  -- SEND | AWAIT
  ADD COLUMN next_action_at      DATETIME(6) NULL AFTER next_action,
  ADD COLUMN stuck_reason        VARCHAR(64) NULL AFTER next_action_at,
  ADD COLUMN acquirer_reference  VARCHAR(64) NULL AFTER stuck_reason,
  ADD COLUMN resolved_via        VARCHAR(16) NULL AFTER acquirer_reference;  -- REQUEST | INQUIRY | RECONCILIATION

UPDATE refunds SET step = 'STUCK', stuck_reason = 'created_before_9b' WHERE status = 'PENDING';

ALTER TABLE refunds
  ADD KEY idx_refund_due (next_action, next_action_at),
  ADD KEY idx_refund_step (step),
  ADD CONSTRAINT chk_refund_step CHECK (
      step IN ('REFUND', 'INQUIRE', 'STUCK') AND status = 'PENDING'
      OR step IS NULL AND status <> 'PENDING'),
  ADD CONSTRAINT chk_refund_action CHECK (
      (next_action IS NULL AND next_action_at IS NULL)
      OR (next_action IN ('SEND', 'AWAIT') AND next_action_at IS NOT NULL)),
  ADD CONSTRAINT chk_refund_stuck CHECK ((step <=> 'STUCK') = (stuck_reason IS NOT NULL)),
  ADD CONSTRAINT chk_refund_via CHECK (resolved_via IN ('REQUEST', 'INQUIRY', 'RECONCILIATION'));
