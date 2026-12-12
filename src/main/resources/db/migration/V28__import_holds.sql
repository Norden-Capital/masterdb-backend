-- ─────────────────────────────────────────────────────────────────────────────
-- Consent-checked imports.
--
-- Every row of a file is checked before anything is saved. A row whose address
-- is on Do Not Email for the list's brand (global, business or brand block),
-- or has no valid consent for the list's brand (only when the brand requires
-- consent) is HELD instead of imported:
--
-- list_held_rows  one held row of a list's file (its place among the file's
--                 valid rows, the address, the row's cells, why it is held)
--                 and what was decided: still HELD, RELEASED (imported after
--                 all; a blocked address stays blocked) or DROPPED, by whom,
--                 when and why.
--
-- Erased addresses (right to be forgotten) are held for good and never stored:
-- they are only counted (lists.erased), so the review shows them but nothing
-- can release them.
--
-- A list with held rows stops in REVIEW after the check: the user sees the
-- counts per reason, releases or drops held rows, and commits; the clean rows
-- (and the released ones) are imported then. Rows still held after the commit
-- stay here and can be released or dropped later from the list's page.
--
-- lists.file_sha256: the content hash of the uploaded file. The same file can
-- not be imported twice into one workspace.
-- brands.consent_required: rows without valid consent for this brand are held.
-- ─────────────────────────────────────────────────────────────────────────────

ALTER TABLE brands ADD COLUMN consent_required BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE lists ADD COLUMN file_sha256 CHAR(64);
-- Set when the user committed a reviewed import (the next run imports, it no longer stops for review).
ALTER TABLE lists ADD COLUMN reviewed_at TIMESTAMPTZ;
ALTER TABLE lists ADD COLUMN reviewed_by VARCHAR(254);
-- Rows held at the last check, per reason (the live decisions are in list_held_rows).
ALTER TABLE lists ADD COLUMN held_blocked INT NOT NULL DEFAULT 0;
ALTER TABLE lists ADD COLUMN held_no_consent INT NOT NULL DEFAULT 0;
-- Clean rows found by the check (imported on commit).
ALTER TABLE lists ADD COLUMN clean_rows INT NOT NULL DEFAULT 0;

CREATE INDEX idx_lists_file_sha256 ON lists (workspace_id, file_sha256) WHERE file_sha256 IS NOT NULL;

ALTER TABLE lists DROP CONSTRAINT chk_lists_status;
ALTER TABLE lists ADD CONSTRAINT chk_lists_status CHECK (status IN ('UPLOADING', 'DOWNLOADING', 'MAPPING', 'QUEUED',
    'IMPORTING', 'REVIEW', 'READY', 'FAILED'));

-- The staging table learns why a row is held (NULL = clean).
ALTER TABLE list_import_rows ADD COLUMN hold VARCHAR(12);

CREATE TABLE list_held_rows (
    list_id      BIGINT        NOT NULL REFERENCES lists (id) ON DELETE CASCADE,
    seq          INT           NOT NULL,
    email        VARCHAR(254)  NOT NULL,
    norm         VARCHAR(254)  NOT NULL,
    domain       VARCHAR(253)  NOT NULL,
    fields       JSONB,
    reason       VARCHAR(12)   NOT NULL,
    status       VARCHAR(10)   NOT NULL DEFAULT 'HELD',
    held_at      TIMESTAMPTZ   NOT NULL,
    decided_at   TIMESTAMPTZ,
    decided_by   VARCHAR(254),
    note         VARCHAR(500),
    -- The member it became once released into a ready list.
    member_seq   INT,
    PRIMARY KEY (list_id, seq),
    CONSTRAINT chk_list_held_rows_reason CHECK (reason IN ('BLOCKED', 'NO_CONSENT')),
    CONSTRAINT chk_list_held_rows_status CHECK (status IN ('HELD', 'RELEASED', 'DROPPED')),
    CONSTRAINT chk_list_held_rows_decided CHECK ((status = 'HELD') = (decided_at IS NULL))
);

CREATE INDEX idx_list_held_rows_reason ON list_held_rows (list_id, reason, status, seq);
CREATE INDEX idx_list_held_rows_norm ON list_held_rows (norm);

-- Permission: IMPORT_REVIEW (VIEW = see held rows, EDIT = release or drop them), granted per Admin by the Owner.
ALTER TABLE user_permissions DROP CONSTRAINT chk_user_permissions_module;
ALTER TABLE user_permissions ADD CONSTRAINT chk_user_permissions_module CHECK (module IN ('DASHBOARD', 'CONTACTS',
    'VALIDATION', 'SERVERS', 'MTA', 'SEGMENTS', 'SUPPRESSION', 'USERS', 'ACTIVITY_LOG', 'BACKUPS', 'SETTINGS',
    'DNS', 'LISTS', 'BRANDS', 'CONSENT', 'DO_NOT_EMAIL', 'IMPORT_REVIEW'));
