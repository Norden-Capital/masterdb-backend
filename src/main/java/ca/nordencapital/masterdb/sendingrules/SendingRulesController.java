package ca.nordencapital.masterdb.sendingrules;

import ca.nordencapital.masterdb.auth.permission.Action;
import ca.nordencapital.masterdb.auth.permission.Module;
import ca.nordencapital.masterdb.auth.permission.RequiresPermission;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import ca.nordencapital.masterdb.sendingrules.SendingRulesService.Overview;
import ca.nordencapital.masterdb.sendingrules.SendingRulesService.RuleSet;
import ca.nordencapital.masterdb.sendingrules.SendingRulesService.SaveRequest;
import ca.nordencapital.masterdb.workspace.WorkspaceScoped;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Size;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** Sending Rules of the current workspace (business default + brand overrides), versioned. */
@Tag(name = "Sending rules")
@RestController
@WorkspaceScoped
@RequestMapping("/api/v1/sending-rules")
public class SendingRulesController {

    private final SendingRulesService rules;

    public SendingRulesController(SendingRulesService rules) {
        this.rules = rules;
    }

    public record SaveBody(UUID brandId, Boolean inherit, Boolean requireConsent, Boolean requireFresh,
            Integer freshMonths, Boolean excludeCatchAll, Boolean excludeUnknown, Integer maxEmailsPerWeek,
            @Size(max = 600) String note) {
    }

    @Operation(summary = "Sending rules", description = "The business rules (`business`, null = never saved: the "
            + "defaults apply), and per brand its own latest version (`own`) and the rules in force (`effective.from` "
            + "BRAND|BUSINESS|DEFAULT). `always` = the checks nobody can turn off.")
    @RequiresPermission(module = Module.SENDING_RULES, action = Action.VIEW)
    @GetMapping
    public Overview overview() {
        return rules.overview();
    }

    @Operation(summary = "Versions", description = "Every saved version, newest first: the business rules, or one "
            + "brand's (`brand`).")
    @RequiresPermission(module = Module.SENDING_RULES, action = Action.VIEW)
    @GetMapping("/history")
    public List<RuleSet> history(@RequestParam(required = false) UUID brand) {
        return rules.history(brand);
    }

    @Operation(summary = "Change the rules", description = "Saves a new version for the business (`brandId` empty) "
            + "or one brand. `requireConsent` (valid consent for every brand, not only those marked consent required), "
            + "`requireFresh` + `freshMonths` (1–24), `excludeCatchAll`, `excludeUnknown` (no conclusive result yet), "
            + "`maxEmailsPerWeek` (1–50, 0 = none; stored for the future sending software, not enforced), `note`. "
            + "Fields left out keep the values in force. `inherit` true: the brand follows the business rules again. "
            + "Needs SENDING_RULES:EDIT (the Owner always).")
    @RequiresPermission(module = Module.SENDING_RULES, action = Action.EDIT)
    @PutMapping
    public Overview save(@AuthenticationPrincipal AuthPrincipal caller, @Validated @RequestBody SaveBody body) {
        return rules.save(caller, new SaveRequest(body.brandId(), body.inherit(), body.requireConsent(),
                body.requireFresh(), body.freshMonths(), body.excludeCatchAll(), body.excludeUnknown(),
                body.maxEmailsPerWeek(), body.note()));
    }
}
