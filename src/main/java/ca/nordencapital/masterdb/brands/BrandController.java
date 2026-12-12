package ca.nordencapital.masterdb.brands;

import ca.nordencapital.masterdb.auth.permission.Action;
import ca.nordencapital.masterdb.auth.permission.Module;
import ca.nordencapital.masterdb.auth.permission.RequiresPermission;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import ca.nordencapital.masterdb.brands.BrandService.BrandOption;
import ca.nordencapital.masterdb.brands.BrandService.BrandRequest;
import ca.nordencapital.masterdb.brands.BrandService.BrandView;
import ca.nordencapital.masterdb.workspace.WorkspaceScoped;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** Brands of the current workspace (business). */
@Tag(name = "Brands")
@RestController
@WorkspaceScoped
@RequestMapping("/api/v1/brands")
public class BrandController {

    private final BrandService brands;

    public BrandController(BrandService brands) {
        this.brands = brands;
    }

    public record BrandBody(@Size(max = 200) String name, @Size(max = 300) String domain,
            @Size(max = 300) String sendingDomain, @Size(max = 64) String timeZone, @Size(max = 5) String language,
            Boolean consentRequired) {
        BrandRequest request() {
            return new BrandRequest(name, domain, sendingDomain, timeZone, language, consentRequired);
        }
    }

    @Operation(summary = "Brands", description = "The current workspace's brands, active first, by name, with how "
            + "many contacts and lists use each. `archived=true` includes the archived ones.")
    @RequiresPermission(module = Module.BRANDS, action = Action.VIEW)
    @GetMapping
    public List<BrandView> list(@RequestParam(defaultValue = "false") boolean archived) {
        return brands.list(archived);
    }

    @Operation(summary = "Brand choices", description = "Name and archived flag of every brand of the workspace, for "
            + "the brand pickers (Add list, Contacts). Any user working in the workspace.")
    @GetMapping("/options")
    public List<BrandOption> options() {
        return brands.options();
    }

    @Operation(summary = "One brand")
    @RequiresPermission(module = Module.BRANDS, action = Action.VIEW)
    @GetMapping("/{id}")
    public BrandView get(@PathVariable UUID id) {
        return brands.get(id);
    }

    @Operation(summary = "Add a brand", description = "`name` (required, once per workspace), `domain` and "
            + "`sendingDomain` (optional, each used by one brand at most across all workspaces), `timeZone` (IANA, "
            + "default America/Toronto), `language` en|fr (default en), `consentRequired` (default false: when true, imports "
            + "into this brand hold the rows without valid consent). 201.")
    @RequiresPermission(module = Module.BRANDS, action = Action.CREATE)
    @PostMapping
    public ResponseEntity<BrandView> create(@AuthenticationPrincipal AuthPrincipal caller,
            @Validated @RequestBody BrandBody body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(brands.create(caller, body.request()));
    }

    @Operation(summary = "Edit a brand", description = "Rename, domains, time zone, language (the whole brand: a "
            + "blank domain clears it). `consentRequired` left out = unchanged.")
    @RequiresPermission(module = Module.BRANDS, action = Action.EDIT)
    @PutMapping("/{id}")
    public BrandView update(@AuthenticationPrincipal AuthPrincipal caller, @PathVariable UUID id,
            @Validated @RequestBody BrandBody body) {
        return brands.update(caller, id, body.request());
    }

    @Operation(summary = "Archive a brand", description = "Kept with its contacts and lists, but can't be picked for "
            + "new ones.")
    @RequiresPermission(module = Module.BRANDS, action = Action.EDIT)
    @PostMapping("/{id}/archive")
    public BrandView archive(@AuthenticationPrincipal AuthPrincipal caller, @PathVariable UUID id) {
        return brands.archive(caller, id, true);
    }

    @Operation(summary = "Restore an archived brand")
    @RequiresPermission(module = Module.BRANDS, action = Action.EDIT)
    @PostMapping("/{id}/restore")
    public BrandView restore(@AuthenticationPrincipal AuthPrincipal caller, @PathVariable UUID id) {
        return brands.archive(caller, id, false);
    }
}
