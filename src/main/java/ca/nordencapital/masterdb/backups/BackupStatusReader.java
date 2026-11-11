package ca.nordencapital.masterdb.backups;

import ca.nordencapital.masterdb.backups.BackupViews.Item;
import ca.nordencapital.masterdb.backups.BackupViews.Offsite;
import ca.nordencapital.masterdb.backups.BackupViews.Status;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Reads the backup state the VPS writes: {@code status.json} from the backup
 * scripts (deploy/backup/masterdb-backup-status.py), mounted read-only into the
 * container. The app never writes it. A missing or unreadable file means "not
 * known yet": empty status, no items, never an error page.
 */
@Component
public class BackupStatusReader {

    private static final Logger log = LoggerFactory.getLogger(BackupStatusReader.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Only 2 MB: the file lists at most a few hundred dumps. */
    private static final long MAX_BYTES = 2L * 1024 * 1024;

    private final Path file;

    public BackupStatusReader(@Value("${app.backups.status-file:/run/masterdb-backup/status.json}") String file) {
        this.file = Path.of(file);
    }

    public record Snapshot(Status status, List<Item> items) {
        static Snapshot empty() {
            return new Snapshot(new Status(null, null, null, null, null, false, null, null, null, null, null, null,
                    null, null), List.of());
        }
    }

    public Snapshot read() {
        JsonNode root;
        try {
            if (Files.size(file) > MAX_BYTES) {
                log.warn("backup status file too large, ignored: {}", file);
                return Snapshot.empty();
            }
            root = JSON.readTree(Files.readString(file));
        } catch (NoSuchFileException e) {
            return Snapshot.empty();
        } catch (Exception e) {
            log.warn("backup status file unreadable: {} ({})", file, e.getClass().getSimpleName());
            return Snapshot.empty();
        }
        try {
            return parse(root);
        } catch (RuntimeException e) {
            log.warn("backup status file has an unexpected shape: {} ({})", file, e.getClass().getSimpleName());
            return Snapshot.empty();
        }
    }

    static Snapshot parse(JsonNode root) {
        JsonNode last = root.path("lastBackup");
        JsonNode test = root.path("lastRestoreTest");
        JsonNode sched = root.path("backupSchedule");
        JsonNode off = root.path("offsite");
        Offsite offsite = off.isObject()
                ? new Offsite(text(off, "target"), instant(off, "lastCopyAt"), bool(off, "ok")) : null;
        Status status = new Status(
                last.isObject() ? instant(last, "finishedAt") : null,
                last.isObject() ? bool(last, "ok") : null,
                last.isObject() ? number(last, "sizeBytes") : null,
                last.isObject() ? text(last, "error") : null,
                instant(root, "nextRunAt"),
                root.path("paused").asBoolean(false),
                sched.isObject() ? text(sched, "schedule") : null,
                sched.isObject() ? text(sched, "time") : null,
                sched.isObject() ? text(sched, "weekday") : null,
                root.path("retentionDays").isNumber() ? root.path("retentionDays").asInt() : null,
                test.isObject() ? instant(test, "at") : null,
                test.isObject() ? bool(test, "ok") : null,
                offsite,
                instant(root, "updatedAt"));

        List<Item> items = new ArrayList<>();
        for (JsonNode b : root.path("backups")) {
            String fileName = text(b, "file");
            if (fileName == null || !fileName.endsWith(".dump")) {
                continue;
            }
            String id = fileName.substring(0, fileName.length() - ".dump".length());
            if (!BackupService.ID.matcher(id).matches()) {
                continue;
            }
            Long size = number(b, "sizeBytes");
            Boolean copied = bool(b, "offsiteCopied");
            items.add(new Item(id, fileName, instant(b, "createdAt"), size == null ? 0 : size,
                    !Boolean.FALSE.equals(bool(b, "ok")), kind(id), Boolean.TRUE.equals(copied)));
        }
        items.sort((a, c) -> c.id().substring("masterdb-".length(), "masterdb-".length() + 15)
                .compareTo(a.id().substring("masterdb-".length(), "masterdb-".length() + 15)));
        return new Snapshot(status, List.copyOf(items));
    }

    /** NIGHTLY (timer), MANUAL ("run now"), SAFETY (made before a restore), from the file name. */
    static String kind(String id) {
        if (id.endsWith("-manual")) {
            return "MANUAL";
        }
        if (id.endsWith("-safety")) {
            return "SAFETY";
        }
        return "NIGHTLY";
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.path(field);
        return v.isString() ? v.asString() : null;
    }

    private static Boolean bool(JsonNode node, String field) {
        JsonNode v = node.path(field);
        return v.isBoolean() ? v.asBoolean() : null;
    }

    private static Long number(JsonNode node, String field) {
        JsonNode v = node.path(field);
        return v.isIntegralNumber() ? v.asLong() : null;
    }

    private static Instant instant(JsonNode node, String field) {
        String v = text(node, field);
        if (v == null) {
            return null;
        }
        try {
            return Instant.parse(v.toUpperCase(Locale.ROOT));
        } catch (RuntimeException e) {
            return null;
        }
    }
}
