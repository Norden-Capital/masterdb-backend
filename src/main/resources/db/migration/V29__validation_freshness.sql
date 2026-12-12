-- ─────────────────────────────────────────────────────────────────────────────
-- Validation freshness.
--
-- A validation result stays good for 6 months (app.validation.fresh-months).
-- contacts.validated_at / validation_category: the newest conclusive result of
-- a completed job for the address (UNKNOWN is not a result: it keeps the one
-- before). Contacts and lists show fresh / stale / never checked from it.
--
-- validation_recheck: one row of settings for the nightly re-check of stale
-- addresses that are in ready lists, with MasterDB's own SMTP checker only
-- (the normal bulk jobs and their pacing). OFF by default; daily_cap = the
-- most addresses the re-check queues per UTC day, over every workspace.
-- ─────────────────────────────────────────────────────────────────────────────

ALTER TABLE contacts ADD COLUMN validated_at TIMESTAMPTZ;
ALTER TABLE contacts ADD COLUMN validation_category VARCHAR(12);

UPDATE contacts c SET validated_at = x.checked_at, validation_category = x.category
FROM (SELECT DISTINCT ON (lower(e.email)) lower(e.email) AS email, e.checked_at, e.category
      FROM validation_job_emails e JOIN validation_jobs j ON j.id = e.job_id
      WHERE j.status = 'COMPLETED' AND e.category IS NOT NULL AND e.category <> 'UNKNOWN'
        AND e.checked_at IS NOT NULL
      ORDER BY lower(e.email), e.checked_at DESC, e.id DESC) x
WHERE c.email = x.email;

CREATE INDEX idx_contacts_validated ON contacts (validated_at) WHERE validated_at IS NOT NULL;

-- A re-check job is a normal bulk job with source RECHECK (started by MasterDB, not a user).
ALTER TABLE validation_jobs DROP CONSTRAINT chk_validation_jobs_source;
ALTER TABLE validation_jobs ADD CONSTRAINT chk_validation_jobs_source CHECK (source IN ('PASTE', 'LIST', 'RECHECK'));
CREATE INDEX idx_validation_jobs_recheck ON validation_jobs (created_at) WHERE source = 'RECHECK';

CREATE TABLE validation_recheck (
    id             INT           PRIMARY KEY DEFAULT 1,
    enabled        BOOLEAN       NOT NULL DEFAULT FALSE,
    daily_cap      INT           NOT NULL DEFAULT 500,
    last_run_at    TIMESTAMPTZ,
    last_queued    INT,
    last_message   VARCHAR(500),
    updated_at     TIMESTAMPTZ   NOT NULL DEFAULT now(),
    updated_by     VARCHAR(254),
    CONSTRAINT chk_validation_recheck_one CHECK (id = 1),
    CONSTRAINT chk_validation_recheck_cap CHECK (daily_cap BETWEEN 1 AND 50000)
);

INSERT INTO validation_recheck (id) VALUES (1);
