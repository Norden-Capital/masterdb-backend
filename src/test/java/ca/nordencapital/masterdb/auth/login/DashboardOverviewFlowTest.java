package ca.nordencapital.masterdb.auth.login;

import ca.nordencapital.masterdb.dashboard.DashboardOverviewService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * GET /api/v1/dashboard/overview: the module cards of the current workspace. Every number is checked against a
 * plain query of the tables; cards are cut to the caller's permissions; the summary is cached. Made-up addresses.
 */
class DashboardOverviewFlowTest extends ListFlowTestBase {

    static final JsonMapper JSON = JsonMapper.builder().build();
    static final String TRAVEL = "(select id from workspaces where name = 'Travel')";

    @Autowired
    DashboardOverviewService overview;

    @BeforeEach
    @AfterEach
    void fresh() {
        overview.evictAll();
    }

    JsonNode cards(String token, boolean refresh) throws Exception {
        HttpResponse<String> res = client.send("GET", "/api/v1/dashboard/overview" + (refresh ? "?refresh=true" : ""),
                token, null);
        assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
        assertThat(res.body()).doesNotContainIgnoringCase("opens").doesNotContainIgnoringCase("revenue");
        return JSON.readTree(res.body());
    }

    long n(String sql, Object... args) {
        Long v = jdbc.queryForObject(sql, Long.class, args);
        return v == null ? 0 : v;
    }

    String brand(String name, boolean consentRequired) throws Exception {
        HttpResponse<String> res = post("/api/v1/brands", "{\"name\":\"" + name + "\",\"consentRequired\":"
                + consentRequired + "}");
        assertThat(res.statusCode()).as(res.body()).isEqualTo(201);
        return id(res.body());
    }

    void contact(String email, String brand) throws Exception {
        HttpResponse<String> res = post("/api/v1/contacts", "{\"email\":\"" + email + "\",\"brandId\":\"" + brand
                + "\"}");
        assertThat(res.statusCode()).as(res.body()).isIn(200, 201);
    }

    void optIn(String email, String wording) throws Exception {
        String contact = jdbc.queryForObject("select public_id::text from contacts where email = ?", String.class,
                email);
        HttpResponse<String> res = post("/api/v1/contacts/" + contact + "/consent", "{\"wordingId\":\"" + wording
                + "\",\"source\":\"Website\",\"ip\":\"203.0.113.7\"}");
        assertThat(res.statusCode()).as(res.body()).isEqualTo(201);
    }

    void block(String json) throws Exception {
        HttpResponse<String> res = post("/api/v1/do-not-email", json);
        assertThat(res.statusCode()).as(res.body()).isEqualTo(201);
    }

    /** A contacts import of this file (header "email") for the brand, checked: REVIEW (or FAILED). */
    String importFile(String name, String content, String brand) throws Exception {
        String id = uploadImport(owner, name + ".csv", content);
        mapImport(owner, id, "{\"hasHeader\":true,\"columns\":{\"EMAIL\":0},\"defaultBrandId\":\"" + brand + "\"}");
        return id;
    }

