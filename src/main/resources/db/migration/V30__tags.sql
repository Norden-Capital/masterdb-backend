-- ─────────────────────────────────────────────────────────────────────────────
-- Tags (module 8): labels a business puts on its contacts to target them.
--
-- tags          per workspace; only these can be used (an unknown tag is
--               refused). A name once per workspace. Renaming keeps every
--               contact's tag; deleting removes the tag from its contacts
--               (refused while a segment's current version uses it).
-- contact_tags  which contacts carry which tag. workspace_id is the tag's,
--               copied here so "this workspace's tags of a contact" is one
--               index scan. Tagging and untagging go on the contact's timeline
--               (TAGGED / UNTAGGED, with the tag's name in the details).
--
-- The contact record is shared across workspaces; its tags are not.
-- ─────────────────────────────────────────────────────────────────────────────

CREATE TABLE tags (
    id               BIGINT        GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    public_id        UUID          NOT NULL DEFAULT gen_random_uuid(),
    workspace_id     BIGINT        NOT NULL REFERENCES workspaces (id) ON DELETE CASCADE,
    name             VARCHAR(60)   NOT NULL,
    description      VARCHAR(300),
    created_at       TIMESTAMPTZ   NOT NULL,
    updated_at       TIMESTAMPTZ   NOT NULL,
    actor_label      VARCHAR(254),
    CONSTRAINT uq_tags_public_id UNIQUE (public_id),
    CONSTRAINT chk_tags_name CHECK (length(btrim(name)) BETWEEN 1 AND 60)
);

CREATE UNIQUE INDEX uq_tags_name ON tags (workspace_id, lower(btrim(name)));

CREATE TABLE contact_tags (
    tag_id           BIGINT        NOT NULL REFERENCES tags (id) ON DELETE CASCADE,
    contact_id       BIGINT        NOT NULL REFERENCES contacts (id) ON DELETE CASCADE,
    workspace_id     BIGINT        NOT NULL REFERENCES workspaces (id) ON DELETE CASCADE,
    tagged_at        TIMESTAMPTZ   NOT NULL,
    actor_label      VARCHAR(254),
    PRIMARY KEY (tag_id, contact_id)
);

-- A contact's tags (contact page, merge, segments "has tag" as a semi-join).
CREATE INDEX idx_contact_tags_contact ON contact_tags (contact_id, workspace_id);

ALTER TABLE contact_events DROP CONSTRAINT chk_contact_events_type;
ALTER TABLE contact_events ADD CONSTRAINT chk_contact_events_type CHECK (type IN ('CREATED', 'ADDED_TO_LIST',
    'BRAND_LINKED', 'EDITED', 'MERGED', 'VALIDATED', 'CONSENT_GIVEN', 'BLOCKED', 'UNBLOCKED', 'TAGGED', 'UNTAGGED'));

-- Permissions, granted per Admin by the Owner (nobody has them by default):
--   TAGS           VIEW, CREATE (add a tag), EDIT (rename, tag/untag contacts), DELETE
--   SENDING_RULES  VIEW, EDIT (change the rules: a new version)
--   AUDIENCES      VIEW (preview counts, past exports), EXPORT (build and download a CSV)
-- SEGMENTS existed since V4 (unused until now).
ALTER TABLE user_permissions DROP CONSTRAINT chk_user_permissions_module;
ALTER TABLE user_permissions ADD CONSTRAINT chk_user_permissions_module CHECK (module IN ('DASHBOARD', 'CONTACTS',
    'VALIDATION', 'SERVERS', 'MTA', 'SEGMENTS', 'SUPPRESSION', 'USERS', 'ACTIVITY_LOG', 'BACKUPS', 'SETTINGS',
    'DNS', 'LISTS', 'BRANDS', 'CONSENT', 'DO_NOT_EMAIL', 'IMPORT_REVIEW', 'TAGS', 'SENDING_RULES', 'AUDIENCES'));
