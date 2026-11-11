package ca.nordencapital.masterdb.auth.login;

import ca.nordencapital.masterdb.auth.user.User;
import ca.nordencapital.masterdb.auth.user.UserRepository;
import ca.nordencapital.masterdb.crypto.SecretCipher;
import ca.nordencapital.masterdb.web.security.LoginRateLimiter;
import ca.nordencapital.testsupport.MutableClock;
import ca.nordencapital.testsupport.TestDatabase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** M10.3–M10.5: the Backups page API (Owner only, queued requests, restore re-checks) and Owner-only activity. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(MutableClock.Config.class)
class BackupFlowTest {

    static final Instant T0 = Instant.parse("2026-11-11T12:00:07Z");
    static final String PASSWORD = "correct-horse-battery-staple";
    static final String OWNER = "owner@example.com";
    static final String MEMBER = "jane@example.com";
    static final String NIGHTLY = "masterdb-20261110-031702";
    static final String MANUAL = "masterdb-20261111-091500-manual";
    static final Path STATUS_DIR;

    static {
        try {
            STATUS_DIR = Files.createTempDirectory("backup-status");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String hash;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        TestDatabase.register(registry);
        registry.add("app.backups.status-file", () -> STATUS_DIR.resolve("status.json").toString());
    }

    @LocalServerPort
    int port;
    @Autowired
    UserRepository users;
    @Autowired
    PasswordEncoder encoder;
    @Autowired
    MutableClock clock;
    @Autowired
    LoginRateLimiter limiter;
    @Autowired
    LoginService loginService;
    @Autowired
    SecretCipher cipher;
    @Autowired
    JdbcTemplate jdbc;

    AuthTestClient client;
    TwoFactorFixture fixture;

    @BeforeEach
    void setUp() throws IOException {
        clock.set(T0);
        limiter.clear();
        loginService.clearUnknownAccountAttempts();
        jdbc.update("delete from backup_requests");
        users.deleteAll();
        jdbc.update("delete from activity_log");
        if (hash == null) {
            hash = encoder.encode(PASSWORD);
        }
        users.save(User.newOwner(OWNER, "Olivia Owner", hash));
        users.save(AuthFlowTest.activeWith(MEMBER, "Jane Member", hash));
        client = new AuthTestClient(port);
        fixture = new TwoFactorFixture(users, cipher, clock, client);
        fixture.enrol(OWNER);
        fixture.enrol(MEMBER);
        writeStatus();
    }

    @AfterEach
    void tearDown() {
        jdbc.update("delete from backup_requests");
        users.deleteAll();
        limiter.clear();
    }

    // ---- Owner only ---------------------------------------------------------------------------

    @Test
    void onlyTheOwnerGetsInEvenWithOldGrantRows() throws Exception {
        // Rows from before V23 (when these could be granted) must give nothing.
        Long jane = users.findByEmail(MEMBER).orElseThrow().getId();
        for (String grant : List.of("BACKUPS:VIEW", "BACKUPS:RUN", "BACKUPS:DELETE", "ACTIVITY_LOG:VIEW",
                "ACTIVITY_LOG:EXPORT")) {
            String[] p = grant.split(":");
            jdbc.update("insert into user_permissions (user_id, module, action) values (?,?,?)", jane, p[0], p[1]);
        }
        String member = fixture.signIn(MEMBER, PASSWORD);
        assertThat(client.me(member).body()).doesNotContain("BACKUPS", "ACTIVITY_LOG");
        for (String[] call : new String[][] {{"GET", "/api/v1/backups"}, {"POST", "/api/v1/backups/run"},
                {"POST", "/api/v1/backups/pause"}, {"POST", "/api/v1/backups/resume"},
                {"PUT", "/api/v1/backups/settings"}, {"DELETE", "/api/v1/backups/" + NIGHTLY},
                {"POST", "/api/v1/backups/" + NIGHTLY + "/restore-test"},
                {"POST", "/api/v1/backups/" + NIGHTLY + "/restore"},
                {"GET", "/api/v1/activity"}, {"GET", "/api/v1/activity/export"}}) {
            HttpResponse<String> r = client.send(call[0], call[1], member, "{}");
            assertThat(r.statusCode()).as(call[0] + " " + call[1]).isEqualTo(403);
            assertThat(r.body()).contains("FORBIDDEN");
        }
        assertThat(jdbc.queryForObject("select count(*) from backup_requests", Integer.class)).isZero();

        String owner = fixture.signIn(OWNER, PASSWORD);
        assertThat(client.send("GET", "/api/v1/backups", owner, null).statusCode()).isEqualTo(200);
        assertThat(client.send("GET", "/api/v1/activity", owner, null).statusCode()).isEqualTo(200);
        // The member's own actions are still recorded.
        assertThat(jdbc.queryForList("select actor_label from activity_log where action = 'LOGIN_SUCCEEDED'",
                String.class)).contains(MEMBER, OWNER);
    }

    @Test
    void activityAndBackupsAreNotGrantable() throws Exception {
        String owner = fixture.signIn(OWNER, PASSWORD);
        String catalogue = client.send("GET", "/api/v1/permissions/catalogue", owner, null).body();
        assertThat(catalogue).contains("\"key\":\"CONTACTS\"").doesNotContain("\"key\":\"BACKUPS\"",
                "\"key\":\"ACTIVITY_LOG\"", "BACKUPS:", "ACTIVITY_LOG:");
        String jane = users.findByEmail(MEMBER).orElseThrow().getPublicId().toString();
        for (String p : List.of("BACKUPS:RUN", "ACTIVITY_LOG:VIEW")) {
            HttpResponse<String> r = client.send("PUT", "/api/v1/users/" + jane + "/permissions", owner,
                    "{\"permissions\":[\"" + p + "\"]}");
            assertThat(r.statusCode()).as(p).isEqualTo(400);
            assertThat(r.body()).contains("VALIDATION_FAILED");
        }
    }

    // ---- reading ------------------------------------------------------------------------------

    @Test
    void theOverviewShowsTheServerStateAndExplicitNulls() throws Exception {
        String owner = fixture.signIn(OWNER, PASSWORD);
        HttpResponse<String> r = client.send("GET", "/api/v1/backups", owner, null);
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).contains("\"lastRunAt\":\"2026-11-11T09:15:04Z\"", "\"lastOk\":false",
                "\"lastError\":\"pg_dump failed; previous dumps left untouched\"", "\"paused\":false",
                "\"schedule\":\"DAILY\"", "\"time\":\"03:15\"", "\"weekday\":null", "\"retentionDays\":14",
                "\"nextRunAt\":\"2026-11-12T02:17:00Z\"", "\"lastRestoreTestOk\":true", "\"offsite\":null",
                "\"requests\":[]");
        // Newest first; kind from the file name; nothing that is not a backup name.
        assertThat(r.body()).contains("{\"id\":\"" + MANUAL + "\",\"fileName\":\"" + MANUAL + ".dump\","
                + "\"createdAt\":\"2026-11-11T08:15:00Z\",\"sizeBytes\":2503,\"ok\":true,\"kind\":\"MANUAL\","
                + "\"offsiteCopied\":false}");
        assertThat(r.body().indexOf(MANUAL)).isLessThan(r.body().indexOf(NIGHTLY));
        assertThat(r.body()).contains("\"kind\":\"NIGHTLY\"").doesNotContain("evil");

        // No file yet (fresh server): still 200, nothing known.
        Files.delete(STATUS_DIR.resolve("status.json"));
        assertThat(client.send("GET", "/api/v1/backups", owner, null).body())
                .contains("\"lastRunAt\":null", "\"items\":[]");
    }

