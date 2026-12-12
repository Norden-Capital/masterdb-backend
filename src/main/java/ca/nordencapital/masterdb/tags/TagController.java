package ca.nordencapital.masterdb.tags;

import ca.nordencapital.masterdb.auth.permission.Action;
import ca.nordencapital.masterdb.auth.permission.Module;
import ca.nordencapital.masterdb.auth.permission.RequiresPermission;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import ca.nordencapital.masterdb.contacts.ContactService.Filter;
import ca.nordencapital.masterdb.contacts.ContactService.TagRef;
import ca.nordencapital.masterdb.tags.TagService.BulkAction;
import ca.nordencapital.masterdb.tags.TagService.BulkRequest;
import ca.nordencapital.masterdb.tags.TagService.BulkResult;
import ca.nordencapital.masterdb.tags.TagService.TagRequest;
import ca.nordencapital.masterdb.tags.TagService.TagView;
import ca.nordencapital.masterdb.workspace.WorkspaceScoped;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** Tags of the current workspace, and tagging its contacts (one, a selection, or everything a filter shows). */
@Tag(name = "Tags")
@RestController
@WorkspaceScoped
public class TagController {

    private final TagService tags;

    public TagController(TagService tags) {
        this.tags = tags;
    }

    public record TagBody(@Size(max = 200) String name, @Size(max = 600) String description) {
    }

    public record ContactTagBody(UUID tagId) {
    }

    /** The Contacts page's filters (same names and values as GET /api/v1/contacts). */
    public record FilterBody(@Size(max = 300) String q, UUID brand, @Size(max = 300) String domain,
            @Size(max = 20) String source, @Size(max = 20) String blocked, @Size(max = 20) String freshness, UUID tag) {
    }

    public record BulkBody(UUID tagId, BulkAction action, @Size(max = 1000) List<UUID> contactIds,
            @Validated FilterBody filter) {
    }

    @Operation(summary = "Tags", description = "This workspace's tags by name, with how many contacts carry each.")
    @RequiresPermission(module = Module.TAGS, action = Action.VIEW)
    @GetMapping("/api/v1/tags")
    public List<TagView> list() {
        return tags.list();
    }

    @Operation(summary = "Tag names (pickers)", description = "Anyone working in the workspace (contact pages, "
            + "segment editor).")
    @GetMapping("/api/v1/tags/options")
    public List<TagRef> options() {
        return tags.options();
    }

    @Operation(summary = "Add a tag", description = "`name` (1–60, once per workspace), `description` optional. 201; "
            + "409 for a name already used.")
    @RequiresPermission(module = Module.TAGS, action = Action.CREATE)
    @PostMapping("/api/v1/tags")
    public ResponseEntity<TagView> create(@AuthenticationPrincipal AuthPrincipal caller,
            @Validated @RequestBody TagBody body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(tags.create(caller, new TagRequest(body.name(),
                body.description())));
    }

    @Operation(summary = "Rename a tag", description = "`name`, `description`. Contacts keep the tag.")
    @RequiresPermission(module = Module.TAGS, action = Action.EDIT)
    @PutMapping("/api/v1/tags/{id}")
    public TagView update(@AuthenticationPrincipal AuthPrincipal caller, @PathVariable UUID id,
            @Validated @RequestBody TagBody body) {
        return tags.update(caller, id, new TagRequest(body.name(), body.description()));
    }

    @Operation(summary = "Delete a tag", description = "Takes it off every contact. 409 `TAG_IN_USE` while a "
            + "segment's current version filters on it. 204.")
    @RequiresPermission(module = Module.TAGS, action = Action.DELETE)
    @DeleteMapping("/api/v1/tags/{id}")
    public ResponseEntity<Void> delete(@AuthenticationPrincipal AuthPrincipal caller, @PathVariable UUID id) {
        tags.delete(caller, id);
        return ResponseEntity.noContent().build();
    }

    @Operation(summary = "Tag a contact", description = "`tagId` (a tag of this workspace; 400 otherwise). On the "
            + "timeline. Returns the contact's tags here.")
    @RequiresPermission(module = Module.TAGS, action = Action.EDIT)
    @PostMapping("/api/v1/contacts/{id}/tags")
    public List<TagRef> tagOne(@AuthenticationPrincipal AuthPrincipal caller, @PathVariable UUID id,
            @RequestBody ContactTagBody body) {
        return tags.tagOne(caller, id, body.tagId());
    }

    @Operation(summary = "Untag a contact", description = "On the timeline. Returns the contact's tags here.")
    @RequiresPermission(module = Module.TAGS, action = Action.EDIT)
    @DeleteMapping("/api/v1/contacts/{id}/tags/{tagId}")
    public List<TagRef> untagOne(@AuthenticationPrincipal AuthPrincipal caller, @PathVariable UUID id,
            @PathVariable UUID tagId) {
        return tags.untagOne(caller, id, tagId);
    }

    @Operation(summary = "Tag or untag many contacts", description = "`tagId`, `action` ADD|REMOVE, and either "
            + "`contactIds` (up to 1,000 picked contacts) or `filter` (every contact the Contacts page shows with these "
            + "filters: q, brand, domain, source, blocked, freshness, tag). One statement; each contact that changed "
            + "gets a timeline entry. Returns `changed`.")
    @RequiresPermission(module = Module.TAGS, action = Action.EDIT)
    @PostMapping("/api/v1/contacts/tags/bulk")
    public BulkResult bulk(@AuthenticationPrincipal AuthPrincipal caller, @Validated @RequestBody BulkBody body) {
        FilterBody f = body.filter();
        return tags.bulk(caller, new BulkRequest(body.tagId(), body.action(), body.contactIds(), f == null ? null
                : new Filter(f.q(), f.brand(), f.domain(), f.source(), f.blocked(), f.freshness(), f.tag())));
    }
}
