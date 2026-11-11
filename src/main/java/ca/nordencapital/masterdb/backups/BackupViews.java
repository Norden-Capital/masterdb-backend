package ca.nordencapital.masterdb.backups;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;

/**
 * What the Backups page gets. Nulls are sent as {@code null} (not left out, as
 * elsewhere in the API): the page tells "never happened" from "failed".
 */
public final class BackupViews {

    private BackupViews() {
    }

    /** Off-site copy; {@code null} until a target is set up (M10.6). */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Offsite(String target, Instant lastCopyAt, Boolean ok) {
    }

    /**
     * @param schedule  DAILY or WEEKLY; {@code time} is HH:mm server time, {@code weekday} MON..SUN for WEEKLY
     * @param updatedAt when the VPS last wrote the state (null: not known yet)
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Status(Instant lastRunAt, Boolean lastOk, Long lastSizeBytes, String lastError, Instant nextRunAt,
            boolean paused, String schedule, String time, String weekday, Integer retentionDays,
            Instant lastRestoreTestAt, Boolean lastRestoreTestOk, Offsite offsite, Instant updatedAt) {
    }

    /** One dump. {@code id} is the file name without ".dump". kind: NIGHTLY, MANUAL, SAFETY. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Item(String id, String fileName, Instant createdAt, long sizeBytes, boolean ok, String kind,
            boolean offsiteCopied) {
    }

    /**
     * One queued action. action: RUN, PAUSE, RESUME, SETTINGS, DELETE, RESTORE_TEST, RESTORE;
     * status: QUEUED, RUNNING, DONE, FAILED; by: the email of who asked.
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Request(long id, String action, String backupId, String status, String message,
            Instant createdAt, Instant finishedAt, String by) {
    }

    public record Overview(Status status, List<Item> items, List<Request> requests) {
    }
}
