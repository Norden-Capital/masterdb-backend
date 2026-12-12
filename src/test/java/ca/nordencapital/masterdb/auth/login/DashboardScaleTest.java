package ca.nordencapital.masterdb.auth.login;

import ca.nordencapital.masterdb.dashboard.DashboardOverviewService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The dashboard over a big made-up business (100,000 contacts in the suite; {@code -Ddashboard.scale=400000} for
 * a benchmark), counted right after the bulk insert (stale statistics), again after ANALYZE, and then from the
 * cache. Numbers are checked against plain queries. Made-up addresses only (*.test).
 */
class DashboardScaleTest extends ListFlowTestBase {

    static final int N = Integer.getInteger("dashboard.scale", 100_000);
    static final JsonMapper JSON = JsonMapper.builder().build();

    @Autowired
    DashboardOverviewService overview;

    @AfterEach
    void evict() {
        overview.evictAll();
        // Faster than the base class's row-by-row delete of hundreds of thousands of contacts (and their links).
        jdbc.execute("truncate contacts, suppressions, consent_records cascade");
    }

    JsonNode timed(String what, String path) throws Exception {
        long start = System.nanoTime();
        HttpResponse<String> res = get(path);
        long ms = (System.nanoTime() - start) / 1_000_000;
        System.out.printf("[dashboard %,d] %-36s %,8d ms%n", N, what, ms);
        assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
        return JSON.readTree(res.body());
    }

    @Test
    void theDashboardStaysFastOnHundredsOfThousandsOfContacts() throws Exception {
        String quick = id(post("/api/v1/brands", "{\"name\":\"Quick Loans\",\"consentRequired\":true}").body());
        String plain = id(post("/api/v1/brands", "{\"name\":\"Plain Loans\"}").body());
        long quickId = jdbc.queryForObject("select id from brands where public_id = ?::uuid", Long.class, quick);
        long plainId = jdbc.queryForObject("select id from brands where public_id = ?::uuid", Long.class, plain);
        String wording = id(post("/api/v1/consent/wordings", "{\"brandId\":\"" + quick + "\",\"title\":\"Form\","
                + "\"text\":\"Yes\"}").body());
        long wordingId = jdbc.queryForObject("select id from consent_wordings where public_id = ?::uuid", Long.class,
                wording);
        Timestamp now = Timestamp.from(clock.instant());

        long seedStart = System.nanoTime();
        jdbc.update("insert into contacts (email, domain, validated_at, validation_category, created_at, updated_at) "
                + "select 'p' || g || '@d' || (g % 500) || '.test', 'd' || (g % 500) || '.test', case when g % 10 = 0 "
                + "then null else ?::timestamptz - (g % 300) * interval '1 day' end, case when g % 10 = 0 then null "
                + "when g % 25 = 1 then 'BOUNCE' when g % 25 = 2 then 'CATCH_ALL' else 'VALID' end, ?, ? from "
                + "generate_series(1, ?) g", now, now, now, N);
        // Linked over the last 120 days; every third contact also to the second brand.
        jdbc.update("insert into contact_brands (contact_id, brand_id, workspace_id, source_type, source_label, "
                + "first_seen_at) select id, ?, " + LOANS + ", 'LIST_IMPORT', 'List ' || (id % 7), ?::timestamptz - "
                + "(id % 120) * interval '1 day' from contacts", quickId, now);
        jdbc.update("insert into contact_brands (contact_id, brand_id, workspace_id, source_type, source_label, "
                + "first_seen_at) select id, ?, " + LOANS + ", 'MANUAL', 'Added by hand', ? from contacts where id % 3 "
                + "= 0", plainId, now);
        jdbc.update("insert into suppressions (email, scope, reason, source, note, created_at) select email, 'GLOBAL', "
                + "'HARD_BOUNCE', 'VALIDATION', 'seed', ?::timestamptz - (id % 80) * interval '1 day' from contacts "
                + "where id % 20 = 3", now);
        jdbc.update("insert into suppressions (email, scope, workspace_id, brand_id, reason, source, note, created_at) "
                + "select email, 'BRAND', " + LOANS + ", ?, 'UNSUBSCRIBE', 'MANUAL', 'seed', ? from contacts where id "
                + "% 50 = 7", quickId, now);
        jdbc.update("insert into consent_records (contact_id, brand_id, workspace_id, wording_id, consent_type, source, "
                + "form, opted_in_at, recorded_at) select id, ?, " + LOANS + ", ?, 'EXPRESS', 'Website', 'apply', "
                + "?::timestamptz - interval '30 days', ? from contacts where id % 10 < 7", quickId, wordingId, now,
                now);
        System.out.printf("[dashboard %,d] %-36s %,8d ms%n", N, "seed", (System.nanoTime() - seedStart) / 1_000_000);

        JsonNode stale = timed("overview (stale statistics)", "/api/v1/dashboard/overview");
        long total = jdbc.queryForObject("select count(*) from contacts", Long.class);
        assertThat(stale.path("contacts").path("total").asLong()).isEqualTo(total);
        long withdrawn = jdbc.queryForObject("select count(*) from contacts where id % 10 < 7 and id % 50 = 7",
                Long.class);
        JsonNode q = stale.path("consent").get(0);
        assertThat(q.path("withdrawn").asLong()).isEqualTo(withdrawn);
        assertThat(q.path("valid").asLong()).isEqualTo(jdbc.queryForObject("select count(*) from contacts where id % 10 "
                + "< 7", Long.class) - withdrawn);
        assertThat(stale.path("health").path("never").asLong()).isEqualTo(jdbc.queryForObject("select count(*) from "
                + "contacts where validated_at is null", Long.class));
        assertThat(stale.path("doNotEmail").path("global").asLong()).isEqualTo(jdbc.queryForObject("select count(*) "
                + "from suppressions where scope = 'GLOBAL'", Long.class));
        assertThat(stale.path("trend").path("weeks").get(11).path("contacts").asLong()).isEqualTo(total);

        timed("overview (cached)", "/api/v1/dashboard/overview");
        jdbc.execute("analyze contacts, contact_brands, suppressions, consent_records");
        overview.evictAll();
        JsonNode analyzed = timed("overview (after ANALYZE)", "/api/v1/dashboard/overview");
        assertThat(analyzed.path("consent").toString()).isEqualTo(stale.path("consent").toString());
        clock.advance(Duration.ofSeconds(6));
        timed("overview (refresh=true)", "/api/v1/dashboard/overview?refresh=true");
        clock.advance(Duration.ofSeconds(1));
    }
}
