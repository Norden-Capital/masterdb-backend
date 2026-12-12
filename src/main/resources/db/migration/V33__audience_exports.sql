-- ─────────────────────────────────────────────────────────────────────────────
-- Audience Builder (module 11): a brand + segments to include / exclude, the
-- Sending Rules applied, exported as a CSV. NOTHING IS SENT: no connection to
-- any sending software.
--
-- audience_exports         one export: who, when, the brand, the segment
--                          versions used, the rules version, and the counts
--                          (matched, removed per rule, eligible). No address.
-- audience_export_members  the exact contacts of the export, so the same file
--                          can be downloaded again for keep_days (7) days.
--                          Contact ids only (addresses stay in contacts):
--                          erasing a contact removes it here too (cascade),
--                          and a download re-checks Do Not Email. After the
--                          time is up the rows are purged (purged_at).
-- ─────────────────────────────────────────────────────────────────────────────

CREATE TABLE audience_exports (
    id               BIGINT        GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    public_id        UUID          NOT NULL DEFAULT gen_random_uuid(),
    workspace_id     BIGINT        NOT NULL REFERENCES workspaces (id) ON DELETE CASCADE,
    brand_id         BIGINT        NOT NULL REFERENCES brands (id),
    -- [{segment, name, version}] included / excluded
    include          JSONB         NOT NULL,
    exclude          JSONB         NOT NULL,
    -- the sending_rules row in force (NULL = built-in defaults) and the
    -- effective settings as applied
    rules_id         BIGINT        REFERENCES sending_rules (id),
    rules            JSONB         NOT NULL,
    -- {matched, removed: {RULE: n}, eligible}
    counts           JSONB         NOT NULL,
    eligible         BIGINT        NOT NULL,
    created_at       TIMESTAMPTZ   NOT NULL,
    expires_at       TIMESTAMPTZ   NOT NULL,
    purged_at        TIMESTAMPTZ,
    downloads        INT           NOT NULL DEFAULT 0,
    actor_public_id  UUID,
    actor_label      VARCHAR(254),
    CONSTRAINT uq_audience_exports_public_id UNIQUE (public_id)
);

CREATE INDEX idx_audience_exports_workspace ON audience_exports (workspace_id, created_at DESC);
CREATE INDEX idx_audience_exports_expiry ON audience_exports (expires_at) WHERE purged_at IS NULL;

CREATE TABLE audience_export_members (
    export_id        BIGINT        NOT NULL REFERENCES audience_exports (id) ON DELETE CASCADE,
    contact_id       BIGINT        NOT NULL REFERENCES contacts (id) ON DELETE CASCADE,
    PRIMARY KEY (export_id, contact_id)
);

-- Erasure / merge find a contact's rows.
CREATE INDEX idx_audience_export_members_contact ON audience_export_members (contact_id);
