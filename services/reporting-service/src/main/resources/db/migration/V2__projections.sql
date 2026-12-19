-- Phase 12a: the read models (docs/phases/phase-12-cqrs-reporting.md §2.3, §2.5, §2.6, §4).
--
-- Both tables are a pure function of event_log: no wall-clock column, no AUTO_INCREMENT, so a
-- rebuild from the archive gives the same rows (exit criterion, 12c).

-- One row per payment, merged from payment events and ledger events in any order (§2.3).
CREATE TABLE payment_read_model (
  payment_id           BINARY(16)   NOT NULL,
  merchant_id          BINARY(16)   NOT NULL,
  livemode             BOOLEAN      NOT NULL,
  status               VARCHAR(32)  NULL,        -- NULL while only a ledger event has arrived
  status_version       BIGINT       NULL,        -- aggregate_version of the event that set status
  amount               BIGINT       NULL,
  currency             CHAR(3)      NULL,
  capture_method       VARCHAR(16)  NULL,
  payment_method_type  VARCHAR(16)  NULL,
  amount_authorized    BIGINT       NOT NULL DEFAULT 0,
  amount_captured      BIGINT       NOT NULL DEFAULT 0,
  amount_refunded      BIGINT       NOT NULL DEFAULT 0,
  fee_amount           BIGINT       NOT NULL DEFAULT 0,   -- from ledger.entry_posted
  net_amount           BIGINT       NOT NULL DEFAULT 0,   -- captured net minus refunded, per the ledger
  card_brand           VARCHAR(16)  NULL,
  card_last4           CHAR(4)      NULL,
  failure_code         VARCHAR(48)  NULL,
  failure_version      BIGINT       NULL,        -- aggregate_version of the event that set failure_code
  created_at           DATETIME(6)  NULL,
  authorized_at        DATETIME(6)  NULL,
  captured_at          DATETIME(6)  NULL,
  last_event_at        DATETIME(6)  NOT NULL,    -- the latest occurred_at applied (business time)
  PRIMARY KEY (payment_id),
  -- History (12b): newest first, keyset on (created_at, payment_id); equality columns first.
  KEY idx_prm_list   (merchant_id, livemode, created_at DESC, payment_id DESC),
  KEY idx_prm_status (merchant_id, livemode, status, created_at DESC, payment_id DESC),
  CONSTRAINT chk_prm_amounts CHECK (amount_authorized >= 0 AND amount_captured >= 0
                                    AND amount_refunded >= 0 AND fee_amount >= 0)
) ENGINE=InnoDB;

-- Counts and sums per 15 minutes of UTC business time (P12-3): every UTC offset in use is a
-- multiple of 15 minutes, so 12b adds these up into the days of any time zone.
CREATE TABLE merchant_stats_15m (
  merchant_id       BINARY(16)  NOT NULL,
  livemode          BOOLEAN     NOT NULL,
  currency          CHAR(3)     NOT NULL,
  bucket_start      DATETIME    NOT NULL,   -- UTC, minute 0, 15, 30 or 45, second 0
  created_count     INT         NOT NULL DEFAULT 0,
  authorized_count  INT         NOT NULL DEFAULT 0,
  declined_count    INT         NOT NULL DEFAULT 0,
  failed_count      INT         NOT NULL DEFAULT 0,
  captured_count    INT         NOT NULL DEFAULT 0,
  captured_amount   BIGINT      NOT NULL DEFAULT 0,
  refunded_count    INT         NOT NULL DEFAULT 0,
  refunded_amount   BIGINT      NOT NULL DEFAULT 0,
  fee_amount        BIGINT      NOT NULL DEFAULT 0,
  PRIMARY KEY (merchant_id, livemode, currency, bucket_start),
  CONSTRAINT chk_stats_bucket CHECK (MINUTE(bucket_start) % 15 = 0 AND SECOND(bucket_start) = 0)
) ENGINE=InnoDB;
