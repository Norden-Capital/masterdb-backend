-- ─────────────────────────────────────────────────────────────────────────────
-- Contacts (module 3, Contact Management): one shared record per email
-- address across every workspace (contacts already exists since V19, keyed on
-- the trimmed + lowercased address), plus, per brand:
--
--   contact_brands  which brands a contact belongs to, and where/when each
--                   brand first got it (the first source, never overwritten).
--                   workspace_id is the brand's (brands never move), copied
--                   here so "contacts of this workspace" is one index scan.
--   contact_events  the contact's timeline. workspace_id NULL = about the
--                   shared record itself (created, edited, merged) and shown
--                   in every workspace that sees the contact; otherwise only
--                   in that workspace (added to a list, linked to a brand,
--                   validated). ref_id = the list or job it came from.
--   erased_emails   right to be forgotten: the contact and its personal data
--                   are gone, only the SHA-256 of the lowercased address is
--                   kept, so the address can never be imported again.
--
-- Contacts page in a workspace = contacts linked to one of its brands.
--
-- LATER MODULES hook in here: consent and unsubscribes per (contact, brand),
-- global blocks (hard bounce, complaint) per contact; each adds its event
-- types to chk_contact_events_type.
-- ─────────────────────────────────────────────────────────────────────────────

ALTER TABLE contacts ADD COLUMN public_id UUID NOT NULL DEFAULT gen_random_uuid();
ALTER TABLE contacts ADD CONSTRAINT uq_contacts_public_id UNIQUE (public_id);
ALTER TABLE contacts ADD COLUMN first_name VARCHAR(100);
ALTER TABLE contacts ADD COLUMN last_name VARCHAR(100);
ALTER TABLE contacts ADD COLUMN phone VARCHAR(40);
ALTER TABLE contacts ADD COLUMN updated_at TIMESTAMPTZ NOT NULL DEFAULT now();
UPDATE contacts SET updated_at = created_at;

CREATE TABLE contact_brands (
    contact_id      BIGINT        NOT NULL REFERENCES contacts (id) ON DELETE CASCADE,
    brand_id        BIGINT        NOT NULL REFERENCES brands (id),
    workspace_id    BIGINT        NOT NULL REFERENCES workspaces (id) ON DELETE CASCADE,
    -- LIST_IMPORT (a list added with this brand) or MANUAL (added on the Contacts page)
    source_type     VARCHAR(20)   NOT NULL,
    -- the list's name, or "Added by hand"
    source_label    VARCHAR(255)  NOT NULL,
    -- the list's public id (no foreign key: the source outlives a deleted list)
    source_ref      UUID,
    first_seen_at   TIMESTAMPTZ   NOT NULL,
    PRIMARY KEY (contact_id, brand_id),
    CONSTRAINT chk_contact_brands_source CHECK (source_type IN ('LIST_IMPORT', 'MANUAL'))
);

CREATE INDEX idx_contact_brands_workspace ON contact_brands (workspace_id, contact_id);
CREATE INDEX idx_contact_brands_brand ON contact_brands (brand_id, contact_id);

CREATE TABLE contact_events (
    id               BIGINT        GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    contact_id       BIGINT        NOT NULL REFERENCES contacts (id) ON DELETE CASCADE,
    workspace_id     BIGINT        REFERENCES workspaces (id) ON DELETE CASCADE,
    brand_id         BIGINT        REFERENCES brands (id),
    type             VARCHAR(30)   NOT NULL,
    details          JSONB,
    ref_id           UUID,
    actor_public_id  UUID,
    actor_label      VARCHAR(254),
    occurred_at      TIMESTAMPTZ   NOT NULL,
    CONSTRAINT chk_contact_events_type CHECK (type IN ('CREATED', 'ADDED_TO_LIST', 'BRAND_LINKED', 'EDITED',
        'MERGED', 'VALIDATED')),
    CONSTRAINT chk_contact_events_details_small CHECK (details IS NULL OR octet_length(details::text) <= 4000)
);

CREATE INDEX idx_contact_events_contact ON contact_events (contact_id, occurred_at DESC, id DESC);
CREATE INDEX idx_contact_events_ref ON contact_events (ref_id, contact_id) WHERE ref_id IS NOT NULL;

CREATE TABLE erased_emails (
    -- hex SHA-256 of the trimmed, lowercased address (the contacts.email form)
    email_hash       CHAR(64)      PRIMARY KEY,
    erased_at        TIMESTAMPTZ   NOT NULL,
    actor_public_id  UUID,
    actor_label      VARCHAR(254)
);

-- Lists: the brand the list's contacts are linked to (optional), and how many
-- of the file's addresses were skipped because they were erased.
ALTER TABLE lists ADD COLUMN brand_id BIGINT REFERENCES brands (id);
ALTER TABLE lists ADD COLUMN erased BIGINT NOT NULL DEFAULT 0;

-- Search by name on the Contacts page.
CREATE INDEX idx_contacts_names ON contacts (lower(coalesce(first_name, '') || ' ' || coalesce(last_name, '')))
    WHERE first_name IS NOT NULL OR last_name IS NOT NULL;
