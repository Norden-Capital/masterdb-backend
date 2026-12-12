package ca.nordencapital.masterdb.auth.login;

import ca.nordencapital.masterdb.validation.bulk.RecheckService;
import ca.nordencapital.masterdb.validation.bulk.RecheckService.RunResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Validation freshness: a result is good for 6 months; contacts and lists
 * show fresh / stale / never checked; the nightly re-check (OFF by default,
 * daily cap) checks stale addresses of ready lists again through the fake SSH
 * and mail servers, and its results feed freshness and Do Not Email like any
 * bulk job. Made-up addresses only (*.test).
 */
class ValidationFreshnessFlowTest extends ValidationFlowTestBase {

    @Autowired
    RecheckService recheck;

    @BeforeEach
    void setUpFreshness() {
        ListFlowTestBase.cleanLists(jdbc);
    }

    @AfterEach
    void tearDownFreshness() {
        ListFlowTestBase.cleanLists(jdbc);
    }

    // ---- helpers -------------------------------------------------------------------

    void validatedMonthsAgo(String email, int months, String category) {
        Instant at = clock.instant().atOffset(ZoneOffset.UTC).minusMonths(months).toInstant();
        jdbc.update("update contacts set validated_at = ?, validation_category = ? where email = ?",
                Timestamp.from(at), category, email);
    }

    String list(String... emails) {
        return ListFlowTestBase.seed(jdbc, Timestamp.from(clock.instant()), "Leads", "", "", 0, null, null, emails);
    }

    <T> T eventually(Supplier<T> read, java.util.function.Predicate<T> done) throws Exception {
        Instant end = Instant.now().plus(Duration.ofSeconds(15));
        T v = read.get();
        while (!done.test(v) && Instant.now().isBefore(end)) {
            Thread.sleep(50);
            v = read.get();
        }
        assertThat(done.test(v)).as(String.valueOf(v)).isTrue();
        return v;
    }

