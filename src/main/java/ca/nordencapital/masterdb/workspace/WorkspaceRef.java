package ca.nordencapital.masterdb.workspace;

import java.util.UUID;

/** A workspace (one business) as carried with the signed-in user. Schema: V24__workspaces.sql. */
public record WorkspaceRef(long id, UUID publicId, String name) {
}