    @Test
    void theCardsMatchTheDatabase() throws Exception {
        String quick = brand("Quick Loans", true);
        String plain = brand("Plain Loans", false);
        HttpResponse<String> w = post("/api/v1/consent/wordings", "{\"brandId\":\"" + quick + "\",\"title\":\"Form\","
                + "\"text\":\"Yes, send me offers.\",\"consentType\":\"IMPLIED\",\"impliedMonths\":1}");
        assertThat(w.statusCode()).as(w.body()).isEqualTo(201);
        String wording = id(w.body());

        // Quick: a valid, an expired (implied, 1 month, then time passes), a withdrawn and a none.
        contact("old@dash.test", quick);
        optIn("old@dash.test", wording);
        clock.advance(Duration.ofDays(40));
        owner = fixture.signIn(OWNER, PASSWORD); // the session ended meanwhile
        contact("valid@dash.test", quick);
        optIn("valid@dash.test", wording);
        contact("gone@dash.test", quick);
        optIn("gone@dash.test", wording);
        clock.advance(Duration.ofMinutes(1));
        block("{\"email\":\"gone@dash.test\",\"scope\":\"BRAND\",\"brandId\":\"" + quick + "\",\"reason\":"
                + "\"UNSUBSCRIBE\",\"note\":\"asked\"}");
        contact("none@dash.test", quick);
        contact("p1@dash.test", plain);
        contact("p2@dash.test", plain);
        contact("valid@dash.test", plain); // in two brands: one contact of this business
        block("{\"email\":\"bounced@dash.test\",\"scope\":\"GLOBAL\",\"reason\":\"HARD_BOUNCE\",\"note\":\"x\"}");
        block("{\"email\":\"p2@dash.test\",\"scope\":\"WORKSPACE\",\"reason\":\"MANUAL\",\"note\":\"x\"}");

        // Freshness and last results, set by hand.
        Timestamp now = Timestamp.from(clock.instant());
        jdbc.update("update contacts set validated_at = ?::timestamptz - interval '10 days', validation_category = "
                + "'VALID' where email in ('valid@dash.test', 'p1@dash.test')", now);
        jdbc.update("update contacts set validated_at = ?::timestamptz - interval '300 days', validation_category = "
                + "'CATCH_ALL' where email = 'old@dash.test'", now);

        // An import with held rows (blocked + no consent), then the same file again (refused).
        String file = "email\nvalid@dash.test\nbounced@dash.test\nfresh1@dash.test\n";
        String held = importFile("Held list", file, quick);
        assertThat(list(held)).contains("\"status\":\"REVIEW\"");
        String again = importFile("Same file", file, plain);
        assertThat(list(again)).contains("\"status\":\"FAILED\"", "already imported");

        // A running job and a finished one; an export.
        jdbc.update("insert into validation_jobs (name, source, status, total, pending, valid, created_at, started_at, "
                + "updated_at, workspace_id) values ('Running job', 'PASTE', 'RUNNING', 10, 4, 6, ?, ?, ?, " + LOANS
                + "), ('Done job', 'PASTE', 'COMPLETED', 3, 0, 3, ?, ?, ?, " + LOANS + ")", now, now, now, now, now,
                now);
        long brandId = n("select id from brands where public_id = ?::uuid", quick);
        jdbc.update("insert into audience_exports (workspace_id, brand_id, include, exclude, rules, counts, eligible, "
                + "created_at, expires_at) values (" + LOANS + ", ?, '[]', '[]', '{}', '{}', 42, ?, ?::timestamptz + "
                + "interval '7 days')", brandId, now, now);

        JsonNode o = cards(owner, false);
        assertThat(o.path("workspaceName").asString()).isEqualTo("Loans");

        // Contacts.
        long total = n("select count(distinct contact_id) from contact_brands where workspace_id = " + LOANS);
        assertThat(total).isEqualTo(6);
        JsonNode c = o.path("contacts");
        assertThat(c.path("total").asLong()).isEqualTo(total);
        assertThat(c.path("newLast7Days").asLong()).isEqualTo(n("select count(*) from (select contact_id, "
                + "min(first_seen_at) f from contact_brands where workspace_id = " + LOANS + " group by contact_id) x "
                + "where f >= ?::timestamptz - interval '7 days'", now)).isEqualTo(5);
        assertThat(c.path("newLast30Days").asLong()).isEqualTo(5);
        assertThat(c.path("byBrand").toString()).contains("\"name\":\"Quick Loans\",\"archived\":false,\"contacts\":4",
                "\"name\":\"Plain Loans\",\"archived\":false,\"contacts\":3");
        assertThat(c.path("bySourceType").toString()).contains("{\"type\":\"MANUAL\",\"contacts\":6}");

        // Data health.
        JsonNode h = o.path("health");
        assertThat(h.path("fresh").asLong()).isEqualTo(2);
        assertThat(h.path("stale").asLong()).isEqualTo(1);
        assertThat(h.path("never").asLong()).isEqualTo(3);
        assertThat(h.path("categories").toString()).isEqualTo("{\"VALID\":2,\"CATCH_ALL\":1,\"BOUNCE\":0,"
                + "\"SOFT_BOUNCE\":0,\"REJECT\":0,\"NONE\":3}");

        // Do Not Email: 1 global; business = brand unsubscribe + business manual block.
        JsonNode d = o.path("doNotEmail");
        assertThat(d.path("global").asLong()).isEqualTo(n("select count(*) from suppressions where scope = 'GLOBAL' "
                + "and removed_at is null")).isEqualTo(1);
        assertThat(d.path("business").asLong()).isEqualTo(2);
        assertThat(d.path("unsubscribes").asLong()).isEqualTo(1);
        assertThat(d.path("addedLast7Days").asLong()).isEqualTo(3);
        assertThat(d.path("recent").get(0).path("email").asString()).isEqualTo("p2@dash.test");

        // Consent: Quick = 1 valid, 1 expired, 1 withdrawn, 1 none; Plain has no opt-ins.
        JsonNode q = o.path("consent").get(0);
        assertThat(q.path("name").asString()).isEqualTo("Quick Loans");
        assertThat(q.toString()).contains("\"consentRequired\":true,\"contacts\":4,\"valid\":1,\"expired\":1,"
                + "\"withdrawn\":1,\"none\":1");
        assertThat(o.path("consent").get(1).toString()).contains("\"contacts\":3,\"valid\":0,\"expired\":0,"
                + "\"withdrawn\":0,\"none\":3");

        // Imports: valid@ is consented now... it is VALID for Quick; bounced@ blocked; fresh1@ no consent.
        JsonNode i = o.path("imports");
        long heldRows = n("select count(*) from list_held_rows where status = 'HELD'");
        assertThat(heldRows).isEqualTo(2);
        assertThat(i.path("heldRows").asLong()).isEqualTo(heldRows);
        assertThat(i.path("listsInReview").asLong()).isEqualTo(1);
        assertThat(i.path("reviewLists").get(0).path("publicId").asString()).isEqualTo(held);
        assertThat(i.path("duplicatesRefused").asLong()).isEqualTo(1);
        assertThat(i.path("duplicatesRefused30Days").asLong()).isEqualTo(1);
        assertThat(i.path("recent").size()).isEqualTo(2);
        assertThat(i.path("canReview").asBoolean()).isTrue();

        // Validation and audiences.
        JsonNode v = o.path("validation");
        assertThat(v.path("running").size()).isEqualTo(1);
        assertThat(v.path("running").get(0).path("pending").asLong()).isEqualTo(4);
        assertThat(v.path("recent").get(0).path("name").asString()).isEqualTo("Done job");
        assertThat(v.path("recheck").path("enabled").asBoolean()).isFalse();
        JsonNode a = o.path("audiences");
        assertThat(a.path("exportsLast7Days").asLong()).isEqualTo(1);
        assertThat(a.path("eligibleLast7Days").asLong()).isEqualTo(42);
        assertThat(a.path("recent").get(0).path("brandName").asString()).isEqualTo("Quick Loans");

        // Trend: 12 weeks, the last point = today's totals.
        JsonNode t = o.path("trend").path("weeks");
        assertThat(t.size()).isEqualTo(12);
        assertThat(t.get(11).path("contacts").asLong()).isEqualTo(total);
        assertThat(t.get(11).path("blocks").asLong()).isEqualTo(3);
        assertThat(t.get(0).path("contacts").asLong()).isZero();

        // The Owner also sees every business: a Travel contact shared with Loans counts once.
        assertThat(o.path("allBusinesses").path("contacts").asLong()).isEqualTo(total);
    }

