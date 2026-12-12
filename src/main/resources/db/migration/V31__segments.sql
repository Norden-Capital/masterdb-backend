-- ─────────────────────────────────────────────────────────────────────────────
-- Segments (module 9): saved filters on a workspace's contacts.
--
-- segments          the name and the current version number. "Deleting" a
--                   segment archives it (exports keep pointing at its
--                   versions); a name once among the live segments.
-- segment_versions  the filter itself (JSON, see SegmentDefinition), numbered
--                   1, 2, 3 … per segment. Editing the filter adds a version;
--                   a version is never edited (trigger), so an export can
--                   always show exactly which rules picked its people.
--                   matched = how many contacts matched when it was saved.
-- ─────────────────────────────────────────────────────────────────────────────

CREATE TABLE segments (
    id               BIGINT        GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    public_id        UUID          NOT NULL DEFAULT gen_random_uuid(),
    workspace_id     BIGINT        NOT NULL REFERENCES workspaces (id) ON DELETE CASCADE,
    name             VARCHAR(80)   NOT NULL,
    description      VARCHAR(300),
    current_version  INT           NOT NULL DEFAULT 1,
    created_at       TIMESTAMPTZ   NOT NULL,
    updated_at       TIMESTAMPTZ   NOT NULL,
    archived_at      TIMESTAMPTZ,
    CONSTRAINT uq_segments_public_id UNIQUE (public_id),
    CONSTRAINT chk_segments_name CHECK (length(btrim(name)) BETWEEN 1 AND 80)
);

CREATE UNIQUE INDEX uq_segments_name ON segments (workspace_id, lower(btrim(name))) WHERE archived_at IS NULL;
CREATE INDEX idx_segments_workspace ON segments (workspace_id, archived_at, lower(name));

CREATE TABLE segment_versions (
    id               BIGINT        GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    segment_id       BIGINT        NOT NULL REFERENCES segments (id) ON DELETE CASCADE,
    version          INT           NOT NULL,
    definition       JSONB         NOT NULL,
    matched          BIGINT,
    created_at       TIMESTAMPTZ   NOT NULL,
    actor_public_id  UUID,
    actor_label      VARCHAR(254),
    CONSTRAINT uq_segment_versions UNIQUE (segment_id, version),
    CONSTRAINT chk_segment_versions_small CHECK (octet_length(definition::text) <= 20000)
);

CREATE FUNCTION segment_versions_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'segment versions are never edited: save a new version';
END
$$;

-- Only UPDATE is refused: deleting a workspace still cascades.
CREATE TRIGGER trg_segment_versions_guard BEFORE UPDATE ON segment_versions
    FOR EACH ROW EXECUTE FUNCTION segment_versions_guard();