    @Test
    void theOwnerDashboardShowsTheLastBackup() throws Exception {
        String owner = fixture.signIn(OWNER, PASSWORD);
        assertThat(client.send("GET", "/api/v1/dashboard/summary", owner, null).body())
                .contains("\"lastBackup\":{\"at\":\"2026-11-11T09:15:04Z\",\"ok\":false");
    }

    // ---- requests -----------------------------------------------------------------------------

    @Test
    void actionsAreQueuedOneAtATimeAndFollowTheirLifecycle() throws Exception {
        String owner = fixture.signIn(OWNER, PASSWORD);
        HttpResponse<String> run = client.send("POST", "/api/v1/backups/run", owner, null);
        assertThat(run.statusCode()).isEqualTo(202);
        assertThat(run.body()).contains("\"action\":\"RUN\"", "\"status\":\"QUEUED\"", "\"backupId\":null",
                "\"message\":null", "\"finishedAt\":null", "\"by\":\"" + OWNER + "\"");
        long id = jdbc.queryForObject("select id from backup_requests", Long.class);

        // Anything else while one is queued or running: 409.
        HttpResponse<String> busy = client.send("POST", "/api/v1/backups/pause", owner, null);
        assertThat(busy.statusCode()).isEqualTo(409);
        assertThat(busy.body()).contains("CONFLICT");

        // What the helper on the VPS does.
        jdbc.update("update backup_requests set status = 'RUNNING', started_at = now() where id = ?", id);
        assertThat(client.send("POST", "/api/v1/backups/pause", owner, null).statusCode()).isEqualTo(409);
        jdbc.update("update backup_requests set status = 'DONE', message = 'OK: x.dump', finished_at = now() "
                + "where id = ?", id);
        String overview = client.send("GET", "/api/v1/backups", owner, null).body();
        assertThat(overview).contains("\"status\":\"DONE\"", "\"message\":\"OK: x.dump\"");

        assertThat(client.send("POST", "/api/v1/backups/pause", owner, null).statusCode()).isEqualTo(202);
        jdbc.update("update backup_requests set status = 'FAILED' where status = 'QUEUED'");
        assertThat(client.send("POST", "/api/v1/backups/resume", owner, null).statusCode()).isEqualTo(202);

        assertThat(jdbc.queryForList("select details->>'action' from activity_log where action = 'BACKUP_REQUESTED' "
                + "order by id", String.class)).containsExactly("RUN", "PAUSE", "RESUME");
        // The database itself refuses a second active request, whatever the code does.
        assertThat(jdbc.queryForObject("select count(*) from backup_requests where status in ('QUEUED','RUNNING')",
                Integer.class)).isEqualTo(1);
    }

