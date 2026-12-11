package ca.nordencapital.masterdb.donotemail;

import ca.nordencapital.masterdb.auth.permission.Action;
import ca.nordencapital.masterdb.auth.permission.Module;
import ca.nordencapital.masterdb.auth.permission.RequiresPermission;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import ca.nordencapital.masterdb.donotemail.DoNotEmailService.BlockRequest;
import ca.nordencapital.masterdb.donotemail.DoNotEmailService.BlockView;
import ca.nordencapital.masterdb.donotemail.DoNotEmailService.Created;
import ca.nordencapital.masterdb.donotemail.DoNotEmailService.Filter;
import ca.nordencapital.masterdb.donotemail.DoNotEmailService.Reason;
import ca.nordencapital.masterdb.donotemail.DoNotEmailService.Scope;
import ca.nordencapital.masterdb.validation.bulk.ResultsController;
import ca.nordencapital.masterdb.web.paging.PageParams;
import ca.nordencapital.masterdb.web.paging.PageResponse;
import ca.nordencapital.masterdb.workspace.CurrentWorkspace;
import ca.nordencapital.masterdb.workspace.WorkspaceScoped;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.constraints.Size;
import org.springdoc.core.annotations.ParameterObject;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** The Do Not Email page of the current workspace: its business and brand blocks plus every global block. */
@Tag(name = "Do Not Email")
@RestController
@WorkspaceScoped
@RequestMapping("/api/v1/do-not-email")
public class DoNotEmailController {

    private final DoNotEmailService service;
    private final Clock clock;

    public DoNotEmailController(DoNotEmailService service, Clock clock) {
        this.service = service;
        this.clock = clock;
    }

    public record BlockBody(@Size(max = 300) String email, Scope scope, UUID brandId, Reason reason,
            @Size(max = 600) String note) {
    }

    public record RemoveBody(@Size(max = 600) String note) {
    }

    @Operation(summary = "Do Not Email", description = "Global blocks and this workspace's business and brand blocks, "
            + "newest first. `q` searches the address; `scope` GLOBAL|WORKSPACE|BRAND; `reason` HARD_BOUNCE|COMPLAINT|"
            + "SPAM_TRAP|UNSUBSCRIBE|MANUAL; `brand` (public id); `status` ACTIVE (default)|REMOVED|ALL. Sort: email, "
            + "createdAt, reason, scope, removedAt. `contactId` is set when the address is a contact here.")
    @RequiresPermission(module = Module.DO_NOT_EMAIL, action = Action.VIEW)
    @GetMapping
    public PageResponse<BlockView> list(@RequestParam(required = false) String q,
            @RequestParam(required = false) Scope scope, @RequestParam(required = false) Reason reason,
            @RequestParam(required = false) UUID brand, @RequestParam(required = false) String status,
            @ParameterObject PageParams params) {
        return service.page(new Filter(q, scope, reason, brand, status),
                params.toPageable(DoNotEmailService.SORT_COLUMNS.keySet(), Sort.unsorted()));
    }

    @Operation(summary = "Export as CSV", description = "Same filters, oldest first (UTF-8 BOM; cells starting with "
            + "= + - @ defused). Logged.")
    @RequiresPermission(module = Module.DO_NOT_EMAIL, action = Action.EXPORT)
    @GetMapping(value = "/export", produces = "text/csv")
    public void export(@AuthenticationPrincipal AuthPrincipal caller, @RequestParam(required = false) String q,
            @RequestParam(required = false) Scope scope, @RequestParam(required = false) Reason reason,
            @RequestParam(required = false) UUID brand, @RequestParam(required = false) String status,
            HttpServletResponse response) throws IOException {
        String file = "do-not-email-" + ResultsController.slug(CurrentWorkspace.get().name()) + "-"
                + DateTimeFormatter.ISO_LOCAL_DATE.format(clock.instant().atZone(ZoneOffset.UTC)) + ".csv";
        PrintWriter[] w = {null};
        service.export(caller, new Filter(q, scope, reason, brand, status), () -> {
            response.setContentType("text/csv; charset=UTF-8");
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.setHeader("Content-Disposition", "attachment; filename=\"" + file + "\"");
            response.setHeader("Cache-Control", "no-store");
            try {
                w[0] = response.getWriter();
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            w[0].print('\uFEFF');
            w[0].print("email,scope,brand,reason,source,note,blocked_at,blocked_by,active,removed_at,removed_by,"
                    + "removed_note\r\n");
        }, b -> w[0].print(String.join(",",
                List.of(b.email(), b.scope().name(), b.brand() == null ? "" : b.brand().name(), b.reason().name(),
                        b.source().name(), str(b.note()), b.createdAt().toString(), str(b.createdBy()),
                        String.valueOf(b.active()).toLowerCase(Locale.ROOT),
                        b.removedAt() == null ? "" : b.removedAt().toString(), str(b.removedBy()),
                        str(b.removedNote())).stream().map(ResultsController::csv).toList()) + "\r\n"));
        w[0].flush();
    }

    @Operation(summary = "Block an address", description = "`email`, `scope` GLOBAL|WORKSPACE (this business)|BRAND "
            + "(with `brandId`), `reason` (global: HARD_BOUNCE, COMPLAINT, SPAM_TRAP, MANUAL; business or brand: "
            + "UNSUBSCRIBE, MANUAL) and `note` (why) required. The address need not be a contact yet. 201; 200 with "
            + "`created` false when it is already blocked in that scope. 409 `CONTACT_ERASED` for an erased address.")
    @RequiresPermission(module = Module.DO_NOT_EMAIL, action = Action.CREATE)
    @PostMapping
    public ResponseEntity<Created> block(@AuthenticationPrincipal AuthPrincipal caller,
            @Validated @RequestBody BlockBody body) {
        Created c = service.block(caller, new BlockRequest(body.email(), body.scope(), body.brandId(), body.reason(),
                body.note()));
        return ResponseEntity.status(c.created() ? HttpStatus.CREATED : HttpStatus.OK).body(c);
    }

    @Operation(summary = "Remove a block", description = "`note` (why) required. The block stays in the history, "
            + "marked removed. A global block only by the Owner (403 otherwise); 409 when already removed.")
    @RequiresPermission(module = Module.DO_NOT_EMAIL, action = Action.DELETE)
    @PostMapping("/{id}/remove")
    public BlockView remove(@AuthenticationPrincipal AuthPrincipal caller, @PathVariable UUID id,
            @Validated @RequestBody RemoveBody body) {
        return service.remove(caller, id, body.note());
    }

    private static String str(String v) {
        return v == null ? "" : v;
    }
}
