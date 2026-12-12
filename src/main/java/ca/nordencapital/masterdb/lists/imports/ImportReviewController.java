package ca.nordencapital.masterdb.lists.imports;

import ca.nordencapital.masterdb.auth.permission.Action;
import ca.nordencapital.masterdb.auth.permission.Module;
import ca.nordencapital.masterdb.auth.permission.RequiresPermission;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import ca.nordencapital.masterdb.lists.ListService.ListView;
import ca.nordencapital.masterdb.lists.imports.ImportReviewService.Decision;
import ca.nordencapital.masterdb.lists.imports.ImportReviewService.HeldRow;
import ca.nordencapital.masterdb.lists.imports.ImportReviewService.HoldStatus;
import ca.nordencapital.masterdb.lists.imports.ImportReviewService.Reason;
import ca.nordencapital.masterdb.lists.imports.ImportReviewService.Selection;
import ca.nordencapital.masterdb.web.paging.PageParams;
import ca.nordencapital.masterdb.web.paging.PageResponse;
import ca.nordencapital.masterdb.workspace.WorkspaceScoped;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Size;
import org.springdoc.core.annotations.ParameterObject;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Consent-checked imports: the held rows of a list, release / drop them, commit a reviewed import. */
@Tag(name = "Lists")
@RestController
@WorkspaceScoped
@RequestMapping("/api/v1/lists")
public class ImportReviewController {

    private final ImportReviewService review;

    public ImportReviewController(ImportReviewService review) {
        this.review = review;
    }

    public record DecisionBody(Reason reason, @Size(max = ImportReviewService.MAX_SEQS) List<Integer> seqs,
            @Size(max = 2000) String note) {
        Selection selection() {
            return new Selection(reason, seqs, note);
        }
    }

    @Operation(summary = "Held rows", description = "The rows the import check held: `BLOCKED` (on Do Not Email "
            + "for the list's brand) or `NO_CONSENT` (the brand requires consent and the address has none valid), "
            + "with what was decided (`HELD`, `RELEASED`, `DROPPED`, by whom, when, note). File order. Filters: "
            + "`reason`, `status`, `q` (address).")
    @RequiresPermission(module = Module.IMPORT_REVIEW, action = Action.VIEW)
    @GetMapping("/{id}/held")
    public PageResponse<HeldRow> held(@PathVariable UUID id, @RequestParam(required = false) Reason reason,
            @RequestParam(required = false) HoldStatus status, @RequestParam(required = false) String q,
            @ParameterObject PageParams params) {
        return review.held(id, reason, status, q, params.toPageable(Set.of()));
    }

    @Operation(summary = "Commit a reviewed import", description = "Only in REVIEW. Imports the clean rows and the "
            + "released ones in the background (the file is checked once more first); rows still held stay held and "
            + "can be decided later. 409 otherwise.")
    @RequiresPermission(module = Module.LISTS, action = Action.CREATE)
    @PostMapping("/{id}/commit")
    public ListView commit(@AuthenticationPrincipal AuthPrincipal caller, @PathVariable UUID id) {
        return review.commit(caller, id);
    }

    @Operation(summary = "Release held rows", description = "`reason` (all still-held rows of it) and/or `seqs` "
            + "(at most 1,000), and a `note` (required, kept with the decision). In REVIEW they are imported at the "
            + "commit; on a READY list they are added at once after its last member. A blocked address stays "
            + "blocked. Answers how many rows changed and the list.")
    @RequiresPermission(module = Module.IMPORT_REVIEW, action = Action.EDIT)
    @PostMapping("/{id}/held/release")
    public Decision release(@AuthenticationPrincipal AuthPrincipal caller, @PathVariable UUID id,
            @Validated @RequestBody DecisionBody body) {
        return review.release(caller, id, body.selection());
    }

    @Operation(summary = "Drop held rows", description = "Same selection as release, with a required `note`. "
            + "Dropped rows are never imported; the decision is kept.")
    @RequiresPermission(module = Module.IMPORT_REVIEW, action = Action.EDIT)
    @PostMapping("/{id}/held/drop")
    public Decision drop(@AuthenticationPrincipal AuthPrincipal caller, @PathVariable UUID id,
            @Validated @RequestBody DecisionBody body) {
        return review.drop(caller, id, body.selection());
    }
}
