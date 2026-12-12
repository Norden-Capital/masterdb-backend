package ca.nordencapital.masterdb.segments;

import ca.nordencapital.masterdb.auth.permission.Action;
import ca.nordencapital.masterdb.auth.permission.Module;
import ca.nordencapital.masterdb.auth.permission.RequiresPermission;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import ca.nordencapital.masterdb.segments.SegmentService.Option;
import ca.nordencapital.masterdb.segments.SegmentService.Preview;
import ca.nordencapital.masterdb.segments.SegmentService.SegmentDetail;
import ca.nordencapital.masterdb.segments.SegmentService.SegmentRequest;
import ca.nordencapital.masterdb.segments.SegmentService.SegmentSummary;
import ca.nordencapital.masterdb.segments.SegmentService.VersionView;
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
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** Segments of the current workspace: saved, versioned filters on its contacts. */
@Tag(name = "Segments")
@RestController
@WorkspaceScoped
@RequestMapping("/api/v1/segments")
public class SegmentController {

    private final SegmentService segments;

    public SegmentController(SegmentService segments) {
        this.segments = segments;
    }

    public record SegmentBody(@Size(max = 200) String name, @Size(max = 600) String description,
            SegmentDefinition definition) {
    }

    public record PreviewBody(SegmentDefinition definition) {
    }

    @Operation(summary = "Segments", description = "Live segments by name, with the current version and how many "
            + "matched when it was saved.")
    @RequiresPermission(module = Module.SEGMENTS, action = Action.VIEW)
    @GetMapping
    public List<SegmentSummary> list() {
        return segments.list();
    }

    @Operation(summary = "Segment names (pickers)", description = "Name and current version only, for the Audience "
            + "Builder's pickers: anyone working in the workspace.")
    @GetMapping("/options")
    public List<Option> options() {
        return segments.options();
    }

    @Operation(summary = "Preview a filter", description = "`definition` (not saved): how many contacts of this "
            + "workspace match now, and up to 5 masked addresses. Fields (all optional, AND between fields, OR inside "
            + "one): `brands`, `tags`, `withoutTags`, `lists` (public ids), `firstSource` CONTACT_IMPORT|LIST_IMPORT|MANUAL, "
            + "`domains`, `freshness` FRESH|STALE|NEVER, `validation` VALID|CATCH_ALL|BOUNCE|SOFT_BOUNCE|REJECT|NONE, "
            + "`consent` VALID|NOT_VALID and `doNotEmail` BLOCKED|NOT_BLOCKED (judged for `brands`, or every brand).")
    @RequiresPermission(module = Module.SEGMENTS, action = Action.VIEW)
    @PostMapping("/preview")
    public Preview preview(@RequestBody PreviewBody body) {
        return segments.preview(body.definition());
    }

    @Operation(summary = "One segment", description = "The current version's `definition`, `names` of the brands, "
            + "tags and lists it points at (null = deleted since), and every version (newest first).")
    @RequiresPermission(module = Module.SEGMENTS, action = Action.VIEW)
    @GetMapping("/{id}")
    public SegmentDetail get(@PathVariable UUID id) {
        return segments.detail(id);
    }

    @Operation(summary = "Live count", description = "How many contacts the current version matches now.")
    @RequiresPermission(module = Module.SEGMENTS, action = Action.VIEW)
    @GetMapping("/{id}/count")
    public Preview count(@PathVariable UUID id) {
        return segments.count(id);
    }

    @Operation(summary = "An old version", description = "Exactly as it was saved (versions are never edited).")
    @RequiresPermission(module = Module.SEGMENTS, action = Action.VIEW)
    @GetMapping("/{id}/versions/{version}")
    public VersionView version(@PathVariable UUID id, @PathVariable int version) {
        return segments.version(id, version);
    }

    @Operation(summary = "Add a segment", description = "`name` (once among live segments), `description`, "
            + "`definition` (see preview). Version 1. 201.")
    @RequiresPermission(module = Module.SEGMENTS, action = Action.CREATE)
    @PostMapping
    public ResponseEntity<SegmentDetail> create(@AuthenticationPrincipal AuthPrincipal caller,
            @Validated @RequestBody SegmentBody body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(segments.create(caller, new SegmentRequest(body.name(),
                body.description(), body.definition())));
    }

    @Operation(summary = "Edit a segment", description = "A changed `definition` becomes the next version (the old "
            + "ones stay readable); name and description change in place.")
    @RequiresPermission(module = Module.SEGMENTS, action = Action.EDIT)
    @PutMapping("/{id}")
    public SegmentDetail update(@AuthenticationPrincipal AuthPrincipal caller, @PathVariable UUID id,
            @Validated @RequestBody SegmentBody body) {
        return segments.update(caller, id, new SegmentRequest(body.name(), body.description(), body.definition()));
    }

    @Operation(summary = "Delete a segment", description = "Archived (past exports keep naming its versions); gone "
            + "from the lists and pickers. 204.")
    @RequiresPermission(module = Module.SEGMENTS, action = Action.DELETE)
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> archive(@AuthenticationPrincipal AuthPrincipal caller, @PathVariable UUID id) {
        segments.archive(caller, id);
        return ResponseEntity.noContent().build();
    }
}
