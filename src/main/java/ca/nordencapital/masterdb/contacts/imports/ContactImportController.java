package ca.nordencapital.masterdb.contacts.imports;

import ca.nordencapital.masterdb.auth.permission.Action;
import ca.nordencapital.masterdb.auth.permission.Module;
import ca.nordencapital.masterdb.auth.permission.RequiresPermission;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import ca.nordencapital.masterdb.contacts.imports.ContactImportService.Decision;
import ca.nordencapital.masterdb.contacts.imports.ContactImportService.HeldRow;
import ca.nordencapital.masterdb.contacts.imports.ContactImportService.HoldStatus;
import ca.nordencapital.masterdb.contacts.imports.ContactImportService.ImportPreview;
import ca.nordencapital.masterdb.contacts.imports.ContactImportService.ImportView;
import ca.nordencapital.masterdb.contacts.imports.ContactImportService.MappingRequest;
import ca.nordencapital.masterdb.contacts.imports.ContactImportService.Reason;
import ca.nordencapital.masterdb.contacts.imports.ContactImportService.Selection;
import ca.nordencapital.masterdb.contacts.imports.ImportOptions.Existing;
import ca.nordencapital.masterdb.contacts.imports.ImportOptions.Field;
import ca.nordencapital.masterdb.lists.ListRow.Source;
import ca.nordencapital.masterdb.lists.imports.ListUploadService.UploadState;
import ca.nordencapital.masterdb.web.paging.PageParams;
import ca.nordencapital.masterdb.web.paging.PageResponse;
import ca.nordencapital.masterdb.workspace.WorkspaceScoped;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.Size;
import org.springdoc.core.annotations.ParameterObject;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Contacts → Import: upload (file in chunks, or a Drive link), map the columns, review the held rows, import.
 * Everything needs CONTACTS:IMPORT (the Owner always has it).
 */
@Tag(name = "Contacts import")
@RestController
@WorkspaceScoped
@RequestMapping("/api/v1/contacts/imports")
public class ContactImportController {

    private final ContactImportService imports;

    public ContactImportController(ContactImportService imports) {
        this.imports = imports;
    }

    public record CreateBody(Source source, @Size(max = 300) String fileName, Long fileSize,
            @Size(max = 2000) String driveUrl) {
    }

    public record MapBody(Boolean hasHeader, Map<Field, Integer> columns, UUID defaultBrandId,
            @Size(max = 300) String defaultSource, @Size(max = 600) String defaultProof, Existing existing) {
    }

    public record DecisionBody(Reason reason, @Size(max = ContactImportService.MAX_SEQS) List<Integer> seqs,
            @Size(max = 2000) String note) {
    }

    @Operation(summary = "Imports", description = "This business's contacts imports, newest first.")
    @RequiresPermission(module = Module.CONTACTS, action = Action.IMPORT)
    @GetMapping
    public PageResponse<ImportView> page(@ParameterObject PageParams params) {
        return imports.page(params.toPageable(Set.of()));
    }

    @Operation(summary = "Start an import", description = "`source` FILE: `fileName` (.txt or .csv) and `fileSize` "
            + "(at most 2 GB), then send the file with PUT …/upload. `source` DRIVE: `driveUrl` (shared as \"Anyone "
            + "with the link\"); the server downloads it. 201 with the import (UPLOADING or DOWNLOADING).")
    @RequiresPermission(module = Module.CONTACTS, action = Action.IMPORT)
    @PostMapping
    public ResponseEntity<ImportView> create(@AuthenticationPrincipal AuthPrincipal caller,
            @Validated @RequestBody CreateBody body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(imports.create(caller, body.source(), body.fileName(),
                body.fileSize(), body.driveUrl()));
    }

    @Operation(summary = "One import", description = "Status, upload or check progress, the mapping, the review "
            + "counts (ready: new and updates; held per reason; dropped; erased) and, once imported, the result.")
    @RequiresPermission(module = Module.CONTACTS, action = Action.IMPORT)
    @GetMapping("/{id}")
    public ImportView get(@PathVariable UUID id) {
        return imports.get(id);
    }

    @Operation(summary = "Where the upload stands", description = "`received` = bytes the server has on disk.")
    @RequiresPermission(module = Module.CONTACTS, action = Action.IMPORT)
    @GetMapping("/{id}/upload")
    public UploadState state(@PathVariable UUID id) {
        return imports.state(id);
    }

    @Operation(summary = "Send one chunk", description = "As for lists: the file's bytes from `offset` on "
            + "(application/octet-stream, at most 4 MB); 409 UPLOAD_OFFSET_MISMATCH with `received` when it starts "
            + "past it. At the end the import moves to MAPPING.")
    @RequiresPermission(module = Module.CONTACTS, action = Action.IMPORT)
    @PutMapping("/{id}/upload")
    public UploadState chunk(@AuthenticationPrincipal AuthPrincipal caller, @PathVariable UUID id,
            @RequestParam long offset, HttpServletRequest request) throws IOException {
        return imports.chunk(caller, id, offset, request.getInputStream());
    }

