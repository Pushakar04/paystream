-- Phase 9d: what a resolution must carry for payment-service to treat it like the reply it never
-- got (an approval's code and card, a decline's reason). All from the activity file; NULL for files
-- ingested before 9d, whose resolutions can then only be announced if they need none of these.
ALTER TABLE file_records
    ADD COLUMN authorization_code  VARCHAR(16) NULL AFTER acquirer_reference,
    ADD COLUMN card_brand          VARCHAR(16) NULL AFTER authorization_code,
    ADD COLUMN card_last4          CHAR(4)     NULL AFTER card_brand,
    ADD COLUMN decline_code        VARCHAR(64) NULL AFTER card_last4;
