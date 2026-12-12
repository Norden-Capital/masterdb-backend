package ca.nordencapital.masterdb.audiences;

import ca.nordencapital.masterdb.audiences.AudienceService.AudienceRequest;
import ca.nordencapital.masterdb.audiences.AudienceService.ExportView;
import ca.nordencapital.masterdb.audiences.AudienceService.Preview;
import ca.nordencapital.masterdb.auth.permission.Action;
import ca.nordencapital.masterdb.auth.permission.Module;
import ca.nordencapital.masterdb.auth.permission.RequiresPermission;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import ca.nordencapital.masterdb.validation.bulk.ResultsController;
import ca.nordencapital.masterdb.workspace.WorkspaceScoped;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * Audience Builder: preview and export a brand's audience as CSV, with the Sending Rules applied. There is no
 * sending and no connection to any sending software.
 */
@Tag(name = "Audience builder")
@RestController
@WorkspaceScoped
@RequestMapping("/api/v1/audiences")
public class AudienceController {

    private final AudienceService audiences;

    public AudienceController(AudienceService audiences) {
        this.audiences = audiences;
    }

    public record AudienceBody(UUID brandId, @Size(max = 20) List<UUID> include, @Size(max = 20) List<UUID> exclude) {
    }

    @Operation(summary = "Preview an audience", description = "`brandId` (a brand of this workspace, not archived), "
            + "`include` (one or more segment ids: anyone in any of them) and `exclude` (segment ids: nobody in any of "
            + "them). Returns `matched` (linked to the brand and picked by the segments), `steps` = each rule in order "
            + "(ERASED, BLOCKED, INVALID, NO_CONSENT, NOT_FRESH, UNKNOWN, CATCH_ALL) with how many it removed and how "
            + "many remain, `eligible`, and the rules in force. Rules can't be skipped.")
    @RequiresPermission(module = Module.AUDIENCES, action = Action.VIEW)
    @PostMapping("/preview")
    public Preview preview(@Validated @RequestBody AudienceBody body) {
        return audiences.preview(new AudienceRequest(body.brandId(), body.include(), body.exclude()));
    }

    @Operation(summary = "Export an audience", description = "Same body as the preview. Keeps the eligible contacts "
            + "(ids only) so the CSV can be downloaded for 7 days, and logs who, when, the counts, the segment versions "
            + "and the rules (never an address). 201 with the export; then GET …/download. Nothing is sent anywhere.")
    @RequiresPermission(module = Module.AUDIENCES, action = Action.EXPORT)
    @PostMapping("/exports")
    public ResponseEntity<ExportView> export(@AuthenticationPrincipal AuthPrincipal caller,
            @Validated @RequestBody AudienceBody body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(audiences.export(caller, new AudienceRequest(
                body.brandId(), body.include(), body.exclude())));
    }

    @Operation(summary = "Past exports", description = "This workspace's newest 100 exports, with their counts; "
            + "`available` false once the download time is over.")
    @RequiresPermission(module = Module.AUDIENCES, action = Action.VIEW)
    @GetMapping("/exports")
    public List<ExportView> exports() {
        return audiences.exports();
    }

    @Operation(summary = "One export")
    @RequiresPermission(module = Module.AUDIENCES, action = Action.VIEW)
    @GetMapping("/exports/{id}")
    public ExportView one(@PathVariable UUID id) {
        return audiences.one(id);
    }

    @Operation(summary = "Download an export", description = "CSV `email,first_name,last_name` (UTF-8 BOM; cells "
            + "starting with = + - @ defused), sorted by address. Addresses blocked since the export and erased "
            + "contacts are left out. 410 `EXPORT_EXPIRED` after the download time. Logged.")
    @RequiresPermission(module = Module.AUDIENCES, action = Action.EXPORT)
    @GetMapping(value = "/exports/{id}/download", produces = "text/csv")
    public void download(@AuthenticationPrincipal AuthPrincipal caller, @PathVariable UUID id,
            HttpServletResponse response) throws IOException {
        PrintWriter[] w = {null};
        audiences.download(caller, id, v -> {
            String file = "audience-" + ResultsController.slug(v.brand().name()) + "-"
                    + DateTimeFormatter.ISO_LOCAL_DATE.format(v.createdAt().atZone(ZoneOffset.UTC)) + "-"
                    + v.publicId().toString().substring(0, 8) + ".csv";
            response.setContentType("text/csv; charset=UTF-8");
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.setHeader("Content-Disposition", "attachment; filename=\"" + file + "\"");
            response.setHeader("Cache-Control", "no-store");
            try {
                w[0] = response.getWriter();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            w[0].print('﻿');
            w[0].print("email,first_name,last_name\r\n");
        }, row -> w[0].print(String.join(",", Arrays.stream(row).map(c -> ResultsController.csv(c == null ? "" : c))
                .toList()) + "\r\n"));
        w[0].flush();
    }
}
