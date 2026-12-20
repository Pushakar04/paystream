-- Phase 14 (F12 finding, P14-11): an inquiry that authorization-service never sent (its breaker was
-- open, its inquiry bulkhead full, the status API unreachable) spends no step of the inquiry
-- backoff. inquiry_not_sent counts those per inquiry phase, up to paystream.saga.inquiry-not-sent
-- .limit; past it they count as tries again, so a status API that stays unreachable still ends
-- STUCK. Reset when an inquiry phase starts.

ALTER TABLE saga_instances
  ADD COLUMN inquiry_not_sent INT NOT NULL DEFAULT 0 AFTER step_attempt;

ALTER TABLE refunds
  ADD COLUMN inquiry_not_sent INT NOT NULL DEFAULT 0 AFTER step_attempt;
