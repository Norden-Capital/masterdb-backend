-- ─────────────────────────────────────────────────────────────────────────────
-- Workspaces (module 1, Authentication & Access): one per business.
--
-- The Owner runs several businesses from one MasterDB. Each business is a
-- workspace: "Loans", "Travel", "Web services" to start with; the Owner can
-- rename them and add more. A user works in one workspace at a time, chosen
-- after sign-in and switched from the top bar.
--
-- PER WORKSPACE (a workspace_id column, NOT NULL, here or on the parent row):
--   lists (+ list_parts, list_members, list_import_rows through the list),
--   validation_jobs (+ their emails and servers through the job),
--   validation_checks (single checks and their history).
--   List status, exports and the dashboard numbers are read from these.
-- SHARED (no workspace_id):
--   users, sessions, permissions; contacts (one person = one row, unique
--   normalised email, so lists in several workspaces point to the same
--   contact); servers, MTA, DNS, Namecheap accounts, pacing; the activity log
--   and backups (Owner only; the log notes the workspace of each action).
--
-- LATER MODULES (not built here) follow the same rule:
--   brands, segments, campaigns: a table with workspace_id NOT NULL
--     REFERENCES workspaces (id) (no ON DELETE: a workspace with data can't be
--     deleted).
--   unsubscribes: per workspace, (workspace_id, contact_id).
--   hard bounces / complaints: global blocks keyed on contact_id alone, no
--     workspace_id, so they apply everywhere.
--
-- WHO SEES WHAT: the Owner sees every workspace. Every other user (an Admin)
-- sees only the workspaces in user_workspaces, given by the Owner. The API
-- checks this on every request (the session's workspace must still be one the
-- user may use), not only the website.
--
-- All data that exists today belongs to the first business: it moves into
-- "Loans", and every existing Admin is given "Loans" so nobody loses access.
-- ─────────────────────────────────────────────────────────────────────────────

CREATE TABLE workspaces (
    id          BIGINT        GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    public_id   UUID          NOT NULL DEFAULT gen_random_uuid(),
    name        VARCHAR(80)   NOT NULL,
    sort_order  INT           NOT NULL DEFAULT 0,
    created_at  TIMESTAMPTZ   NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ   NOT NULL DEFAULT now(),
    CONSTRAINT uq_workspaces_public_id UNIQUE (public_id),
    CONSTRAINT chk_workspaces_name CHECK (length(btrim(name)) BETWEEN 1 AND 80)
);

CREATE UNIQUE INDEX uq_workspaces_name ON workspaces (lower(btrim(name)));

INSERT INTO workspaces (name, sort_order) VALUES ('Loans', 1), ('Travel', 2), ('Web services', 3);

-- Which workspaces an Admin may use. The Owner needs no rows: it sees all.
CREATE TABLE user_workspaces (
    user_id       BIGINT       NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    workspace_id  BIGINT       NOT NULL REFERENCES workspaces (id) ON DELETE CASCADE,
    granted_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    granted_by    BIGINT       REFERENCES users (id) ON DELETE SET NULL,
    PRIMARY KEY (user_id, workspace_id)
);

CREATE INDEX idx_user_workspaces_workspace ON user_workspaces (workspace_id);

-- The workspace last used (picked first at the next sign-in).
ALTER TABLE users ADD COLUMN last_workspace_id BIGINT REFERENCES workspaces (id) ON DELETE SET NULL;

-- The workspace a sign-in works in right now (NULL = none chosen or none allowed).
ALTER TABLE user_sessions ADD COLUMN workspace_id BIGINT REFERENCES workspaces (id) ON DELETE SET NULL;

-- ---- per-workspace data: everything that exists moves into Loans ------------------

ALTER TABLE lists ADD COLUMN workspace_id BIGINT REFERENCES workspaces (id);
UPDATE lists SET workspace_id = (SELECT id FROM workspaces WHERE name = 'Loans');
ALTER TABLE lists ALTER COLUMN workspace_id SET NOT NULL;
CREATE INDEX idx_lists_workspace_created ON lists (workspace_id, created_at DESC, id DESC);

ALTER TABLE validation_jobs ADD COLUMN workspace_id BIGINT REFERENCES workspaces (id);
UPDATE validation_jobs SET workspace_id = (SELECT id FROM workspaces WHERE name = 'Loans');
ALTER TABLE validation_jobs ALTER COLUMN workspace_id SET NOT NULL;
CREATE INDEX idx_validation_jobs_workspace_created ON validation_jobs (workspace_id, created_at DESC, id DESC);

ALTER TABLE validation_checks ADD COLUMN workspace_id BIGINT REFERENCES workspaces (id);
UPDATE validation_checks SET workspace_id = (SELECT id FROM workspaces WHERE name = 'Loans');
ALTER TABLE validation_checks ALTER COLUMN workspace_id SET NOT NULL;
CREATE INDEX idx_validation_checks_workspace_created ON validation_checks (workspace_id, created_at DESC);

-- Existing Admins keep what they had: the Loans workspace.
INSERT INTO user_workspaces (user_id, workspace_id)
SELECT u.id, w.id FROM users u CROSS JOIN workspaces w WHERE NOT u.is_owner AND w.name = 'Loans';

-- ---- activity log: the workspace an action happened in ----------------------------
-- No foreign key (entries outlive what they mention): public id + name, like people.
ALTER TABLE activity_log ADD COLUMN workspace_public_id UUID;
ALTER TABLE activity_log ADD COLUMN workspace_name VARCHAR(80);
CREATE INDEX idx_activity_log_workspace_time ON activity_log (workspace_public_id, occurred_at DESC);