    @Test
    void settingsAreValidated() throws Exception {
        String owner = fixture.signIn(OWNER, PASSWORD);
        for (String bad : List.of(
                "{\"schedule\":\"HOURLY\",\"time\":\"03:15\",\"weekday\":null,\"retentionDays\":14}",
                "{\"schedule\":\"DAILY\",\"time\":\"24:00\",\"weekday\":null,\"retentionDays\":14}",
                "{\"schedule\":\"DAILY\",\"time\":\"3:15\",\"weekday\":null,\"retentionDays\":14}",
                "{\"schedule\":\"DAILY\",\"time\":\"03:15; rm -rf /\",\"weekday\":null,\"retentionDays\":14}",
                "{\"schedule\":\"DAILY\",\"time\":\"03:15\",\"weekday\":\"MON\",\"retentionDays\":14}",
                "{\"schedule\":\"WEEKLY\",\"time\":\"03:15\",\"weekday\":null,\"retentionDays\":14}",
                "{\"schedule\":\"WEEKLY\",\"time\":\"03:15\",\"weekday\":\"Monday\",\"retentionDays\":14}",
                "{\"schedule\":\"DAILY\",\"time\":\"03:15\",\"weekday\":null,\"retentionDays\":0}",
                "{\"schedule\":\"DAILY\",\"time\":\"03:15\",\"weekday\":null,\"retentionDays\":366}",
                "{\"schedule\":\"DAILY\",\"time\":\"03:15\",\"weekday\":null}")) {
            HttpResponse<String> r = client.send("PUT", "/api/v1/backups/settings", owner, bad);
            assertThat(r.statusCode()).as(bad).isEqualTo(400);
            assertThat(r.body()).as(bad).contains("VALIDATION_FAILED");
        }
        assertThat(jdbc.queryForObject("select count(*) from backup_requests", Integer.class)).isZero();

        HttpResponse<String> ok = client.send("PUT", "/api/v1/backups/settings", owner,
                "{\"schedule\":\"WEEKLY\",\"time\":\"02:30\",\"weekday\":\"SUN\",\"retentionDays\":30}");
        assertThat(ok.statusCode()).isEqualTo(202);
        assertThat(jdbc.queryForMap("select action, schedule, run_time, weekday, retention_days from backup_requests"))
                .containsEntry("action", "SETTINGS").containsEntry("schedule", "WEEKLY")
                .containsEntry("run_time", "02:30").containsEntry("weekday", "SUN")
                .containsEntry("retention_days", 30);
    }

    @Test
    void backupIdsMustBeKnownBackupNames() throws Exception {
        String owner = fixture.signIn(OWNER, PASSWORD);
        for (String id : List.of("masterdb-20990101-000000", "evil", "masterdb-20261110-031702.dump",
                "..%2F..%2Fetc%2Fpasswd", "masterdb-20261110-031702-other", "%2Fvar%2Flib")) {
            HttpResponse<String> del = client.send("DELETE", "/api/v1/backups/" + id, owner, null);
            assertThat(del.statusCode()).as(id).isIn(400, 404);
            assertThat(client.send("POST", "/api/v1/backups/" + id + "/restore-test", owner, null).statusCode())
                    .as(id).isIn(400, 404);
        }
        assertThat(jdbc.queryForObject("select count(*) from backup_requests", Integer.class)).isZero();

        HttpResponse<String> test = client.send("POST", "/api/v1/backups/" + NIGHTLY + "/restore-test", owner, null);
        assertThat(test.statusCode()).isEqualTo(202);
        assertThat(test.body()).contains("\"action\":\"RESTORE_TEST\"", "\"backupId\":\"" + NIGHTLY + "\"");
        jdbc.update("update backup_requests set status = 'DONE'");
        HttpResponse<String> del = client.send("DELETE", "/api/v1/backups/" + MANUAL, owner, null);
        assertThat(del.statusCode()).isEqualTo(202);
        assertThat(del.body()).contains("\"action\":\"DELETE\"", "\"backupId\":\"" + MANUAL + "\"");
    }

