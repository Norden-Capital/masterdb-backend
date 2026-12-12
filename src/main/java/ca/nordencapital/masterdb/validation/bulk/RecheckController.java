package ca.nordencapital.masterdb.validation.bulk;

import ca.nordencapital.masterdb.auth.permission.Action;
import ca.nordencapital.masterdb.auth.permission.Module;
import ca.nordencapital.masterdb.auth.permission.RequiresPermission;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import ca.nordencapital.masterdb.validation.bulk.RecheckService.Settings;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Settings of the nightly re-check of stale addresses (validation freshness). */
@Tag(name = "Validation")
@RestController
@RequestMapping("/api/v1/validation/recheck")
public class RecheckController {

    private final RecheckService recheck;

    public RecheckController(RecheckService recheck) {
        this.recheck = recheck;
    }

    public record RecheckBody(Boolean enabled, Integer dailyCap) {
    }

    @Operation(summary = "Nightly re-check", description = "On/off (OFF by default), the daily cap, how long a result "
            + "stays good (`freshMonths`), addresses queued today, stale addresses in ready lists now, and the last "
            + "run (when, how many, why nothing).")
    @RequiresPermission(module = Module.VALIDATION, action = Action.VIEW)
    @GetMapping
    public Settings get() {
        return recheck.settings();
    }

    @Operation(summary = "Change the nightly re-check", description = "`enabled` and/or `dailyCap` (1 to 50,000 "
            + "addresses per UTC day, over every workspace). Our own SMTP checker only, on every ready server, with "
            + "the normal pacing. Logged.")
    @RequiresPermission(module = Module.SETTINGS, action = Action.EDIT)
    @PutMapping
    public Settings update(@AuthenticationPrincipal AuthPrincipal caller, @RequestBody RecheckBody body) {
        return recheck.update(caller, body.enabled(), body.dailyCap());
    }
}
