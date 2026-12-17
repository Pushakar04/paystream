-- Phase 10c: manual redelivery (design §2.9). A merchant's redelivery makes a SUCCEEDED or DEAD
-- delivery due again as one extra attempt. The flag marks that attempt: it is logged as a
-- redelivery, and if it fails the delivery is DEAD again (the schedule doesn't restart).
ALTER TABLE webhook_deliveries
  ADD COLUMN redelivery BOOLEAN NOT NULL DEFAULT FALSE AFTER attempts;

-- The endpoint's log filtered by status (GET /v1/webhook-endpoints/{id}/deliveries?status=dead).
ALTER TABLE webhook_deliveries
  ADD KEY ix_deliveries_endpoint_status (endpoint_id, status, created_at);
