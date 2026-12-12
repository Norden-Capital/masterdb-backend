-- ─────────────────────────────────────────────────────────────────────────────
-- Sending Rules (module 10): who may be in an audience, per workspace
-- (business) with an optional override per brand.
--
-- Each change is a new row (version 1, 2, 3 … per workspace + brand); a row
-- is never edited (trigger). The rules in force for a brand = the newest row
-- of that brand unless it says inherit, else the newest workspace row
-- (brand_id NULL), else the built-in defaults (SendingRulesService.DEFAULTS).
--
-- Always applied, whatever the rules say (not stored, can't be turned off):
-- erased, Do Not Email (global, business, brand), an invalid last result
-- (bounce, soft bounce, reject), and valid consent for a brand marked
-- "consent required".
--
-- require_consent       valid consent for every brand under these rules
-- require_fresh         a validation result less than fresh_months old
-- exclude_catch_all     drop addresses whose last result was catch-all
-- exclude_unknown       drop addresses with no conclusive result yet
-- max_emails_per_week   frequency cap, STORED ONLY: nothing sends yet; the
--                       future sending software reads it
-- ─────────────────────────────────────────────────────────────────────────────

CREATE TABLE sending_rules (
    id                   BIGINT        GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    public_id            UUID          NOT NULL DEFAULT gen_random_uuid(),
    workspace_id         BIGINT        NOT NULL REFERENCES workspaces (id) ON DELETE CASCADE,
    brand_id             BIGINT        REFERENCES brands (id),
    version              INT           NOT NULL,
    inherit              BOOLEAN       NOT NULL DEFAULT FALSE,
    require_consent      BOOLEAN       NOT NULL,
    require_fresh        BOOLEAN       NOT NULL,
    fresh_months         INT           NOT NULL,
    exclude_catch_all    BOOLEAN       NOT NULL,
    exclude_unknown      BOOLEAN       NOT NULL,
    max_emails_per_week  INT,
    note                 VARCHAR(300),
    created_at           TIMESTAMPTZ   NOT NULL,
    actor_public_id      UUID,
    actor_label          VARCHAR(254),
    CONSTRAINT uq_sending_rules_public_id UNIQUE (public_id),
    CONSTRAINT chk_sending_rules_months CHECK (fresh_months BETWEEN 1 AND 24),
    CONSTRAINT chk_sending_rules_cap CHECK (max_emails_per_week IS NULL OR max_emails_per_week BETWEEN 1 AND 50),
    CONSTRAINT chk_sending_rules_inherit CHECK (NOT inherit OR brand_id IS NOT NULL)
);

CREATE UNIQUE INDEX uq_sending_rules_version ON sending_rules (workspace_id, coalesce(brand_id, 0), version);
CREATE INDEX idx_sending_rules_brand ON sending_rules (brand_id, version DESC) WHERE brand_id IS NOT NULL;

CREATE FUNCTION sending_rules_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'sending rules are never edited: save a new version';
END
$$;

CREATE TRIGGER trg_sending_rules_guard BEFORE UPDATE ON sending_rules
    FOR EACH ROW EXECUTE FUNCTION sending_rules_guard();
