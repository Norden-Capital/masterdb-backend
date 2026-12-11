-- ─────────────────────────────────────────────────────────────────────────────
-- Brands (module 2, Businesses & Brands): each workspace (business) has its
-- brands, the names people see in the emails (6 for Loans to start with).
--
-- A brand belongs to exactly one workspace and never moves. It is archived,
-- never deleted: contacts, lists and (later) consent, unsubscribes and
-- campaigns point at it. An archived brand is kept for history but can't be
-- picked for new lists or contacts.
--
-- domain:          the brand's website (lowercase, no scheme); used once at most
--                  across every brand of every workspace.
-- sending_domain:  the domain its emails are sent from (also used once at most).
-- time_zone:       an IANA zone (America/Toronto), for sending rules later.
-- language:        en or fr.
-- ─────────────────────────────────────────────────────────────────────────────

CREATE TABLE brands (
    id              BIGINT        GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    public_id       UUID          NOT NULL DEFAULT gen_random_uuid(),
    workspace_id    BIGINT        NOT NULL REFERENCES workspaces (id),
    name            VARCHAR(80)   NOT NULL,
    domain          VARCHAR(253),
    sending_domain  VARCHAR(253),
    time_zone       VARCHAR(64)   NOT NULL DEFAULT 'America/Toronto',
    language        VARCHAR(5)    NOT NULL DEFAULT 'en',
    archived_at     TIMESTAMPTZ,
    created_at      TIMESTAMPTZ   NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ   NOT NULL DEFAULT now(),
    CONSTRAINT uq_brands_public_id UNIQUE (public_id),
    CONSTRAINT chk_brands_name CHECK (length(btrim(name)) BETWEEN 1 AND 80),
    CONSTRAINT chk_brands_language CHECK (language IN ('en', 'fr'))
);

-- A name once per workspace (archived brands included, so history stays clear).
CREATE UNIQUE INDEX uq_brands_name ON brands (workspace_id, lower(btrim(name)));
-- "A brand domain can't be used twice": across every workspace.
CREATE UNIQUE INDEX uq_brands_domain ON brands (domain) WHERE domain IS NOT NULL;
CREATE UNIQUE INDEX uq_brands_sending_domain ON brands (sending_domain) WHERE sending_domain IS NOT NULL;
CREATE INDEX idx_brands_workspace ON brands (workspace_id, archived_at, lower(name));

-- The Owner grants Brands per Admin like any other module (nobody gets it by default).
ALTER TABLE user_permissions DROP CONSTRAINT chk_user_permissions_module;
ALTER TABLE user_permissions ADD CONSTRAINT chk_user_permissions_module CHECK (module IN ('DASHBOARD', 'CONTACTS',
    'VALIDATION', 'SERVERS', 'MTA', 'SEGMENTS', 'SUPPRESSION', 'USERS', 'ACTIVITY_LOG', 'BACKUPS', 'SETTINGS',
    'DNS', 'LISTS', 'BRANDS'));
