-- Phase 12c: one row every projection transaction shares and maintenance takes exclusively
-- (docs/phases/phase-12-cqrs-reporting.md §14.1).
--
-- Consumers: SELECT ... FOR SHARE as the first statement of each event's transaction (many at
-- once, on every instance). Verify and the rebuild's final step: SELECT ... FOR UPDATE, which waits
-- for the transactions in flight and holds new ones back until the swap is done.
CREATE TABLE projection_lock (
  id  TINYINT  NOT NULL,
  PRIMARY KEY (id),
  CONSTRAINT chk_projection_lock_one CHECK (id = 1)
) ENGINE=InnoDB;

INSERT INTO projection_lock (id) VALUES (1);
