-- ledger_db (Phase 8, docs/phases/phase-08-ledger.md §4).
--
-- journal_entries and ledger_lines are APPEND-ONLY: ledger_app can't UPDATE or DELETE them
-- (deploy/docker-compose/mysql/init/02-ledger-grants.sql, design §2.7). A mistake is fixed with a
-- reversal entry (§2.8), never by editing history. The CHECKs are a second line of defence behind
-- the domain (JournalEntry can't be built unbalanced) and the invariant checker (8c).

CREATE TABLE accounts (
  id              BINARY(16)   NOT NULL,                       -- UUIDv7
  code            VARCHAR(120) NOT NULL,                       -- merchant_payable:mer_...:INR:test
  account_type    VARCHAR(32)  NOT NULL,                       -- ACQUIRER_RECEIVABLE | MERCHANT_PAYABLE | FEE_REVENUE
  owner_type      VARCHAR(16)  NOT NULL,                       -- PLATFORM | MERCHANT
  owner_id        BINARY(16)   NULL,                           -- the merchant's UUID for MERCHANT
  currency        CHAR(3)      NOT NULL,
  livemode        BOOLEAN      NOT NULL,                       -- test and live books never mix (§2.4)
  normal_balance  VARCHAR(6)   NOT NULL,                       -- DEBIT | CREDIT
  created_at      DATETIME(6)  NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_accounts_code (code),
  KEY idx_accounts_owner (owner_id, livemode, currency),       -- GET /v1/balances (8c)
  CONSTRAINT ck_accounts_owner CHECK ((owner_type = 'MERCHANT') = (owner_id IS NOT NULL)),
  CONSTRAINT ck_accounts_owner_type CHECK (owner_type IN ('PLATFORM', 'MERCHANT')),
  CONSTRAINT ck_accounts_normal_balance CHECK (normal_balance IN ('DEBIT', 'CREDIT'))
) ENGINE=InnoDB;

CREATE TABLE journal_entries (
  id                 BINARY(16)   NOT NULL,                    -- UUIDv7
  entry_type         VARCHAR(32)  NOT NULL,                    -- PAYMENT_CAPTURE (REFUND, SETTLEMENT, REVERSAL later)
  reference_type     VARCHAR(16)  NOT NULL,                    -- PAYMENT
  reference_id       BINARY(16)   NOT NULL,                    -- the payment's UUID
  merchant_id        BINARY(16)   NOT NULL,
  idempotency_key    VARCHAR(100) NOT NULL,                    -- the business fact: payment_capture:pay_...
  source_event_id    BINARY(16)   NOT NULL,                    -- the evt_ that caused it (audit)
  reverses_entry_id  BINARY(16)   NULL,                        -- reserved for reversals (§2.8)
  currency           CHAR(3)      NOT NULL,
  livemode           BOOLEAN      NOT NULL,
  description        VARCHAR(255) NOT NULL,
  effective_at       DATETIME(6)  NOT NULL,                    -- when the money moved (captured_at)
  created_at         DATETIME(6)  NOT NULL,                    -- when we booked it
  PRIMARY KEY (id),
  UNIQUE KEY uk_journal_idempotency (idempotency_key),         -- duplicates post once (§2.11)
  KEY idx_journal_reference (reference_id),
  KEY idx_journal_created (created_at)
) ENGINE=InnoDB;

CREATE TABLE ledger_lines (
  id                BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,   -- never referenced from outside
  journal_entry_id  BINARY(16)      NOT NULL,
  account_id        BINARY(16)      NOT NULL,
  direction         VARCHAR(6)      NOT NULL,                  -- DEBIT | CREDIT
  amount            BIGINT          NOT NULL,                  -- minor units, always > 0
  currency          CHAR(3)         NOT NULL,
  created_at        DATETIME(6)     NOT NULL,
  PRIMARY KEY (id),
  KEY idx_lines_entry (journal_entry_id),
  KEY idx_lines_account (account_id, id),                      -- an account's history, balance checks
  CONSTRAINT fk_lines_entry FOREIGN KEY (journal_entry_id) REFERENCES journal_entries (id),
  CONSTRAINT fk_lines_account FOREIGN KEY (account_id) REFERENCES accounts (id),
  CONSTRAINT ck_lines_amount CHECK (amount > 0),
  CONSTRAINT ck_lines_direction CHECK (direction IN ('DEBIT', 'CREDIT'))
) ENGINE=InnoDB;

-- Running balances for MERCHANT accounts only (P8-9, §2.9): platform accounts are touched by every
-- payment, and one balance row for them would serialize the whole platform on a row lock.
CREATE TABLE account_balances (
  account_id  BINARY(16)      NOT NULL,
  balance     BIGINT          NOT NULL,                        -- in the account's normal direction
  version     BIGINT UNSIGNED NOT NULL,                        -- +1 per posting that moved it
  updated_at  DATETIME(6)     NOT NULL,
  PRIMARY KEY (account_id),
  CONSTRAINT fk_balances_account FOREIGN KEY (account_id) REFERENCES accounts (id)
) ENGINE=InnoDB;
