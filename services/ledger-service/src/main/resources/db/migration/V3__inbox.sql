-- Canonical inbox DDL (Phase 7, docs/phases/phase-07-authorization-saga.md §2.8, P7-4).
-- Every consuming service copies this file VERBATIM into one Flyway migration of its own
-- database. Service tests compare their migrated table with this file.

CREATE TABLE processed_events (
  consumer_group  VARCHAR(80)  NOT NULL,                       -- Kafka group id: one record per group
  event_id        BINARY(16)   NOT NULL,                       -- UUIDv7 behind evt_...
  processed_at    DATETIME(6)  NOT NULL,                       -- database clock (NOW(6))
  PRIMARY KEY (consumer_group, event_id),
  KEY idx_processed_at (processed_at)                          -- purge
) ENGINE=InnoDB;
