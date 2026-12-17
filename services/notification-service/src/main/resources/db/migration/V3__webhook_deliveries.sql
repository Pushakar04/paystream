-- Phase 10b: public events, deliveries and the attempt log (docs/phases/phase-10-webhooks.md §4).

-- One row per public event, the body rendered once (§2.4): every attempt and every redelivery
-- sends exactly these bytes; only the timestamp and the signature change.
CREATE TABLE webhook_events (
  id           BINARY(16)   NOT NULL,                  -- the internal event id (evt_)
  merchant_id  BINARY(16)   NOT NULL,
  livemode     BOOLEAN      NOT NULL,
  type         VARCHAR(64)  NOT NULL,                  -- a public type (payment.captured, ...)
  object_id    VARCHAR(40)  NOT NULL,                  -- pay_... / re_...
  body         MEDIUMBLOB   NOT NULL,
  created_at   DATETIME(6)  NOT NULL,                  -- the event's occurred_at
  received_at  DATETIME(6)  NOT NULL,                  -- when notification-service consumed it
  PRIMARY KEY (id),
  KEY ix_events_merchant (merchant_id, livemode, created_at)
) ENGINE=InnoDB;

-- One row per (event, endpoint). PENDING → IN_FLIGHT (claimed, leased) → SUCCEEDED | PENDING | DEAD.
CREATE TABLE webhook_deliveries (
  id               BINARY(16)   NOT NULL,              -- UUIDv7 behind whd_
  event_id         BINARY(16)   NOT NULL,
  endpoint_id      BINARY(16)   NOT NULL,
  status           VARCHAR(16)  NOT NULL,
  attempts         INT          NOT NULL DEFAULT 0,    -- claims so far; the result write is guarded by it
  next_attempt_at  DATETIME(6)  NULL,                  -- PENDING only
  lease_until      DATETIME(6)  NULL,                  -- IN_FLIGHT only
  dead_reason      VARCHAR(32)  NULL,                  -- DEAD only
  created_at       DATETIME(6)  NOT NULL,
  completed_at     DATETIME(6)  NULL,                  -- SUCCEEDED / DEAD
  PRIMARY KEY (id),
  UNIQUE KEY uk_delivery (event_id, endpoint_id),      -- one delivery per event and endpoint
  KEY ix_deliveries_due (status, next_attempt_at),     -- the claim
  KEY ix_deliveries_lease (status, lease_until),       -- expired leases
  KEY ix_deliveries_endpoint (endpoint_id, created_at),-- the endpoint's log (10c)
  CONSTRAINT fk_delivery_event FOREIGN KEY (event_id) REFERENCES webhook_events (id),
  CONSTRAINT fk_delivery_endpoint FOREIGN KEY (endpoint_id) REFERENCES webhook_endpoints (id),
  CONSTRAINT chk_delivery_status CHECK (status IN ('PENDING', 'IN_FLIGHT', 'SUCCEEDED', 'DEAD')),
  CONSTRAINT chk_delivery_due CHECK ((status = 'PENDING') = (next_attempt_at IS NOT NULL)),
  CONSTRAINT chk_delivery_lease CHECK ((status = 'IN_FLIGHT') = (lease_until IS NOT NULL)),
  CONSTRAINT chk_delivery_dead CHECK ((status = 'DEAD') = (dead_reason IS NOT NULL)),
  CONSTRAINT chk_delivery_done CHECK ((status IN ('SUCCEEDED', 'DEAD')) = (completed_at IS NOT NULL)),
  CONSTRAINT chk_delivery_attempts CHECK (attempts >= 0)
) ENGINE=InnoDB;

-- One row per attempt. No response bodies (P10-11).
CREATE TABLE webhook_delivery_attempts (
  delivery_id   BINARY(16)   NOT NULL,
  attempt       INT          NOT NULL,                 -- 1, 2, ...
  redelivery    BOOLEAN      NOT NULL,                 -- TRUE: a merchant asked for it (10c); MANUAL is a MySQL keyword
  started_at    DATETIME(6)  NOT NULL,
  duration_ms   INT          NOT NULL,
  status_code   SMALLINT     NULL,                     -- NULL: no HTTP response
  error_kind    VARCHAR(32)  NULL,                     -- NULL: 2xx
  PRIMARY KEY (delivery_id, attempt),
  CONSTRAINT fk_attempt_delivery FOREIGN KEY (delivery_id) REFERENCES webhook_deliveries (id),
  CONSTRAINT chk_attempt_number CHECK (attempt >= 1),
  CONSTRAINT chk_attempt_duration CHECK (duration_ms >= 0)
) ENGINE=InnoDB;

-- Auto-disable (§2.9) scans ENABLED endpoints failing for longer than disable-after.
ALTER TABLE webhook_endpoints ADD KEY ix_endpoints_failing (status, failing_since);
