-- ─────────────────────────────────────────────────────────────────────────────
-- Consent + Do Not Email (modules 4–5).
--
-- consent_wordings  the exact text shown on a form, per brand, numbered 1, 2, 3 …
--                   per brand. A new version is a new row: a row is never
--                   edited or deleted (trigger below). EXPRESS (no end) or
--                   IMPLIED (ends implied_months after the opt-in).
-- consent_records   one opt-in of a contact for a brand: the wording version,
--                   the source, when, and the IP and/or the form/page. Never
--                   edited (only contact_id moves, on a merge) and never
--                   deleted, except by an erasure (the transaction sets
--                   masterdb.erasing = on).
-- suppressions      Do Not Email blocks, on the trimmed + lowercased address
--                   (so an address that is not a contact yet can be blocked,
--                   and an import can never bring it back):
--                     GLOBAL     every workspace and brand: hard bounce,
--                                complaint, spam trap, manual
--                     WORKSPACE  one business (an unsubscribe widened to the
--                                whole business, or manual)
--                     BRAND      one brand: unsubscribe or manual
--                   A block is never deleted: removing it stamps removed_*
--                   (with a reason). Erasure deletes the address's rows.
--
-- Consent for a brand is valid when its latest opt-in is newer than every
-- unsubscribe of that brand or its business, and (implied) not expired.
-- An address is emailable for a brand when its consent is valid and it has
-- no active block for that brand, its business, or globally.
-- ─────────────────────────────────────────────────────────────────────────────

CREATE TABLE consent_wordings (
    id               BIGINT        GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    public_id        UUID          NOT NULL DEFAULT gen_random_uuid(),
    brand_id         BIGINT        NOT NULL REFERENCES brands (id),
    workspace_id     BIGINT        NOT NULL REFERENCES workspaces (id),
    version          INT           NOT NULL,
    title            VARCHAR(120)  NOT NULL,
    text             VARCHAR(5000) NOT NULL,
    consent_type     VARCHAR(10)   NOT NULL,
    implied_months   INT,
    created_at       TIMESTAMPTZ   NOT NULL,
    actor_public_id  UUID,
    actor_label      VARCHAR(254),
    CONSTRAINT uq_consent_wordings_public_id UNIQUE (public_id),
    CONSTRAINT uq_consent_wordings_version UNIQUE (brand_id, version),
    CONSTRAINT chk_consent_wordings_type CHECK (consent_type IN ('EXPRESS', 'IMPLIED')),
    CONSTRAINT chk_consent_wordings_months CHECK ((consent_type = 'EXPRESS' AND implied_months IS NULL)
        OR (consent_type = 'IMPLIED' AND implied_months BETWEEN 1 AND 120)),
    CONSTRAINT chk_consent_wordings_text CHECK (length(btrim(text)) > 0 AND length(btrim(title)) > 0)
);

CREATE INDEX idx_consent_wordings_workspace ON consent_wordings (workspace_id, brand_id, version DESC);

CREATE TABLE consent_records (
    id               BIGINT        GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    public_id        UUID          NOT NULL DEFAULT gen_random_uuid(),
    contact_id       BIGINT        NOT NULL REFERENCES contacts (id) ON DELETE CASCADE,
    brand_id         BIGINT        NOT NULL REFERENCES brands (id),
    workspace_id     BIGINT        NOT NULL REFERENCES workspaces (id),
    wording_id       BIGINT        NOT NULL REFERENCES consent_wordings (id),
    consent_type     VARCHAR(10)   NOT NULL,
    source           VARCHAR(120)  NOT NULL,
    form             VARCHAR(500),
    ip               INET,
    opted_in_at      TIMESTAMPTZ   NOT NULL,
    expires_at       TIMESTAMPTZ,
    note             VARCHAR(500),
    recorded_at      TIMESTAMPTZ   NOT NULL,
    actor_public_id  UUID,
    actor_label      VARCHAR(254),
    CONSTRAINT uq_consent_records_public_id UNIQUE (public_id),
    CONSTRAINT chk_consent_records_type CHECK (consent_type IN ('EXPRESS', 'IMPLIED')),
    CONSTRAINT chk_consent_records_proof CHECK (length(btrim(source)) > 0 AND (ip IS NOT NULL OR form IS NOT NULL)),
    CONSTRAINT chk_consent_records_expiry CHECK ((consent_type = 'EXPRESS') = (expires_at IS NULL))
);

CREATE INDEX idx_consent_records_contact ON consent_records (contact_id, brand_id, opted_in_at DESC);
CREATE INDEX idx_consent_records_brand ON consent_records (brand_id, contact_id);

CREATE FUNCTION consent_wordings_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'consent wordings are never edited or deleted: add a new version';
END
$$;

CREATE TRIGGER trg_consent_wordings_guard BEFORE UPDATE OR DELETE ON consent_wordings
    FOR EACH ROW EXECUTE FUNCTION consent_wordings_guard();

