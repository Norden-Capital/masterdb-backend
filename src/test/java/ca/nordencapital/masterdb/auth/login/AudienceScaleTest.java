package ca.nordencapital.masterdb.auth.login;

import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.concurrent.Callable;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tags, segments and the Audience Builder over a big made-up workspace (100,000
 * contacts in the suite; {@code -Daudience.scale=400000} for a benchmark). The
 * rows are seeded in bulk and queried at once, before any ANALYZE, which is
 * when a planner working from stale statistics would pick a loop per contact;
 * then again after ANALYZE. Counts are checked against a plain, independent
 * query. Made-up addresses only (*.test).
 */
class AudienceScaleTest extends ListFlowTestBase {

    static final int N = Integer.getInteger("audience.scale", 100_000);

    <T> T timed(String what, Callable<T> step) throws Exception {
        long start = System.nanoTime();
        T out = step.call();
        System.out.printf("[scale %,d] %-44s %,8d ms%n", N, what, (System.nanoTime() - start) / 1_000_000);
        return out;
    }

    static long count(String body) {
        int i = body.indexOf("\"count\":") + 8;
        return Long.parseLong(body.substring(i, body.indexOf(',', i)).replace("}", ""));
    }

    static long eligible(String body) {
        int i = body.indexOf("\"eligible\":") + 11;
        int end = i;
        while (end < body.length() && Character.isDigit(body.charAt(end))) {
            end++;
        }
        return Long.parseLong(body.substring(i, end));
    }