    @Test
    void theSummaryIsCachedUntilRefreshed() throws Exception {
        String quick = brand("Quick Loans", false);
        contact("a@dash.test", quick);
        assertThat(cards(owner, false).path("contacts").path("total").asLong()).isEqualTo(1);
        contact("b@dash.test", quick);
        assertThat(cards(owner, false).path("contacts").path("total").asLong()).as("cached").isEqualTo(1);
        assertThat(cards(owner, true).path("contacts").path("total").asLong()).as("refresh within 5 s: cached")
                .isEqualTo(1);
        clock.advance(Duration.ofSeconds(6));
        JsonNode o = cards(owner, true);
        assertThat(o.path("contacts").path("total").asLong()).isEqualTo(2);
        assertThat(o.path("cacheSeconds").asLong()).isEqualTo(120);
        contact("c@dash.test", quick);
        clock.advance(Duration.ofMinutes(3));
        owner = fixture.signIn(OWNER, PASSWORD);
        assertThat(cards(owner, false).path("contacts").path("total").asLong()).as("expired: the old copy at once")
                .isEqualTo(2);
        long total = 0;
        for (int i = 0; i < 200 && total != 3; i++) { // recounted in the background
            Thread.sleep(50);
            total = cards(owner, false).path("contacts").path("total").asLong();
        }
        assertThat(total).isEqualTo(3);
    }

