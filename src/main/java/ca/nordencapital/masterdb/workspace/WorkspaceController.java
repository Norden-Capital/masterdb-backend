package ca.nordencapital.masterdb.workspace;

import ca.nordencapital.masterdb.auth.permission.Action;
import ca.nordencapital.masterdb.auth.permission.Module;
import ca.nordencapital.masterdb.auth.permission.OwnerOnly;
import ca.nordencapital.masterdb.auth.permission.RequiresPermission;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import ca.nordencapital.masterdb.workspace.WorkspaceService.WorkspaceView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * Workspaces (one per business): the ones I may use and switching between
 * them; for the Owner, adding, renaming and deleting them and choosing which
 * ones each Admin may use.
 *
 * <p>The current workspace is kept on the sign-in session (server side), not
 * sent by the browser with each call: the API reads it from the session on
 * every request and checks again that the user may still use it.
 */
@Tag(name = "Workspaces")
@RestController
@RequestMapping("/api/v1")
public class WorkspaceController {

    private final WorkspaceService workspaces;

    public WorkspaceController(WorkspaceService workspaces) {
        this.workspaces = workspaces;
    }

    public record ChooseBody(@NotNull UUID workspaceId) {
    }

    public record NameBody(@Size(max = 200) String name) {
    }

    public record UserWorkspacesBody(@Size(max = 100) List<UUID> workspaceIds) {
    }

    public record Item(UUID publicId, String name) {
        static Item of(WorkspaceRef w) {
            return new Item(w.publicId(), w.name());
        }
    }

    @Operation(summary = "My workspaces", description = "Every workspace I may use (all of them for the Owner), "
            + "in order, with `current` on the one this sign-in works in and how many lists, validation jobs and "
            + "single checks each holds.")
    @GetMapping("/workspaces")
    public List<WorkspaceView> mine(@AuthenticationPrincipal AuthPrincipal caller) {
        return workspaces.visible(caller);
    }

    @Operation(summary = "Switch workspace", description = "This sign-in works in `workspaceId` from now on (and "
            + "it is picked first at the next sign-in). 403 FORBIDDEN if I may not use it, 404 if unknown.")
    @PostMapping("/workspaces/current")
    public WorkspaceView choose(@AuthenticationPrincipal AuthPrincipal caller,
            @Validated @RequestBody ChooseBody body) {
        return workspaces.choose(caller, body.workspaceId());
    }

    @Operation(summary = "Add a workspace (Owner)", description = "`name` 1–80 characters, unique (case ignored).")
    @OwnerOnly
    @PostMapping("/workspaces")
    public ResponseEntity<WorkspaceView> create(@AuthenticationPrincipal AuthPrincipal caller,
            @Validated @RequestBody NameBody body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(workspaces.create(caller, body.name()));
    }

    @Operation(summary = "Rename a workspace (Owner)")
    @OwnerOnly
    @PatchMapping("/workspaces/{id}")
    public WorkspaceView rename(@AuthenticationPrincipal AuthPrincipal caller, @PathVariable UUID id,
            @Validated @RequestBody NameBody body) {
        return workspaces.rename(caller, id, body.name());
    }

    @Operation(summary = "Delete a workspace (Owner)", description = "409 WORKSPACE_IN_USE while it holds lists, "
            + "validation jobs or single checks; 409 CONFLICT for the last workspace.")
    @OwnerOnly
    @DeleteMapping("/workspaces/{id}")
    public ResponseEntity<Void> delete(@AuthenticationPrincipal AuthPrincipal caller, @PathVariable UUID id) {
        workspaces.delete(caller, id);
        return ResponseEntity.noContent().build();
    }

    @Operation(summary = "A user's workspaces", description = "The workspaces this user may use (every one for the "
            + "Owner).")
    @RequiresPermission(module = Module.USERS, action = Action.VIEW)
    @GetMapping("/users/{id}/workspaces")
    public List<Item> ofUser(@PathVariable UUID id) {
        return workspaces.ofUser(id).stream().map(Item::of).toList();
    }

    @Operation(summary = "Set a user's workspaces (Owner)", description = "Replaces the workspaces an Admin may "
            + "use (an empty list = none). 400 for the Owner, who always has all of them.")
    @OwnerOnly
    @PutMapping("/users/{id}/workspaces")
    public List<Item> setForUser(@AuthenticationPrincipal AuthPrincipal caller, @PathVariable UUID id,
            @Validated @RequestBody UserWorkspacesBody body) {
        return workspaces.replaceForUser(caller, id, body.workspaceIds()).stream().map(Item::of).toList();
    }
}
