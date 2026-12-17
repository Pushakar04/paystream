-- Phase 9b: refunds are a fourth money operation at the acquirer (design §2.5, §4.2). Like a
-- capture, a refund has an amount and a currency, so chk_attempt_money already fits it.
-- resolved_via stays REQUEST | INQUIRY: reconciliation's answers go to payment-service (P9-13);
-- an attempt the inquiries never resolved stays UNKNOWN here.

ALTER TABLE authorization_attempts DROP CHECK chk_attempt_operation;

ALTER TABLE authorization_attempts
  ADD CONSTRAINT chk_attempt_operation CHECK (operation IN ('AUTHORIZE', 'CAPTURE', 'VOID', 'REFUND'));
