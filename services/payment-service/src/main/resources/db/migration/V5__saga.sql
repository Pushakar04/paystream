-- V5: the payment saga (Phase 7 §2.2, §4.1). One row per payment once it is confirmed: the
-- payment's status is the business truth; this row is the mechanics (which command is in flight,
-- what to do next and when).
--
-- Changes from the design table (phase-07 §14.2):
--   next_action    SEND = at next_action_at, send the step's next command (inquiry, void retry);
--                  AWAIT = a reply is expected by next_action_at (only "overdue" after that).
--                  Without it one alarm clock would have two meanings in step INQUIRE.
--   capture_amount the amount of the capture in flight (payment.capture_unknown reports it).
--   idx_saga_due   includes next_action, so overdue AWAIT rows never slow the scheduler's claim.

CREATE TABLE saga_instances (
  id                  BINARY(16)   NOT NULL,                 -- = the payment id
  saga_type           VARCHAR(24)  NOT NULL,                 -- PAYMENT (Phase 9 adds REFUND)
  status              VARCHAR(16)  NOT NULL,                 -- RUNNING | WAITING | COMPLETED | STUCK
  current_step        VARCHAR(24)  NOT NULL,                 -- AUTHORIZE | CAPTURE | VOID | INQUIRE | WAITING | DONE
  inquiry_operation   VARCHAR(16)  NULL,                     -- AUTHORIZE | CAPTURE while current_step = INQUIRE
  current_command_id  BINARY(16)   NULL,                     -- event_id of the command a reply must answer (§2.3)
  operation_key       VARCHAR(80)  NULL,                     -- acquirer_request_id of the operation in progress
  capture_attempt     INT          NOT NULL DEFAULT 0,       -- n in <payment>:capture:<n>
  capture_amount      BIGINT       NULL,
  step_attempt        INT          NOT NULL DEFAULT 0,       -- inquiries / void retries sent for this operation
  next_action         VARCHAR(8)   NULL,                     -- SEND | AWAIT
  next_action_at      DATETIME(6)  NULL,
  stuck_reason        VARCHAR(64)  NULL,
  created_at          DATETIME(6)  NOT NULL,
  updated_at          DATETIME(6)  NOT NULL,
  version             INT          NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  KEY idx_saga_due (status, next_action, next_action_at),
  CONSTRAINT fk_saga_payment FOREIGN KEY (id) REFERENCES payments (id),
  CONSTRAINT chk_saga_type   CHECK (saga_type IN ('PAYMENT')),
  CONSTRAINT chk_saga_status CHECK (status IN ('RUNNING', 'WAITING', 'COMPLETED', 'STUCK')),
  CONSTRAINT chk_saga_step   CHECK (current_step IN ('AUTHORIZE', 'CAPTURE', 'VOID', 'INQUIRE', 'WAITING', 'DONE')),
  CONSTRAINT chk_saga_inquiry CHECK ((current_step = 'INQUIRE') = (inquiry_operation IS NOT NULL)),
  CONSTRAINT chk_saga_action CHECK (
      (next_action IS NULL AND next_action_at IS NULL)
      OR (next_action IN ('SEND', 'AWAIT') AND next_action_at IS NOT NULL))
) ENGINE=InnoDB;

-- From the acquirer, shown to the merchant (6 of [A-Z0-9]).
ALTER TABLE payments ADD COLUMN authorization_code VARCHAR(16) NULL AFTER acquirer_reference;
