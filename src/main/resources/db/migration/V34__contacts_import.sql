-- ─────────────────────────────────────────────────────────────────────────────
-- Contacts → Import, and Lists only for bounce checks.
--
-- Lists no longer add contacts: a list is uploaded to be validated (bounce
-- check) and that is all. Its members point to a contact only when the
-- address already is one (list_members.contact_id is now NULL otherwise, and
-- is filled in when the address becomes a contact later). Bounces a list check
-- finds still block the address everywhere (Do Not Email, unchanged).
--
-- Contacts are added by a contacts import. An import reuses the lists' upload
-- pipeline (file in chunks or a Drive link, the column guess, the background
-- reader, the staging table and the held rows), so it is a row of `lists`
-- with kind = 'IMPORT'; the Lists page and every list query only see kind =
-- 'CHECK'. What an import adds:
--   import_options    the column mapping (email required; first/last name,
--                     phone, brand, source, consent given/date/proof), the
--                     defaults for empty cells (brand, source, consent proof)
--                     and what to do with addresses that are already contacts
--                     (FILL_EMPTY, the default, or OVERWRITE: kept in history)
--   ready_new / ready_updates  clean rows at the check: new contacts, updates
--   unknown_brand     rows dropped because their brand cell names no brand
--   contacts_created / contacts_updated / consents_recorded  the result
-- Staging and held rows learn the row's brand and parsed values (contact).
--
-- An import always stops in REVIEW after the check (nothing is saved before
-- "Import N contacts"). Do Not Email and erased rows are locked (never
-- imported); rows without valid consent where the brand requires it can be
-- imported anyway (without consent) or dropped, with a note.
-- ─────────────────────────────────────────────────────────────────────────────

ALTER TABLE lists ADD COLUMN kind VARCHAR(8) NOT NULL DEFAULT 'CHECK';
ALTER TABLE lists ADD CONSTRAINT chk_lists_kind CHECK (kind IN ('CHECK', 'IMPORT'));
ALTER TABLE lists ADD COLUMN import_options JSONB;
ALTER TABLE lists ADD COLUMN ready_new INT NOT NULL DEFAULT 0;
ALTER TABLE lists ADD COLUMN ready_updates INT NOT NULL DEFAULT 0;
ALTER TABLE lists ADD COLUMN unknown_brand INT NOT NULL DEFAULT 0;
ALTER TABLE lists ADD COLUMN contacts_created INT NOT NULL DEFAULT 0;
ALTER TABLE lists ADD COLUMN contacts_updated INT NOT NULL DEFAULT 0;
ALTER TABLE lists ADD COLUMN consents_recorded INT NOT NULL DEFAULT 0;

CREATE INDEX idx_lists_kind ON lists (workspace_id, kind, created_at DESC, id DESC);

-- A list member is a contact only when its address is one.
ALTER TABLE list_members ALTER COLUMN contact_id DROP NOT NULL;
-- Members by address: "in other lists", the validation copy's duplicates, and
-- attaching members once their address becomes a contact.
CREATE INDEX idx_list_members_lower_email ON list_members (lower(email));

ALTER TABLE list_import_rows ADD COLUMN brand_id BIGINT;
ALTER TABLE list_import_rows ADD COLUMN contact JSONB;
ALTER TABLE list_held_rows ADD COLUMN brand_id BIGINT;
ALTER TABLE list_held_rows ADD COLUMN contact JSONB;

-- Brand links made by an import.
ALTER TABLE contact_brands DROP CONSTRAINT chk_contact_brands_source;
ALTER TABLE contact_brands ADD CONSTRAINT chk_contact_brands_source CHECK (source_type IN ('LIST_IMPORT', 'MANUAL',
    'CONTACT_IMPORT'));

-- Permission CONTACTS:IMPORT (the Owner grants it per Admin; the Owner always has it). Everyone who could review
-- held rows (the retired IMPORT_REVIEW module, VIEW or EDIT) gets it, with CONTACTS:VIEW (any action implies VIEW).
ALTER TABLE user_permissions DROP CONSTRAINT chk_user_permissions_action;
ALTER TABLE user_permissions ADD CONSTRAINT chk_user_permissions_action CHECK (action IN ('VIEW', 'CREATE', 'EDIT',
    'DELETE', 'EXPORT', 'RUN', 'IMPORT'));

INSERT INTO user_permissions (user_id, module, action, granted_at, granted_by)
SELECT DISTINCT ON (user_id) user_id, 'CONTACTS', 'IMPORT', now(), granted_by FROM user_permissions
WHERE module = 'IMPORT_REVIEW' ORDER BY user_id, granted_at
ON CONFLICT DO NOTHING;
INSERT INTO user_permissions (user_id, module, action, granted_at, granted_by)
SELECT user_id, 'CONTACTS', 'VIEW', now(), granted_by FROM user_permissions
WHERE module = 'CONTACTS' AND action = 'IMPORT'
ON CONFLICT DO NOTHING;
DELETE FROM user_permissions WHERE module = 'IMPORT_REVIEW';

-- Lists waiting for review were checked to add contacts, which lists no longer do: they finish as plain bounce-check
-- lists (queued again, imported without any check; their undecided held rows are gone). To add those addresses as
-- contacts, import the file under Contacts → Import.
DELETE FROM list_held_rows h USING lists l WHERE l.id = h.list_id AND l.status = 'REVIEW';
UPDATE lists SET status = 'QUEUED', reviewed_at = now(), reviewed_by = 'MasterDB', held_blocked = 0,
    held_no_consent = 0, clean_rows = 0, import_phase = NULL, import_done = 0, import_total = 0, updated_at = now()
WHERE status = 'REVIEW';
