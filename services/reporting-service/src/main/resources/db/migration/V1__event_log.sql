-- Phase 12a: the event archive, which is also the inbox (docs/phases/phase-12-cqrs-reporting.md
-- §2.4, §4, P12-2).
--
-- Every event the projector applies is stored here, as the exact bytes received, in the same
-- transaction that applies it. The unique event_id makes a redelivered event a no-op (the inbox
-- pattern); seq is the order of arrival, which the rebuild (12c) replays. Kafka keeps events for
-- 7 days; this table keeps them as long as the database does, so a rebuild can always start from
-- the beginning. reporting_app may only INSERT and SELECT here (04-reporting-grants.sql).

CREATE TABLE event_log (
  seq              BIGINT       NOT NULL AUTO_INCREMENT,
  event_id         BINARY(16)   NOT NULL,
  topic            VARCHAR(128) NOT NULL,
  kafka_partition  INT          NOT NULL,
  kafka_offset     BIGINT       NOT NULL,
  event_type       VARCHAR(64)  NOT NULL,
  event_version    INT          NOT NULL,
  aggregate_id     BINARY(16)   NOT NULL,   -- the payment
  merchant_id      BINARY(16)   NOT NULL,
  occurred_at      DATETIME(6)  NOT NULL,
  received_at      DATETIME(6)  NOT NULL,
  payload          MEDIUMBLOB   NOT NULL,   -- the envelope bytes exactly as received (EventCodec)
  PRIMARY KEY (seq),
  UNIQUE KEY uk_event_log_event (event_id)
) ENGINE=InnoDB;