    @Test
    void countsAndExportsStaySetBasedOnHundredsOfThousandsOfContacts() throws Exception {
        HttpResponse<String> b = post("/api/v1/brands", "{\"name\":\"Quick Loans\",\"consentRequired\":true}");
        String brand = id(b.body());
        long brandId = jdbc.queryForObject("select id from brands where public_id = ?::uuid", Long.class, brand);
        HttpResponse<String> w = post("/api/v1/consent/wordings", "{\"brandId\":\"" + brand + "\",\"title\":\"Form\","
                + "\"text\":\"Yes\"}");
        long wordingId = jdbc.queryForObject("select id from consent_wordings where public_id = ?::uuid", Long.class,
                id(w.body()));
        Timestamp now = Timestamp.from(clock.instant());

        timed("seed contacts, links, blocks, opt-ins", () -> {
            jdbc.update("insert into contacts (email, domain, validated_at, validation_category, created_at, "
                    + "updated_at) select 'p' || g || '@d' || (g % 500) || '.test', 'd' || (g % 500) || '.test', "
                    + "case when g % 10 = 0 then null else ?::timestamptz - (g % 300) * interval '1 day' end, case when "
                    + "g % 10 = 0 then null when g % 25 = 1 then 'BOUNCE' when g % 25 = 2 then 'CATCH_ALL' else 'VALID' "
                    + "end, ?, ? from generate_series(1, ?) g", now, now, now, N);
            jdbc.update("insert into contact_brands (contact_id, brand_id, workspace_id, source_type, source_label, "
                    + "first_seen_at) select id, ?, " + LOANS + ", 'LIST_IMPORT', 'Big list', ? from contacts", brandId,
                    now);
            jdbc.update("insert into suppressions (email, scope, reason, source, note, created_at) select email, "
                    + "'GLOBAL', 'HARD_BOUNCE', 'VALIDATION', 'seed', ? from contacts where id % 20 = 3", now);
            jdbc.update("insert into suppressions (email, scope, workspace_id, brand_id, reason, source, note, "
                    + "created_at) select email, 'BRAND', " + LOANS + ", ?, 'UNSUBSCRIBE', 'MANUAL', 'seed', ? from "
                    + "contacts where id % 50 = 7", brandId, now);
            jdbc.update("insert into consent_records (contact_id, brand_id, workspace_id, wording_id, consent_type, "
                    + "source, form, opted_in_at, recorded_at) select id, ?, " + LOANS + ", ?, 'EXPRESS', 'Website', "
                    + "'apply', ?::timestamptz - interval '30 days', ? from contacts where id % 10 < 7", brandId,
                    wordingId, now, now);
            return null;
        });

        // Bulk tagging from a filter (fresh contacts), one statement.
        HttpResponse<String> t = post("/api/v1/tags", "{\"name\":\"Fresh lead\"}");
        String tag = id(t.body());
        String tagged = timed("bulk tag by filter (FRESH)", () -> post("/api/v1/contacts/tags/bulk",
                "{\"tagId\":\"" + tag + "\",\"action\":\"ADD\",\"filter\":{\"freshness\":\"FRESH\"}}").body());
        long fresh = jdbc.queryForObject("select count(*) from contacts where validated_at >= ?::timestamptz - "
                + "interval '6 months'", Long.class, now);
        assertThat(tagged).contains("\"changed\":" + fresh);
        assertThat(jdbc.queryForObject("select count(*) from contact_events where type = 'TAGGED'", Long.class))
                .isEqualTo(fresh);

        // Segment preview: tag + valid consent + not blocked, against a plain oracle query.
        String def = "{\"tags\":[\"" + tag + "\"],\"consent\":\"VALID\",\"doNotEmail\":\"NOT_BLOCKED\"}";
        long oracle = jdbc.queryForObject("select count(*) from contacts c where exists (select 1 from contact_tags x "
                + "where x.contact_id = c.id) and c.id % 10 < 7 and c.id % 20 <> 3 and c.id % 50 <> 7", Long.class);
        String stalePreview = timed("segment preview (stale statistics)", () -> post("/api/v1/segments/preview",
                "{\"definition\":" + def + "}").body());
        assertThat(count(stalePreview)).isEqualTo(oracle);

        String everyone = id(post("/api/v1/segments", "{\"name\":\"Everyone\",\"definition\":{}}").body());
        String few = id(post("/api/v1/segments", "{\"name\":\"Five domains\",\"definition\":{\"domains\":[\"d1.test\","
                + "\"d2.test\",\"d3.test\",\"d4.test\",\"d5.test\"]}}").body());
        String audience = "{\"brandId\":\"" + brand + "\",\"include\":[\"" + everyone + "\"],\"exclude\":[\"" + few
                + "\"]}";
        // Eligible: not in the 5 domains, not blocked, not bounced, consent, validated in the last 6 months.
        long expected = jdbc.queryForObject("select count(*) from contacts c where c.domain not in ('d1.test', "
                + "'d2.test', 'd3.test', 'd4.test', 'd5.test') and c.id % 20 <> 3 and c.id % 50 <> 7 and "
                + "c.validation_category <> 'BOUNCE' and c.id % 10 < 7 and c.validated_at >= ?::timestamptz - "
                + "interval '6 months'", Long.class, now);
        String stale = timed("audience preview (stale statistics)", () -> post("/api/v1/audiences/preview", audience)
                .body());
        assertThat(eligible(stale)).isEqualTo(expected);

        jdbc.execute("analyze contacts, contact_brands, contact_tags, suppressions, consent_records, contact_events");
        String analyzed = timed("audience preview (after ANALYZE)", () -> post("/api/v1/audiences/preview", audience)
                .body());
        assertThat(eligible(analyzed)).isEqualTo(expected);
        assertThat(count(timed("segment preview (after ANALYZE)", () -> post("/api/v1/segments/preview",
                "{\"definition\":" + def + "}").body()))).isEqualTo(oracle);

        HttpResponse<String> made = timed("export (keep ids + counts)", () -> post("/api/v1/audiences/exports",
                audience));
        assertThat(made.statusCode()).as(made.body()).isEqualTo(201);
        String csv = timed("download CSV", () -> get("/api/v1/audiences/exports/" + id(made.body()) + "/download")
                .body());
        assertThat(csv.split("\r\n", -1).length - 2).isEqualTo((int) expected);
        System.out.printf("[scale %,d] eligible %,d of %,d matched%n", N, expected, N - 5 * (N / 500));
        clock.advance(Duration.ofSeconds(1));
    }
}
