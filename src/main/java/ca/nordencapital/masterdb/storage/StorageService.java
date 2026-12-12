package ca.nordencapital.masterdb.storage;

import ca.nordencapital.masterdb.backups.BackupStatusReader;
import ca.nordencapital.masterdb.backups.BackupViews;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.stream.Stream;

/**
 * How much of the server's disk MasterDB uses, for the line at the bottom of
 * the second sidebar: the PostgreSQL database plus the files the app keeps
 * (uploaded files waiting to be imported, and the database backups listed in
 * the backup status file), out of the size of the disk the uploads live on.
 * Counted at most once per {@code app.storage.cache} (5 minutes); when a part
 * can't be read the answer is null and the line is hidden.
 */
@Service
public class StorageService {

    private static final Logger log = LoggerFactory.getLogger(StorageService.class);

    private final JdbcTemplate jdbc;
    private final BackupStatusReader backups;
    private final Path uploads;
    private final Clock clock;
    private final Duration cache;
    private volatile Cached cached;

    public StorageService(JdbcTemplate jdbc, BackupStatusReader backups, @Value("${app.lists.upload-dir}") String uploads,
            Clock clock, @Value("${app.storage.cache:5m}") Duration cache) {
        this.jdbc = jdbc;
        this.backups = backups;
        this.uploads = Path.of(uploads).toAbsolutePath();
        this.clock = clock;
        this.cache = cache;
    }

    /**
     * {@code usedBytes} = database + files; {@code totalBytes} = the disk's size. {@code countedAt}: when it was
     * counted (cached).
     */
    public record Usage(long usedBytes, long totalBytes, long databaseBytes, long filesBytes, Instant countedAt) {
    }

    private record Cached(Usage usage, Instant at) {
    }

    /** The usage, or null when the numbers can't be read. */
    public Usage usage() {
        Instant now = clock.instant();
        Cached c = cached;
        if (c != null && now.isBefore(c.at().plus(cache))) {
            return c.usage();
        }
        Usage u = count(now);
        cached = new Cached(u, now);
        return u;
    }

    private Usage count(Instant now) {
        try {
            Long db = jdbc.queryForObject("select pg_database_size(current_database())", Long.class);
            Files.createDirectories(uploads);
            long total = Files.getFileStore(uploads).getTotalSpace();
            long files = folderSize(uploads) + backupBytes();
            if (db == null || total <= 0) {
                return null;
            }
            return new Usage(db + files, total, db, files, now);
        } catch (IOException | RuntimeException e) {
            log.warn("storage usage not counted: {}", e.toString());
            return null;
        }
    }

    private long backupBytes() {
        BackupStatusReader.Snapshot s = backups.read();
        return s == null || s.items() == null ? 0 : s.items().stream().mapToLong(BackupViews.Item::sizeBytes).sum();
    }

    static long folderSize(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return 0;
        }
        try (Stream<Path> files = Files.walk(dir)) {
            return files.filter(Files::isRegularFile).mapToLong(p -> {
                try {
                    return Files.size(p);
                } catch (IOException e) {
                    return 0;
                }
            }).sum();
        }
    }
}