    String job(String id) {
        try {
            return get("/api/v1/validation/jobs/" + id).body();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- tests -----------------------------------------------------------------------

    @Test
    void contactsAndListsShowFreshStaleOrNeverChecked() throws Exception {
        HttpResponse<String> b = post("/api/v1/brands", "{\"name\":\"Quick Loans\"}");
        String brand = id(b.body());
        for (String e : new String[] {"new@fresh.test", "old@fresh.test", "none@fresh.test"}) {
            assertThat(post("/api/v1/contacts", "{\"email\":\"" + e + "\",\"brandId\":\"" + brand + "\"}")
                    .statusCode()).isIn(200, 201);
        }
        validatedMonthsAgo("new@fresh.test", 1, "VALID");
        validatedMonthsAgo("old@fresh.test", 7, "VALID");
        String l = list("new@fresh.test", "old@fresh.test", "none@fresh.test", "old@fresh.test");

        assertThat(get("/api/v1/lists/" + l).body()).contains("\"freshness\":{\"fresh\":1,\"stale\":2,\"never\":1}");
        // The lists table doesn't count it (one list's page only).
        assertThat(get("/api/v1/lists").body()).doesNotContain("\"freshness\"");
        String contacts = get("/api/v1/contacts?sort=email,asc").body();
        assertThat(contacts).containsSubsequence("\"email\":\"new@fresh.test\"", "\"freshness\":\"FRESH\"",
                "\"email\":\"none@fresh.test\"", "\"freshness\":\"NEVER\"", "\"email\":\"old@fresh.test\"",
                "\"freshness\":\"STALE\"");
        assertThat(get("/api/v1/contacts?freshness=STALE").body()).contains("old@fresh.test")
                .doesNotContain("new@fresh.test", "none@fresh.test");
        assertThat(get("/api/v1/contacts?freshness=NEVER").body()).contains("none@fresh.test")
                .doesNotContain("old@fresh.test");
        assertThat(get("/api/v1/contacts?freshness=SOON").statusCode()).isEqualTo(400);
        String old = jdbc.queryForObject("select public_id::text from contacts where email = 'old@fresh.test'",
                String.class);
        assertThat(get("/api/v1/contacts/" + old).body()).contains("\"freshness\":\"STALE\"",
                "\"validationCategory\":\"VALID\"");
    }

    @Test
    void theNightlyRecheckIsOffByDefaultAndOnlyTheSettingsPermissionChangesIt() throws Exception {
        String body = get("/api/v1/validation/recheck").body();
        assertThat(body).contains("\"enabled\":false", "\"dailyCap\":500", "\"freshMonths\":6", "\"queuedToday\":0");
        list("old@other.test");
        validatedMonthsAgo("old@other.test", 8, "VALID");
        assertThat(recheck.run().queued()).isZero();
        assertThat(jdbc.queryForObject("select count(*) from validation_jobs", Integer.class)).isZero();

        String viewer = member("VALIDATION:VIEW");
        assertThat(client.send("GET", "/api/v1/validation/recheck", viewer, null).statusCode()).isEqualTo(200);
        assertThat(client.send("PUT", "/api/v1/validation/recheck", viewer, "{\"enabled\":true}").statusCode())
                .isEqualTo(403);
        assertThat(client.send("PUT", "/api/v1/validation/recheck", owner, "{\"dailyCap\":0}").statusCode())
                .isEqualTo(400);
        assertThat(client.send("PUT", "/api/v1/validation/recheck", owner, "{\"dailyCap\":60000}").statusCode())
                .isEqualTo(400);
        HttpResponse<String> on = client.send("PUT", "/api/v1/validation/recheck", owner,
                "{\"enabled\":true,\"dailyCap\":25}");
        assertThat(on.statusCode()).as(on.body()).isEqualTo(200);
        assertThat(on.body()).contains("\"enabled\":true", "\"dailyCap\":25", "\"staleInLists\":1",
                "\"updatedBy\":\"" + OWNER + "\"");
        assertThat(jdbc.queryForObject("select details->>'enabled' from activity_log where action = "
                + "'VALIDATION_RECHECK_CHANGED'", String.class)).isEqualTo("false → true");
    }

    @Test
    void staleAddressesInReadyListsAreCheckedAgainAndFeedFreshnessAndDoNotEmail() throws Exception {
        SMTP.recipient("gone@other.test", "550 5.1.1 User unknown").recipient("still@other.test", "250 Ok");
        list("gone@other.test", "still@other.test", "recent@other.test", "never@other.test", "blocked@other.test");
        validatedMonthsAgo("gone@other.test", 9, "VALID");
        validatedMonthsAgo("still@other.test", 7, "VALID");
        validatedMonthsAgo("recent@other.test", 2, "VALID");
        validatedMonthsAgo("blocked@other.test", 10, "BOUNCE");
        jdbc.update("insert into suppressions (email, scope, reason, source, created_at, actor_label) values "
                + "('blocked@other.test', 'GLOBAL', 'HARD_BOUNCE', 'MANUAL', now(), 'test')");
        // A stale address in no list is left alone.
        jdbc.update("insert into contacts (email, domain) values ('alone@other.test', 'other.test')");
        validatedMonthsAgo("alone@other.test", 12, "VALID");
        client.send("PUT", "/api/v1/validation/recheck", owner, "{\"enabled\":true,\"dailyCap\":100}");

        RunResult r = recheck.run();
        assertThat(r.queued()).isEqualTo(2);
        assertThat(r.jobs()).hasSize(1);
        String id = r.jobs().getFirst().toString();
        assertThat(jdbc.queryForList("select email from validation_job_emails e join validation_jobs j on j.id = "
                + "e.job_id where j.public_id = ?::uuid order by seq", String.class, id))
                .as("oldest first").containsExactly("gone@other.test", "still@other.test");
        String done = eventually(() -> job(id), b -> b.contains("\"status\":\"COMPLETED\""));
        assertThat(done).contains("\"source\":\"RECHECK\"", "\"bounce\":1", "\"valid\":1");
        // The results become the contacts' latest validation, and the bounce is blocked for every brand.
        eventually(() -> jdbc.queryForObject("select count(*) from suppressions where email = 'gone@other.test' and "
                + "scope = 'GLOBAL' and source = 'VALIDATION'", Integer.class), n -> n == 1);
        eventually(() -> jdbc.queryForObject("select validation_category from contacts where email = "
                + "'gone@other.test'", String.class), "BOUNCE"::equals);
        assertThat(jdbc.queryForObject("select validated_at > ? from contacts where email = 'still@other.test'",
                Boolean.class, Timestamp.from(clock.instant().minus(Duration.ofDays(1))))).isTrue();
        assertThat(get("/api/v1/validation/recheck").body()).contains("\"queuedToday\":2", "\"lastQueued\":2",
                "\"staleInLists\":1");
        assertThat(jdbc.queryForObject("select count(*) from activity_log where action = 'VALIDATION_RECHECK_STARTED'",
                Integer.class)).isEqualTo(1);
        // Nothing stale is left that a check could change.
        assertThat(recheck.run().message()).isEqualTo("No stale address in a ready list.");
    }

    @Test
    void theDailyCapIsSharedByTheDaysRuns() throws Exception {
        SMTP.recipient("one@other.test", "250 Ok").recipient("two@other.test", "250 Ok");
        list("one@other.test", "two@other.test");
        validatedMonthsAgo("one@other.test", 9, "VALID");
        validatedMonthsAgo("two@other.test", 8, "VALID");
        client.send("PUT", "/api/v1/validation/recheck", owner, "{\"enabled\":true,\"dailyCap\":1}");
        RunResult first = recheck.run();
        assertThat(first.queued()).isEqualTo(1);
        eventually(() -> job(first.jobs().getFirst().toString()), b -> b.contains("\"status\":\"COMPLETED\""));
        RunResult second = recheck.run();
        assertThat(second.queued()).isZero();
        assertThat(second.message()).contains("cap of 1 addresses is reached");
    }
}