    @Test
    void theOwnerSeesEveryBusinessCountedOnce() throws Exception {
        String quick = brand("Quick Loans", false);
        contact("a@dash.test", quick);
        contact("b@dash.test", quick);
        long a = n("select id from contacts where email = 'a@dash.test'");
        jdbc.update("insert into brands (workspace_id, name) values (" + TRAVEL + ", 'Trips')");
        jdbc.update("insert into contact_brands (contact_id, brand_id, workspace_id, source_type, source_label, "
                + "first_seen_at) values (?, (select id from brands where name = 'Trips'), " + TRAVEL + ", 'MANUAL', "
                + "'Added by hand', now())", a);
        JsonNode all = cards(owner, false).path("allBusinesses");
        assertThat(all.path("contacts").asLong()).isEqualTo(2);
        assertThat(all.path("workspaces").toString()).contains("\"name\":\"Loans\",\"contacts\":2",
                "\"name\":\"Travel\",\"contacts\":1", "\"name\":\"Web services\",\"contacts\":0");
    }

    @Test
    void onlyTheModulesTheAdminMaySeeAreSent() throws Exception {
        String quick = brand("Quick Loans", true);
        contact("a@dash.test", quick);
        block("{\"email\":\"x@dash.test\",\"scope\":\"GLOBAL\",\"reason\":\"HARD_BOUNCE\",\"note\":\"x\"}");

        String none = member("LISTS:VIEW");
        assertThat(client.send("GET", "/api/v1/dashboard/overview", none, null).statusCode()).isEqualTo(403);

        // Imports are Contacts → Import now: the card needs CONTACTS:IMPORT.
        String importer = member("DASHBOARD:VIEW", "CONTACTS:IMPORT");
        JsonNode im = cards(importer, false);
        assertThat(im.has("imports")).isTrue();
        assertThat(im.path("imports").path("canReview").asBoolean()).isTrue();

        String lists = member("DASHBOARD:VIEW", "LISTS:VIEW");
        JsonNode o = cards(lists, false);
        for (String hidden : new String[] {"contacts", "health", "doNotEmail", "consent", "imports", "validation",
                "audiences", "trend", "allBusinesses"}) {
            assertThat(o.has(hidden)).as(hidden).isFalse();
        }
        HttpResponse<String> raw = client.send("GET", "/api/v1/dashboard/overview", lists, null);
        assertThat(raw.body()).doesNotContain("x@dash.test", "a@dash.test");

        String dne = member("DASHBOARD:VIEW", "DO_NOT_EMAIL:VIEW");
        JsonNode d = cards(dne, false);
        assertThat(d.path("doNotEmail").path("global").asLong()).isEqualTo(1);
        assertThat(d.has("contacts")).isFalse();
        assertThat(d.has("imports")).isFalse();
        // The trend only carries the series the caller may see.
        JsonNode last = d.path("trend").path("weeks").get(11);
        assertThat(last.path("blocks").asLong()).isEqualTo(1);
        assertThat(last.has("contacts")).isFalse();
    }

    @Test
    void anAdminWithoutAWorkspaceIsAskedToChooseOne() throws Exception {
        String token = member("DASHBOARD:VIEW", "CONTACTS:VIEW");
        jdbc.update("delete from user_workspaces");
        HttpResponse<String> res = client.send("GET", "/api/v1/dashboard/overview", token, null);
        assertThat(res.statusCode()).isEqualTo(403);
        assertThat(res.body()).contains("WORKSPACE_REQUIRED");
    }

    String list(String id) throws Exception {
        return get("/api/v1/contacts/imports/" + id).body();
    }

    static Instant at(String iso) {
        return Instant.parse(iso);
    }
}
