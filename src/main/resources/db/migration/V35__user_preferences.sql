-- Each user's own look (Settings > General): mode, colours, shape, font, text
-- size, density and comfort switches. Per user, so it follows them on every
-- device and in every workspace, and changes nobody else's screen.
-- Only allow-listed keys are written (UiPreferences); '{}' = all defaults, so a
-- new setting needs no migration.
ALTER TABLE users ADD COLUMN preferences JSONB NOT NULL DEFAULT '{}'::jsonb;
