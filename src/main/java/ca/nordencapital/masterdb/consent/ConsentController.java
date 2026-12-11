package ca.nordencapital.masterdb.consent;

import ca.nordencapital.masterdb.auth.permission.Action;
import ca.nordencapital.masterdb.auth.permission.Module;
import ca.nordencapital.masterdb.auth.permission.RequiresPermission;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import ca.nordencapital.masterdb.consent.ConsentService.ConsentType;
import ca.nordencapital.masterdb.consent.ConsentService.ContactConsent;
import ca.nordencapital.masterdb.consent.ConsentService.RecordRequest;
import ca.nordencapital.masterdb.consent.ConsentService.RecordView;
import ca.nordencapital.masterdb.consent.ConsentService.WordingRequest;
import ca.nordencapital.masterdb.consent.ConsentService.WordingView;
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
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Consent wordings per brand (versioned) and opt-ins per contact, in the current workspace. */
@Tag(name = "Consent")
@RestController
@WorkspaceScoped
public class ConsentController {

    private final ConsentService consent;

    public ConsentController(ConsentService consent) {
        this.consent = consent;
    }

    public record WordingBody(UUID brandId, @Size(max = 300) String title, @Size(max = 6000) String text,
            ConsentType consentType, Integer impliedMonths) {
    }

    public record RecordBody(UUID wordingId, @Size(max = 300) String source, @Size(max = 600) String form,
            @Size(max = 64) String ip, Instant optedInAt, @Size(max = 600) String note) {
    }

    @Operation(summary = "Consent wordings", description = "Every version of the wordings of this workspace's brands "
            + "(`brand` = one brand), newest version first; `latest` marks each brand's current one; `optIns` = how "
            + "many opt-ins point at it.")
    @RequiresPermission(module = Module.CONSENT, action = Action.VIEW)
    @GetMapping("/api/v1/consent/wordings")
    public List<WordingView> wordings(@RequestParam(required = false) UUID brand) {
        return consent.wordings(brand);
    }

    @Operation(summary = "Add a wording version", description = "`brandId` (a brand of this workspace, not archived), "
            + "`title`, `text` (the exact words shown), `consentType` EXPRESS (default) or IMPLIED with "
            + "`impliedMonths` (1–120, default 24). Gets the brand's next version number; earlier versions never "
            + "change. 201.")
    @RequiresPermission(module = Module.CONSENT, action = Action.CREATE)
    @PostMapping("/api/v1/consent/wordings")
    public ResponseEntity<WordingView> addWording(@AuthenticationPrincipal AuthPrincipal caller,
            @Validated @RequestBody WordingBody body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(consent.addWording(caller, new WordingRequest(
                body.brandId(), body.title(), body.text(), body.consentType(), body.impliedMonths())));
    }

    @Operation(summary = "A contact's consent", description = "Per brand of this workspace (the contact's brands and "
            + "any with an opt-in): `status` NONE|VALID|EXPIRED|WITHDRAWN, the latest opt-in, `blocked` (Do Not Email "
            + "for that brand) and `emailable` (VALID and not blocked); plus every opt-in here, newest first.")
    @RequiresPermission(module = Module.CONTACTS, action = Action.VIEW)
    @GetMapping("/api/v1/contacts/{id}/consent")
    public ContactConsent ofContact(@PathVariable UUID id) {
        return consent.ofContact(id);
    }

    @Operation(summary = "Record an opt-in", description = "`wordingId` (the version the person agreed to; its brand "
            + "is the consent's brand), `source` (e.g. \"Website form\"), and `ip` and/or `form` (the form or page) "
            + "required; `optedInAt` (default now, never in the future), `note` optional. Never edited afterwards. On "
            + "the timeline and in the activity log. 201.")
    @RequiresPermission(module = Module.CONSENT, action = Action.CREATE)
    @PostMapping("/api/v1/contacts/{id}/consent")
    public ResponseEntity<RecordView> record(@AuthenticationPrincipal AuthPrincipal caller, @PathVariable UUID id,
            @Validated @RequestBody RecordBody body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(consent.record(caller, id, new RecordRequest(
                body.wordingId(), body.source(), body.form(), body.ip(), body.optedInAt(), body.note())));
    }
}