    @Test
    void theOnlyBackupCannotBeDeleted() throws Exception {
        Files.writeString(STATUS_DIR.resolve("status.json"), "{\"backups\":[{\"file\":\"" + NIGHTLY
                + ".dump\",\"sizeBytes\":10,\"createdAt\":\"2026-11-10T02:17:05Z\"}]}");
        String owner = fixture.signIn(OWNER, PASSWORD);
        assertThat(client.send("DELETE", "/api/v1/backups/" + NIGHTLY, owner, null).statusCode()).isEqualTo(409);
    }

    @Test
    void restoreNeedsTheExactFileNameAndAValidCode() throws Exception {
        String owner = fixture.signIn(OWNER, PASSWORD);
        String path = "/api/v1/backups/" + NIGHTLY + "/restore";

        HttpResponse<String> wrongName = client.send("POST", path, owner,
                "{\"confirm\":\"" + NIGHTLY + "\",\"code\":\"" + fixture.nextCode(OWNER) + "\"}");
        assertThat(wrongName.statusCode()).isEqualTo(400);
        assertThat(wrongName.body()).contains("VALIDATION_FAILED", "confirm");
        assertThat(client.send("POST", path, owner, "{\"confirm\":\"" + NIGHTLY.toUpperCase() + ".DUMP\","
                + "\"code\":\"123456\"}").statusCode()).isEqualTo(400);
        assertThat(client.send("POST", path, owner, "{\"confirm\":\"" + NIGHTLY + ".dump\",\"code\":\"12ab\"}")
                .body()).contains("VALIDATION_FAILED", "code");

        HttpResponse<String> wrongCode = client.send("POST", path, owner,
                "{\"confirm\":\"" + NIGHTLY + ".dump\",\"code\":\"000000\"}");
        assertThat(wrongCode.statusCode()).isEqualTo(400);
        assertThat(wrongCode.body()).contains("INVALID_TWO_FACTOR_CODE");
        assertThat(jdbc.queryForObject("select count(*) from backup_requests", Integer.class)).isZero();
        assertThat(jdbc.queryForList("select details->>'reason' from activity_log where action = "
                + "'BACKUP_RESTORE_REFUSED' order by id", String.class))
                .containsExactly("file_name", "file_name", "2fa_code");

        String code = fixture.nextCode(OWNER);
        HttpResponse<String> ok = client.send("POST", path, owner,
                "{\"confirm\":\"" + NIGHTLY + ".dump\",\"code\":\"" + code + "\"}");
        assertThat(ok.statusCode()).as(ok.body()).isEqualTo(202);
        assertThat(ok.body()).contains("\"action\":\"RESTORE\"", "\"status\":\"QUEUED\"");
        // A code works once.
        jdbc.update("update backup_requests set status = 'DONE'");
        assertThat(client.send("POST", path, owner, "{\"confirm\":\"" + NIGHTLY + ".dump\",\"code\":\"" + code
                + "\"}").body()).contains("INVALID_TWO_FACTOR_CODE");
        // Nothing secret in the log.
        String everything = String.join("\n", jdbc.queryForList("select activity_log::text from activity_log",
                String.class));
        assertThat(everything).doesNotContain(code, "000000");
    }

    private static void writeStatus() throws IOException {
        Files.writeString(STATUS_DIR.resolve("status.json"), """
                {
                  "lastBackup": {"startedAt": "2026-11-11T09:15:00Z", "finishedAt": "2026-11-11T09:15:04Z",
                                 "ok": false, "file": null, "sizeBytes": null, "durationMs": 4000,
                                 "error": "pg_dump failed; previous dumps left untouched", "kind": "MANUAL"},
                  "lastRestoreTest": {"at": "2026-11-08T03:01:00Z", "ok": true, "detail": "PASS: ..."},
                  "retentionDays": 14,
                  "schedule": {"backup": ["*-*-* 03:15:00"], "restoreTest": ["Sun *-*-* 04:00:00"]},
                  "backupSchedule": {"schedule": "DAILY", "time": "03:15", "weekday": null},
                  "paused": false,
                  "nextRunAt": "2026-11-12T02:17:00Z",
                  "offsite": null,
                  "backups": [
                    {"file": "masterdb-20261110-031702.dump", "sizeBytes": 2600, "createdAt": "2026-11-10T02:17:05Z",
                     "kind": "NIGHTLY", "ok": true, "offsiteCopied": false},
                    {"file": "masterdb-20261111-091500-manual.dump", "sizeBytes": 2503,
                     "createdAt": "2026-11-11T08:15:00Z", "kind": "MANUAL", "ok": true, "offsiteCopied": false},
                    {"file": "../evil.dump", "sizeBytes": 1, "createdAt": "2026-11-11T08:15:00Z"}
                  ],
                  "updatedAt": "2026-11-11T11:59:00Z"
                }
                """);
    }
}