    @Operation(summary = "Preview the columns", description = "The first rows, the separator and header guess, "
            + "addresses per column, and the server's guess of each column's field (`guess`: EMAIL, FIRST_NAME, "
            + "LAST_NAME, PHONE, BRAND, SOURCE, CONSENT, CONSENT_DATE, CONSENT_PROOF → column).")
    @RequiresPermission(module = Module.CONTACTS, action = Action.IMPORT)
    @GetMapping("/{id}/preview")
    public ImportPreview preview(@PathVariable UUID id) {
        return imports.preview(id);
    }

    @Operation(summary = "Map the columns and check the rows", description = "`columns`: field → 0-based column "
            + "(EMAIL required; a column not listed is not imported). `defaultBrandId` (needed without a BRAND "
            + "column), `defaultSource`, `defaultProof`: used when a cell is empty. `existing`: FILL_EMPTY (default: "
            + "only empty fields of an existing contact are filled) or OVERWRITE (the file's values replace them; "
            + "the change is kept on the contact's timeline). Every row is checked in the background; the import "
            + "then waits in REVIEW. Nothing is saved yet.")
    @RequiresPermission(module = Module.CONTACTS, action = Action.IMPORT)
    @PostMapping("/{id}/map")
    public ImportView map(@AuthenticationPrincipal AuthPrincipal caller, @PathVariable UUID id,
            @Validated @RequestBody MapBody body) {
        return imports.map(caller, id, new MappingRequest(body.hasHeader(), body.columns(), body.defaultBrandId(),
                body.defaultSource(), body.defaultProof(), body.existing()));
    }

    @Operation(summary = "Back to the columns", description = "From REVIEW back to MAPPING; the check and its "
            + "decisions are forgotten.")
    @RequiresPermission(module = Module.CONTACTS, action = Action.IMPORT)
    @PostMapping("/{id}/remap")
    public ImportView remap(@AuthenticationPrincipal AuthPrincipal caller, @PathVariable UUID id) {
        return imports.remap(caller, id);
    }

    @Operation(summary = "Held rows", description = "`BLOCKED` (on Do Not Email for the row's brand: locked, never "
            + "imported) or `NO_CONSENT` (the brand requires consent and the row has none valid), with a sentence "
            + "(`detail`) and the decision. File order. Filters: `reason`, `status`, `q` (address).")
    @RequiresPermission(module = Module.CONTACTS, action = Action.IMPORT)
    @GetMapping("/{id}/held")
    public PageResponse<HeldRow> held(@PathVariable UUID id, @RequestParam(required = false) Reason reason,
            @RequestParam(required = false) HoldStatus status, @RequestParam(required = false) String q,
            @ParameterObject PageParams params) {
        return imports.held(id, reason, status, q, params.toPageable(Set.of()));
    }

    @Operation(summary = "Import anyway", description = "NO_CONSENT rows only: `reason` (all of them) and/or `seqs` "
            + "(at most 1,000), and a `note` (required). Imported without consent (they don't pass audiences for "
            + "that brand): at the import, or at once if the file is already imported. 400 for Do Not Email rows.")
    @RequiresPermission(module = Module.CONTACTS, action = Action.IMPORT)
    @PostMapping("/{id}/held/release")
    public Decision release(@AuthenticationPrincipal AuthPrincipal caller, @PathVariable UUID id,
            @Validated @RequestBody DecisionBody body) {
        return imports.release(caller, id, new Selection(body.reason(), body.seqs(), body.note()));
    }

    @Operation(summary = "Drop held rows", description = "Same selection, with a required `note`. Never imported; "
            + "the decision is kept.")
    @RequiresPermission(module = Module.CONTACTS, action = Action.IMPORT)
    @PostMapping("/{id}/held/drop")
    public Decision drop(@AuthenticationPrincipal AuthPrincipal caller, @PathVariable UUID id,
            @Validated @RequestBody DecisionBody body) {
        return imports.drop(caller, id, new Selection(body.reason(), body.seqs(), body.note()));
    }

    @Operation(summary = "Import", description = "Only in REVIEW. The file is checked once more and the ready rows "
            + "(and those imported anyway) are written in the background; rows still held stay held.")
    @RequiresPermission(module = Module.CONTACTS, action = Action.IMPORT)
    @PostMapping("/{id}/commit")
    public ImportView commit(@AuthenticationPrincipal AuthPrincipal caller, @PathVariable UUID id) {
        return imports.commit(caller, id);
    }

    @Operation(summary = "Cancel an import", description = "Before it is written: the file and the check are "
            + "deleted. 409 once imported (contacts are never removed this way). 204.")
    @RequiresPermission(module = Module.CONTACTS, action = Action.IMPORT)
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> cancel(@AuthenticationPrincipal AuthPrincipal caller, @PathVariable UUID id) {
        imports.cancel(caller, id);
        return ResponseEntity.noContent().build();
    }
}
