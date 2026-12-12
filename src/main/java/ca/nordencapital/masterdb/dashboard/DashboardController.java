package ca.nordencapital.masterdb.dashboard;

import ca.nordencapital.masterdb.auth.permission.Action;
import ca.nordencapital.masterdb.auth.permission.Module;
import ca.nordencapital.masterdb.auth.permission.RequiresPermission;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import ca.nordencapital.masterdb.workspace.CurrentWorkspace;

/** Numbers for the start page. */
@Tag(name = "Dashboard")
@RestController
@RequestMapping("/api/v1/dashboard")
public class DashboardController {

    private final DashboardService dashboard;
    private final DashboardOverviewService overview;

    public DashboardController(DashboardService dashboard, DashboardOverviewService overview) {
        this.dashboard = dashboard;
        this.overview = overview;
    }

    @Operation(summary = "Start page counts", description = "Only numbers MasterDB really has today: users by "
            + "status, open sessions, activity log entries in the last 24 hours and 7 days. Counted from the "
            + "database at the moment of the call. For the Owner also lastBackup (from the VPS's backup state). "
            + "`workspace`: the current workspace's lists, addresses, jobs and checks (left out without a workspace).")
    @RequiresPermission(module = Module.DASHBOARD, action = Action.VIEW)
    @GetMapping("/summary")
    public DashboardService.Summary summary(@AuthenticationPrincipal AuthPrincipal me) {
        return dashboard.summary(me != null && me.owner(), me == null ? null : me.workspace());
    }

    @Operation(summary = "Module cards of the current workspace", description = "Contacts (total, new in 7 / 30 "
            + "days, by brand, by first source), data health (fresh / stale / never checked, last results), Do Not "
            + "Email (global vs this business, recent), consent per brand (valid / expired / withdrawn / none), "
            + "imports (recent lists, held rows waiting, duplicate files refused), validation (running and recent "
            + "jobs, nightly re-check), audiences (recent exports) and a 12-week trend (contacts, blocks). A card "
            + "the caller may not see (CONTACTS, DO_NOT_EMAIL, CONSENT, LISTS, VALIDATION, AUDIENCES : VIEW) is "
            + "left out. Owner: also `allBusinesses`. Counted set-based and cached per workspace for a few "
            + "minutes (`computedAt`, `cacheSeconds`); `refresh=true` recounts (at most every 5 seconds). No "
            + "sending numbers. 403 WORKSPACE_REQUIRED without a current workspace.")
    @RequiresPermission(module = Module.DASHBOARD, action = Action.VIEW)
    @GetMapping("/overview")
    public DashboardOverviewService.Overview overview(@AuthenticationPrincipal AuthPrincipal me,
            @RequestParam(defaultValue = "false") boolean refresh) {
        return overview.overview(me, CurrentWorkspace.get(), refresh);
    }
}