CREATE FUNCTION consent_records_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'UPDATE' THEN
        -- A merge moves the record to the kept contact; nothing else may change.
        IF (to_jsonb(NEW) - 'contact_id') = (to_jsonb(OLD) - 'contact_id') THEN
            RETURN NEW;
        END IF;
        RAISE EXCEPTION 'consent history is never edited';
    END IF;
    IF coalesce(current_setting('masterdb.erasing', true), '') = 'on' THEN
        RETURN OLD;
    END IF;
    RAISE EXCEPTION 'consent history is never deleted (only an erasure removes it)';
END
$$;

CREATE TRIGGER trg_consent_records_guard BEFORE UPDATE OR DELETE ON consent_records
    FOR EACH ROW EXECUTE FUNCTION consent_records_guard();

CREATE TABLE suppressions (
    id                   BIGINT        GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    public_id            UUID          NOT NULL DEFAULT gen_random_uuid(),
    email                VARCHAR(320)  NOT NULL,
    scope                VARCHAR(10)   NOT NULL,
    workspace_id         BIGINT        REFERENCES workspaces (id) ON DELETE CASCADE,
    brand_id             BIGINT        REFERENCES brands (id),
    reason               VARCHAR(20)   NOT NULL,
    -- MANUAL (a person), VALIDATION (our SMTP checker), FEED (bounce/complaint
    -- feeds of the sending software, later), UNSUBSCRIBE_LINK (later)
    source               VARCHAR(20)   NOT NULL,
    note                 VARCHAR(500),
    -- the validation job (or later the campaign) it came from
    ref_id               UUID,
    created_at           TIMESTAMPTZ   NOT NULL,
    actor_public_id      UUID,
    actor_label          VARCHAR(254),
    removed_at           TIMESTAMPTZ,
    removed_by_public_id UUID,
    removed_by_label     VARCHAR(254),
    removed_note         VARCHAR(500),
    CONSTRAINT uq_suppressions_public_id UNIQUE (public_id),
    CONSTRAINT chk_suppressions_scope CHECK (
        (scope = 'GLOBAL' AND workspace_id IS NULL AND brand_id IS NULL
            AND reason IN ('HARD_BOUNCE', 'COMPLAINT', 'SPAM_TRAP', 'MANUAL'))
        OR (scope = 'WORKSPACE' AND workspace_id IS NOT NULL AND brand_id IS NULL
            AND reason IN ('UNSUBSCRIBE', 'MANUAL'))
        OR (scope = 'BRAND' AND workspace_id IS NOT NULL AND brand_id IS NOT NULL
            AND reason IN ('UNSUBSCRIBE', 'MANUAL'))),
    CONSTRAINT chk_suppressions_source CHECK (source IN ('MANUAL', 'VALIDATION', 'FEED', 'UNSUBSCRIBE_LINK')),
    CONSTRAINT chk_suppressions_removed CHECK ((removed_at IS NULL) = (removed_note IS NULL))
);

-- One active block per address and scope (the first reason stays).
CREATE UNIQUE INDEX uq_suppressions_active ON suppressions (email, scope, coalesce(workspace_id, 0),
    coalesce(brand_id, 0)) WHERE removed_at IS NULL;
CREATE INDEX idx_suppressions_email ON suppressions (email, created_at DESC);
CREATE INDEX idx_suppressions_workspace ON suppressions (workspace_id, created_at DESC);
CREATE INDEX idx_suppressions_global ON suppressions (created_at DESC) WHERE scope = 'GLOBAL';

-- Timeline entries: consent given, blocked, unblocked.
ALTER TABLE contact_events DROP CONSTRAINT chk_contact_events_type;
ALTER TABLE contact_events ADD CONSTRAINT chk_contact_events_type CHECK (type IN ('CREATED', 'ADDED_TO_LIST',
    'BRAND_LINKED', 'EDITED', 'MERGED', 'VALIDATED', 'CONSENT_GIVEN', 'BLOCKED', 'UNBLOCKED'));

-- Permissions: CONSENT and DO_NOT_EMAIL, granted per Admin by the Owner (nobody
-- has them by default). The old, never-used SUPPRESSION module is retired: its
-- rows granted nothing and are removed.
DELETE FROM user_permissions WHERE module = 'SUPPRESSION';
ALTER TABLE user_permissions DROP CONSTRAINT chk_user_permissions_module;
ALTER TABLE user_permissions ADD CONSTRAINT chk_user_permissions_module CHECK (module IN ('DASHBOARD', 'CONTACTS',
    'VALIDATION', 'SERVERS', 'MTA', 'SEGMENTS', 'SUPPRESSION', 'USERS', 'ACTIVITY_LOG', 'BACKUPS', 'SETTINGS',
    'DNS', 'LISTS', 'BRANDS', 'CONSENT', 'DO_NOT_EMAIL'));
