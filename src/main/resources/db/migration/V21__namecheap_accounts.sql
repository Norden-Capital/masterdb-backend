-- ─────────────────────────────────────────────────────────────────────────────
-- Several Namecheap accounts (2026-11-10, replaces "one account" from V8),
-- as the old Email Verifier had.
--
-- Each account: a unique label, API user, username, the API key encrypted by
-- SecretCipher (write-only through the API), an optional client IP (NULL =
-- app.namecheap.client-ip / NAMECHEAP_CLIENT_IP) and production or sandbox.
-- The API user is unique per environment, like the old app.
--
-- The single V8 account becomes the first account, labelled "Namecheap", and
-- every Namecheap domain is linked to it, so nothing changes for live data.
-- Its key keeps the shared encryption context (key_context 1); keys saved
-- from now on are bound to their own account (key_context 2).
--
-- domains.namecheap_account_id: the account a domain's records are read and
-- written through. NULL = not linked (manual domains, or unlinked): such a
-- domain can't be written. An account can't be deleted while domains use it.
-- ─────────────────────────────────────────────────────────────────────────────

CREATE TABLE namecheap_accounts (
    id                 BIGINT        GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    public_id          UUID          NOT NULL DEFAULT gen_random_uuid(),
    label              VARCHAR(80)   NOT NULL,
    api_user           VARCHAR(64)   NOT NULL,
    username           VARCHAR(64)   NOT NULL,
    api_key_enc        TEXT          NOT NULL,
    -- 1 = encrypted with the shared context "namecheap:api-key" (migrated from V8);
    -- 2 = "namecheap:api-key:<public_id>".
    key_context        SMALLINT      NOT NULL DEFAULT 2,
    client_ip          VARCHAR(15),
    environment        VARCHAR(10)   NOT NULL DEFAULT 'production',
    created_at         TIMESTAMPTZ   NOT NULL,
    updated_at         TIMESTAMPTZ   NOT NULL,
    last_test_at       TIMESTAMPTZ,
    last_test_ok       BOOLEAN,
    last_test_message  VARCHAR(300),
    CONSTRAINT uq_namecheap_accounts_public_id UNIQUE (public_id),
    CONSTRAINT chk_namecheap_accounts_key CHECK (api_key_enc LIKE 'v1:%'),
    CONSTRAINT chk_namecheap_accounts_key_context CHECK (key_context IN (1, 2)),
    CONSTRAINT chk_namecheap_accounts_env CHECK (environment IN ('production', 'sandbox')),
    CONSTRAINT chk_namecheap_accounts_label CHECK (length(trim(label)) > 0)
);

CREATE UNIQUE INDEX uq_namecheap_accounts_label ON namecheap_accounts (lower(label));
CREATE UNIQUE INDEX uq_namecheap_accounts_user_env ON namecheap_accounts (lower(api_user), environment);

INSERT INTO namecheap_accounts (label, api_user, username, api_key_enc, key_context, client_ip, environment,
        created_at, updated_at, last_test_at, last_test_ok, last_test_message)
SELECT 'Namecheap', api_user, username, api_key_enc, 1, NULL, 'production',
       created_at, updated_at, last_test_at, last_test_ok, last_test_message
FROM namecheap_account;

DROP TABLE namecheap_account;

ALTER TABLE domains
    ADD COLUMN namecheap_account_id BIGINT REFERENCES namecheap_accounts (id) ON DELETE RESTRICT;

CREATE INDEX idx_domains_namecheap_account ON domains (namecheap_account_id);

UPDATE domains SET namecheap_account_id = (SELECT min(id) FROM namecheap_accounts)
WHERE source = 'NAMECHEAP';
