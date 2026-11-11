package ca.nordencapital.masterdb.backups;

import ca.nordencapital.masterdb.auth.permission.OwnerOnly;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import ca.nordencapital.masterdb.backups.BackupService.Settings;
import ca.nordencapital.masterdb.backups.BackupViews.Overview;
import ca.nordencapital.masterdb.backups.BackupViews.Request;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The Backups page (Administration, Owner only). Reading shows the state the
 * VPS writes; each action is queued and answered 202 with its request row, then
 * carried out by the helper on the VPS within a few seconds (poll GET for the
 * outcome). One action at a time: 409 CONFLICT while another is queued or running.
 */
@Tag(name = "Backups")
@OwnerOnly
@RestController
@RequestMapping("/api/v1/backups")
public class BackupController {

    private final BackupService service;

    public BackupController(BackupService service) {
        this.service = service;
    }

    public record RestoreBody(String confirm, String code) {
    }

    @Operation(summary = "Backup state, backups and recent requests")
    @GetMapping
    public Overview overview() {
        return service.overview();
    }

    @Operation(summary = "Back up now (a MANUAL backup)")
    @PostMapping("/run")
    public ResponseEntity<Request> run(@AuthenticationPrincipal AuthPrincipal me) {
        return accepted(service.run(me));
    }

    @Operation(summary = "Pause the scheduled backups")
    @PostMapping("/pause")
    public ResponseEntity<Request> pause(@AuthenticationPrincipal AuthPrincipal me) {
        return accepted(service.pause(me));
    }

    @Operation(summary = "Resume the scheduled backups")
    @PostMapping("/resume")
    public ResponseEntity<Request> resume(@AuthenticationPrincipal AuthPrincipal me) {
        return accepted(service.resume(me));
    }

    @Operation(summary = "Change schedule and retention", description = "schedule DAILY|WEEKLY, time HH:mm (server "
            + "time), weekday MON..SUN for WEEKLY (null for DAILY), retentionDays 1..365.")
    @PutMapping("/settings")
    public ResponseEntity<Request> settings(@AuthenticationPrincipal AuthPrincipal me, @RequestBody Settings body) {
        return accepted(service.settings(me, body));
    }

    @Operation(summary = "Delete a backup", description = "Refused (409) for the only backup left.")
    @DeleteMapping("/{id}")
    public ResponseEntity<Request> delete(@AuthenticationPrincipal AuthPrincipal me, @PathVariable String id) {
        return accepted(service.delete(me, id));
    }

    @Operation(summary = "Test-restore a backup into a throwaway scratch database")
    @PostMapping("/{id}/restore-test")
    public ResponseEntity<Request> restoreTest(@AuthenticationPrincipal AuthPrincipal me, @PathVariable String id) {
        return accepted(service.restoreTest(me, id));
    }

    @Operation(summary = "Restore over the live database", description = "confirm = the backup's file name, typed "
            + "exactly; code = a current 6-digit authenticator code (400 INVALID_TWO_FACTOR_CODE if wrong). The "
            + "helper makes a SAFETY backup first, stops the app (it is unreachable for a minute or more), "
            + "restores, and starts it again; on any failure it puts the original database back.")
    @PostMapping("/{id}/restore")
    public ResponseEntity<Request> restore(@AuthenticationPrincipal AuthPrincipal me, @PathVariable String id,
            @RequestBody RestoreBody body) {
        return accepted(service.restore(me, id, body == null ? null : body.confirm(),
                body == null ? null : body.code()));
    }

    private static ResponseEntity<Request> accepted(Request request) {
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(request);
    }
}
