-- ─────────────────────────────────────────────────────────────────────────────
-- Install MTA like the old app: the user picks the OS, and MasterDB makes the
-- DKIM key.
--
-- mta_installs.os: the OS the user picked (default AlmaLinux 9). The install's
-- first step checks /etc/os-release against it and stops, changing nothing, on
-- a mismatch. servers.mta_os keeps the OS of the last successful install.
--
-- mta_dkim_keys: one 2048-bit RSA key per server (for its domain), made by the
-- app. The private key is a PKCS#8 PEM encrypted by SecretCipher with
-- ENCRYPTION_KEY (context "dkim:<server public id>:<domain>"); it is sent to
-- the server inside the install script and never returned or logged. A
-- re-install reuses it unless new_dkim_key is set (or the domain changed).
-- ─────────────────────────────────────────────────────────────────────────────

ALTER TABLE mta_installs
    ADD COLUMN os            VARCHAR(20)  NOT NULL DEFAULT 'almalinux-9',
    ADD COLUMN new_dkim_key  BOOLEAN      NOT NULL DEFAULT FALSE,
    ADD CONSTRAINT chk_mta_installs_os CHECK (os IN ('ubuntu-22.04', 'ubuntu-24.04', 'almalinux-8', 'almalinux-9',
        'almalinux-10'));

ALTER TABLE servers
    ADD COLUMN mta_os VARCHAR(20);

CREATE TABLE mta_dkim_keys (
    server_id        BIGINT        PRIMARY KEY REFERENCES servers (id) ON DELETE CASCADE,
    domain_name      VARCHAR(253)  NOT NULL,
    selector         VARCHAR(63)   NOT NULL DEFAULT 'mail',
    public_key       TEXT          NOT NULL,
    private_key_enc  TEXT          NOT NULL,
    created_at       TIMESTAMPTZ   NOT NULL,
    CONSTRAINT chk_mta_dkim_keys_public CHECK (public_key ~ '^[A-Za-z0-9+/=]+$'),
    CONSTRAINT chk_mta_dkim_keys_enc CHECK (private_key_enc LIKE 'v1:%')
);
