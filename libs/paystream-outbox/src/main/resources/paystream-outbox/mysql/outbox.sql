-- Canonical outbox DDL (Phase 6, docs/phases/phase-06-outbox.md §4).
-- Every producing service copies this file VERBATIM into one Flyway migration of its own
-- database. Service tests compare their migrated tables with this file.

CREATE TABLE outbox_events (
  id                BIGINT UNSIGNED   NOT NULL AUTO_INCREMENT,   -- publish order
  event_id          BINARY(16)        NOT NULL,                  -- UUIDv7 behind evt_...
  event_type        VARCHAR(80)       NOT NULL,
  event_version     SMALLINT UNSIGNED NOT NULL,
  aggregate_type    VARCHAR(40)       NOT NULL,
  aggregate_id      BINARY(16)        NOT NULL,
  aggregate_version BIGINT UNSIGNED   NOT NULL,
  topic             VARCHAR(120)      NOT NULL,
  partition_key     VARCHAR(64)       NOT NULL,                  -- public id: pay_..., mer_...
  payload           MEDIUMBLOB        NOT NULL,                  -- EventCodec bytes, published verbatim
  created_at        DATETIME(6)       NOT NULL,
  published_at      DATETIME(6)       NULL,
  publish_attempts  INT UNSIGNED      NOT NULL DEFAULT 0,
  last_error        VARCHAR(255)      NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_outbox_event_id (event_id),
  KEY idx_outbox_pending (published_at, id),
  KEY idx_outbox_aggregate (aggregate_id)
) ENGINE=InnoDB;

CREATE TABLE outbox_relay_lease (
  name        VARCHAR(40)     NOT NULL,
  owner       VARCHAR(100)    NULL,
  token       BIGINT UNSIGNED NOT NULL,                          -- fencing token, +1 on takeover
  expires_at  DATETIME(6)     NOT NULL,
  PRIMARY KEY (name)
) ENGINE=InnoDB;

INSERT INTO outbox_relay_lease (name, owner, token, expires_at)
VALUES ('outbox-relay', NULL, 0, '1970-01-01 00:00:01');
