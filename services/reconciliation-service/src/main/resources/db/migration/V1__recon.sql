-- recon_db (Phase 9 §4.4, as built §14): what the bank says (files), what we say (projections of
-- other services' events), and what reconciliation concluded (runs, resolutions, discrepancies).
-- Ids: UUIDv7 as BINARY(16) (ADR-0009); acquirer request ids as text (<payment>:<op>:<n>).

-- One row per ingested activity file. The business date is the file's identity (P9-9): the same
-- date again is a no-op if the bytes are the same (sha256) and refused if they differ.
-- sha256 is deliberately NOT unique: every quiet day's file is the same bytes (header + TRAILER,0,0).
CREATE TABLE recon_files (
    id             BIGINT      NOT NULL AUTO_INCREMENT,
    business_date  DATE        NOT NULL,
    file_name      VARCHAR(64) NOT NULL,
    sha256         CHAR(64)    NOT NULL,
    record_count   INT         NOT NULL,
    amount_sum     BIGINT      NOT NULL,
    ingested_at    DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uq_recon_files_date (business_date),
    CONSTRAINT chk_recon_files_totals CHECK (record_count >= 0 AND amount_sum >= 0)
);

-- What the bank did. A request id is recorded by the bank once, so it is unique across files.
CREATE TABLE file_records (
    request_id          VARCHAR(64) NOT NULL,
    file_id             BIGINT      NOT NULL,
    business_date       DATE        NOT NULL,
    payment_id          BINARY(16)  NOT NULL,
    operation           VARCHAR(16) NOT NULL,
    status              VARCHAR(16) NOT NULL,
    amount              BIGINT      NULL,
    currency            CHAR(3)     NULL,
    acquirer_reference  VARCHAR(64) NULL,
    processed_at        DATETIME(3) NOT NULL,
    PRIMARY KEY (request_id),
    KEY ix_file_records_file (file_id),
    CONSTRAINT fk_file_records_file FOREIGN KEY (file_id) REFERENCES recon_files (id),
    CONSTRAINT chk_file_records_status CHECK (status IN ('APPROVED', 'SUCCEEDED', 'DECLINED'))
);

-- Whose payment it is (merchant, mode): from any reply or money event about it. Needed to
-- address reconciliation's own events; reconciliation never sees a payment row.
CREATE TABLE payments (
    payment_id   BINARY(16) NOT NULL,
    merchant_id  BINARY(16) NOT NULL,
    livemode     BOOLEAN    NOT NULL,
    PRIMARY KEY (payment_id)
);

-- What we say happened at the bank: authorization-service's replies. A final status is never
-- overwritten by UNKNOWN (and never by another final: the first answer stands).
-- business_date: the UTC date of the first reply, the D of the D+1 rule (P9-8).
CREATE TABLE our_operations (
    request_id     VARCHAR(64) NOT NULL,
    payment_id     BINARY(16)  NOT NULL,
    operation      VARCHAR(16) NOT NULL,
    status         VARCHAR(16) NOT NULL,
    amount         BIGINT      NULL,
    business_date  DATE        NOT NULL,
    updated_at     DATETIME(3) NOT NULL,
    last_event_id  BINARY(16)  NOT NULL,
    PRIMARY KEY (request_id),
    CONSTRAINT chk_our_operations_status
        CHECK (status IN ('SUCCEEDED', 'DECLINED', 'FAILED', 'UNKNOWN'))
);

-- What payment-service says moved: payment.captured (reference = the payment) and
-- refund.succeeded (reference = the refund; it names its bank request, a capture event doesn't).
CREATE TABLE money_movements (
    kind         VARCHAR(16) NOT NULL,
    reference    BINARY(16)  NOT NULL,
    payment_id   BINARY(16)  NOT NULL,
    request_id   VARCHAR(64) NULL,
    amount       BIGINT      NOT NULL,
    occurred_at  DATETIME(3) NOT NULL,
    PRIMARY KEY (kind, reference),
    UNIQUE KEY uq_money_movements_request (request_id),
    CONSTRAINT chk_money_movements_kind CHECK (kind IN ('CAPTURE', 'REFUND'))
);

-- What the books say: ledger.entry_posted (reference = the payment for a capture entry, the refund
-- for a refund entry).
CREATE TABLE ledger_postings (
    entry_type        VARCHAR(32) NOT NULL,
    reference         BINARY(16)  NOT NULL,
    payment_id        BINARY(16)  NOT NULL,
    journal_entry_id  BINARY(16)  NOT NULL,
    amount            BIGINT      NOT NULL,
    PRIMARY KEY (entry_type, reference)
);

-- One row per reconciliation run.
CREATE TABLE recon_runs (
    id             BIGINT      NOT NULL AUTO_INCREMENT,
    trigger_kind   VARCHAR(16) NOT NULL,
    up_to_date     DATE        NOT NULL,
    matched        INT         NOT NULL DEFAULT 0,
    awaiting       INT         NOT NULL DEFAULT 0,
    resolved       INT         NOT NULL DEFAULT 0,
    opened         INT         NOT NULL DEFAULT 0,
    closed         INT         NOT NULL DEFAULT 0,
    open_after     INT         NOT NULL DEFAULT 0,
    started_at     DATETIME(3) NOT NULL,
    finished_at    DATETIME(3) NULL,
    PRIMARY KEY (id),
    CONSTRAINT chk_recon_runs_trigger CHECK (trigger_kind IN ('FILE', 'RESCAN'))
);

-- The bank's final answer for an operation we still have as UNKNOWN (§2.9 RESOLVED). Written in
-- 9c; announced as reconciliation.outcome_resolved (emitted_at) from 9d.
CREATE TABLE resolutions (
    request_id     VARCHAR(64) NOT NULL,
    payment_id     BINARY(16)  NOT NULL,
    operation      VARCHAR(16) NOT NULL,
    outcome        VARCHAR(16) NOT NULL,
    amount         BIGINT      NULL,
    business_date  DATE        NOT NULL,
    run_id         BIGINT      NOT NULL,
    created_at     DATETIME(3) NOT NULL,
    emitted_at     DATETIME(3) NULL,
    PRIMARY KEY (request_id),
    CONSTRAINT fk_resolutions_run FOREIGN KEY (run_id) REFERENCES recon_runs (id),
    CONSTRAINT chk_resolutions_outcome
        CHECK (outcome IN ('SUCCEEDED', 'DECLINED', 'NOT_PROCESSED'))
);

-- A difference reconciliation can't explain. The same problem is one row, not one per run:
-- (kind, request_id) is unique; a later run that no longer finds it marks it RESOLVED.
CREATE TABLE discrepancies (
    id              BIGINT      NOT NULL AUTO_INCREMENT,
    kind            VARCHAR(32) NOT NULL,
    request_id      VARCHAR(64) NOT NULL,
    payment_id      BINARY(16)  NOT NULL,
    refund_id       BINARY(16)  NULL,
    business_date   DATE        NOT NULL,
    bank_amount     BIGINT      NULL,
    our_amount      BIGINT      NULL,
    status          VARCHAR(16) NOT NULL,
    first_seen_run  BIGINT      NOT NULL,
    last_seen_run   BIGINT      NOT NULL,
    resolved_run    BIGINT      NULL,
    detected_at     DATETIME(3) NOT NULL,
    resolved_at     DATETIME(3) NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uq_discrepancies_subject (kind, request_id),
    KEY ix_discrepancies_status (status, kind),
    CONSTRAINT chk_discrepancies_status CHECK (status IN ('OPEN', 'RESOLVED')),
    CONSTRAINT chk_discrepancies_resolved
        CHECK ((status = 'RESOLVED') = (resolved_run IS NOT NULL))
);

-- One row; a run locks it (SELECT ... FOR UPDATE), so two instances never run at once.
CREATE TABLE recon_lock (
    id  TINYINT NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT chk_recon_lock_single CHECK (id = 1)
);
INSERT INTO recon_lock (id) VALUES (1);
