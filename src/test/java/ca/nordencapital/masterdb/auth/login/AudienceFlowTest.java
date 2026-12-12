package ca.nordencapital.masterdb.auth.login;

import ca.nordencapital.masterdb.audiences.AudienceService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Modules 8–11: tags (registered only, single and bulk tagging on the
 * timeline), segments (saved filters, live preview, versions), Sending Rules
 * (versioned, business + brand, EDIT permission) and the Audience Builder
 * (rules applied in order, counts per rule, CSV export kept for a while,
 * nothing sent). Made-up addresses only (*.test).
 */
class AudienceFlowTest extends ListFlowTestBase {

    @Autowired
    AudienceService audiences;

    // ---- helpers -------------------------------------------------------------------

    String brand(String name, boolean consentRequired) throws Exception {
        HttpResponse<String> res = post("/api/v1/brands", "{\"name\":\"" + name + "\",\"consentRequired\":"
                + consentRequired + "}");
        assertThat(res.statusCode()).as(res.body()).isEqualTo(201);
        return id(res.body());
    }

    String contact(String email, String brand) throws Exception {
        HttpResponse<String> res = post("/api/v1/contacts", "{\"email\":\"" + email + "\",\"brandId\":\"" + brand
                + "\"}");
        assertThat(res.statusCode()).as(res.body()).isIn(200, 201);
        return jdbc.queryForObject("select public_id::text from contacts where email = ?", String.class, email);
    }

    /** A contact with a validation result {@code daysAgo} days before now (null = never validated). */
    String validated(String email, String brand, String category, Integer daysAgo) throws Exception {
        String id = contact(email, brand);
        jdbc.update("update contacts set validation_category = ?, validated_at = ? where email = ?", category,
                daysAgo == null ? null : Timestamp.from(clock.instant().minus(Duration.ofDays(daysAgo))), email);
        return id;
    }

    String tag(String name) throws Exception {
        HttpResponse<String> res = post("/api/v1/tags", "{\"name\":\"" + name + "\"}");
        assertThat(res.statusCode()).as(res.body()).isEqualTo(201);
        return id(res.body());
    }

    String segment(String name, String definition) throws Exception {
        HttpResponse<String> res = post("/api/v1/segments", "{\"name\":\"" + name + "\",\"definition\":" + definition
                + "}");
        assertThat(res.statusCode()).as(res.body()).isEqualTo(201);
        return id(res.body());
    }

    String wording(String brand) throws Exception {
        HttpResponse<String> res = post("/api/v1/consent/wordings", "{\"brandId\":\"" + brand + "\",\"title\":"
                + "\"Sign-up\",\"text\":\"Yes, send me offers.\"}");
        assertThat(res.statusCode()).as(res.body()).isEqualTo(201);
        return id(res.body());
    }

    void optIn(String contact, String wording) throws Exception {
        HttpResponse<String> res = post("/api/v1/contacts/" + contact + "/consent", "{\"wordingId\":\"" + wording
                + "\",\"source\":\"Website\",\"form\":\"apply\"}");
        assertThat(res.statusCode()).as(res.body()).isEqualTo(201);
    }

    void block(String body) throws Exception {
        HttpResponse<String> res = post("/api/v1/do-not-email", body);
        assertThat(res.statusCode()).as(res.body()).isEqualTo(201);
    }

    HttpResponse<String> put(String token, String path, String body) throws Exception {
        return client.send("PUT", path, token, body);
    }

    String audienceBody(String brand, String include, String exclude) {
        return "{\"brandId\":\"" + brand + "\",\"include\":[\"" + include + "\"],\"exclude\":["
                + (exclude == null ? "" : "\"" + exclude + "\"") + "]}";
    }

    // ---- tags ------------------------------------------------------------------------

    @Test
    void tagsAreRegisteredAndTaggingShowsOnTheContactAndItsTimeline() throws Exception {
        String quick = brand("Quick Loans", false);
        String ann = contact("ann@tags.test", quick);
        String bo = contact("bo@tags.test", quick);
        contact("cy@other.test", quick);
        String vip = tag("VIP");
        assertThat(post("/api/v1/tags", "{\"name\":\" vip \"}").statusCode()).isEqualTo(409);
        assertThat(post("/api/v1/tags", "{\"name\":\"  \"}").statusCode()).isEqualTo(400);

        // Only registered tags can be used.
        HttpResponse<String> unknown = post("/api/v1/contacts/" + ann + "/tags", "{\"tagId\":\""
                + java.util.UUID.randomUUID() + "\"}");
        assertThat(unknown.statusCode()).isEqualTo(400);
        assertThat(unknown.body()).contains("is not a tag of this workspace");

        HttpResponse<String> tagged = post("/api/v1/contacts/" + ann + "/tags", "{\"tagId\":\"" + vip + "\"}");
        assertThat(tagged.statusCode()).as(tagged.body()).isEqualTo(200);
        assertThat(tagged.body()).contains("\"name\":\"VIP\"");
        // Twice is a no-op (one timeline entry).
        post("/api/v1/contacts/" + ann + "/tags", "{\"tagId\":\"" + vip + "\"}");
        assertThat(get("/api/v1/contacts/" + ann).body()).contains("\"tags\":[{\"publicId\":\"" + vip
                + "\",\"name\":\"VIP\"}]");
        String timeline = get("/api/v1/contacts/" + ann + "/timeline").body();
        assertThat(timeline).contains("\"type\":\"TAGGED\"", "\"tag\":\"VIP\"", "\"via\":\"SINGLE\"");
        assertThat(timeline.split("\"type\":\"TAGGED\"", -1)).hasSize(2);

        // Renaming keeps it on the contacts; the list counts them; the contacts page filters by it.
        assertThat(put(owner, "/api/v1/tags/" + vip, "{\"name\":\"Top clients\"}").body())
                .contains("\"name\":\"Top clients\"", "\"contacts\":1");
        assertThat(get("/api/v1/contacts?tag=" + vip).body()).contains("\"totalItems\":1", "ann@tags.test",
                "\"name\":\"Top clients\"");

        // Bulk: a selection, then every contact a filter shows (one statement, a timeline entry each).
        String hot = tag("Hot");
        HttpResponse<String> sel = post("/api/v1/contacts/tags/bulk", "{\"tagId\":\"" + hot + "\",\"action\":\"ADD\","
                + "\"contactIds\":[\"" + ann + "\",\"" + bo + "\"]}");
        assertThat(sel.statusCode()).as(sel.body()).isEqualTo(200);
        assertThat(sel.body()).contains("\"changed\":2");
        HttpResponse<String> byFilter = post("/api/v1/contacts/tags/bulk", "{\"tagId\":\"" + hot + "\",\"action\":"
                + "\"ADD\",\"filter\":{\"q\":\"\",\"brand\":\"" + quick + "\"}}");
        assertThat(byFilter.body()).contains("\"changed\":1");
        assertThat(post("/api/v1/contacts/tags/bulk", "{\"tagId\":\"" + hot + "\",\"action\":\"REMOVE\",\"filter\":"
                + "{\"domain\":\"tags.test\"}}").body()).contains("\"changed\":2");
        assertThat(get("/api/v1/contacts/" + bo + "/timeline").body()).containsSubsequence("\"type\":\"UNTAGGED\"",
                "\"type\":\"TAGGED\"").contains("\"via\":\"BULK\"");
        assertThat(post("/api/v1/contacts/tags/bulk", "{\"tagId\":\"" + hot + "\",\"action\":\"ADD\"}").statusCode())
                .isEqualTo(400);
        assertThat(jdbc.queryForList("select action from activity_log where action like 'CONTACTS_%TAGGED' order by "
                + "id", String.class)).containsExactly("CONTACTS_TAGGED", "CONTACTS_TAGGED", "CONTACTS_TAGGED",
                "CONTACTS_UNTAGGED");

        // A merge keeps the tags of both.
        post("/api/v1/contacts/" + bo + "/tags", "{\"tagId\":\"" + hot + "\"}");
        assertThat(post("/api/v1/contacts/" + ann + "/merge", "{\"contactId\":\"" + bo + "\"}").statusCode())
                .isEqualTo(200);
        assertThat(get("/api/v1/contacts/" + ann).body()).contains("\"name\":\"Hot\"", "\"name\":\"Top clients\"");

        // Deleting takes it off everyone.
        assertThat(client.send("DELETE", "/api/v1/tags/" + hot, owner, null).statusCode()).isEqualTo(204);
        assertThat(get("/api/v1/contacts/" + ann).body()).doesNotContain("\"name\":\"Hot\"");

        // Permissions: TAGS:VIEW sees, EDIT tags contacts, CREATE adds; tag names are open to the workspace.
        String viewer = member("TAGS:VIEW");
        assertThat(client.send("GET", "/api/v1/tags", viewer, null).statusCode()).isEqualTo(200);
        assertThat(client.send("POST", "/api/v1/tags", viewer, "{\"name\":\"x\"}").statusCode()).isEqualTo(403);
        assertThat(client.send("POST", "/api/v1/contacts/" + ann + "/tags", viewer, "{\"tagId\":\"" + vip + "\"}")
                .statusCode()).isEqualTo(403);
        assertThat(client.send("GET", "/api/v1/tags/options", member("CONTACTS:VIEW"), null).statusCode())
                .isEqualTo(200);
    }

    // ---- segments ----------------------------------------------------------------------

    @Test
    void segmentsFilterContactsPreviewLiveAndKeepEveryVersion() throws Exception {
        String quick = brand("Quick Loans", false);
        String easy = brand("Easy Cash", false);
        String ann = validated("ann@seg.test", quick, "VALID", 10);
        String bo = validated("bo@seg.test", quick, "CATCH_ALL", 300);
        validated("cy@seg.test", easy, null, null);
        String dee = validated("dee@other.test", easy, "VALID", 5);
        String vip = tag("VIP");
        post("/api/v1/contacts/" + ann + "/tags", "{\"tagId\":\"" + vip + "\"}");
        post("/api/v1/contacts/" + dee + "/tags", "{\"tagId\":\"" + vip + "\"}");
        String w = wording(quick);
        optIn(ann, w);
        block("{\"email\":\"bo@seg.test\",\"scope\":\"BRAND\",\"brandId\":\"" + quick + "\",\"reason\":\"MANUAL\","
                + "\"note\":\"Asked by phone\"}");
        String list = seedList("June", "dee@other.test", "cy@seg.test");

        assertThat(post("/api/v1/segments/preview", "{\"definition\":{}}").body()).contains("\"count\":4");
        assertThat(post("/api/v1/segments/preview", "{\"definition\":{\"brands\":[\"" + quick + "\"]}}").body())
                .contains("\"count\":2");
        assertThat(post("/api/v1/segments/preview", "{\"definition\":{\"tags\":[\"" + vip + "\"]}}").body())
                .contains("\"count\":2", "a***@seg.test", "d***@other.test");
        assertThat(post("/api/v1/segments/preview", "{\"definition\":{\"withoutTags\":[\"" + vip + "\"]}}").body())
                .contains("\"count\":2");
        assertThat(post("/api/v1/segments/preview", "{\"definition\":{\"lists\":[\"" + list + "\"]}}").body())
                .contains("\"count\":2");
        assertThat(post("/api/v1/segments/preview", "{\"definition\":{\"domains\":[\"@SEG.test\"]}}").body())
                .contains("\"count\":3");
        assertThat(post("/api/v1/segments/preview", "{\"definition\":{\"freshness\":[\"STALE\",\"NEVER\"]}}").body())
                .contains("\"count\":2");
        assertThat(post("/api/v1/segments/preview", "{\"definition\":{\"validation\":[\"VALID\"]}}").body())
                .contains("\"count\":2");
        assertThat(post("/api/v1/segments/preview", "{\"definition\":{\"validation\":[\"NONE\"]}}").body())
                .contains("\"count\":1");
        assertThat(post("/api/v1/segments/preview", "{\"definition\":{\"firstSource\":\"MANUAL\"}}").body())
                .contains("\"count\":4");
        assertThat(post("/api/v1/segments/preview", "{\"definition\":{\"brands\":[\"" + quick + "\"],\"consent\":"
                + "\"VALID\"}}").body()).contains("\"count\":1", "a***@seg.test");
        assertThat(post("/api/v1/segments/preview", "{\"definition\":{\"brands\":[\"" + quick + "\"],\"consent\":"
                + "\"NOT_VALID\"}}").body()).contains("\"count\":1", "b***@seg.test");
        assertThat(post("/api/v1/segments/preview", "{\"definition\":{\"doNotEmail\":\"BLOCKED\"}}").body())
                .contains("\"count\":1");
        // Easy Cash is not concerned by a Quick Loans brand block.
        assertThat(post("/api/v1/segments/preview", "{\"definition\":{\"brands\":[\"" + easy + "\"],\"doNotEmail\":"
                + "\"BLOCKED\"}}").body()).contains("\"count\":0");
        assertThat(post("/api/v1/segments/preview", "{\"definition\":{\"freshness\":[\"OLD\"]}}").statusCode())
                .isEqualTo(400);
        assertThat(post("/api/v1/segments/preview", "{\"definition\":{\"tags\":[\"" + java.util.UUID.randomUUID()
                + "\"]}}").statusCode()).isEqualTo(400);

        // Save, edit (a new version), the old version stays as it was.
        String seg = segment("VIP clients", "{\"tags\":[\"" + vip + "\"]}");
        assertThat(get("/api/v1/segments").body()).contains("\"name\":\"VIP clients\"", "\"version\":1",
                "\"matched\":2");
        assertThat(post("/api/v1/segments", "{\"name\":\"vip CLIENTS\",\"definition\":{}}").statusCode())
                .isEqualTo(409);
        clock.advance(Duration.ofMinutes(5));
        HttpResponse<String> edited = put(owner, "/api/v1/segments/" + seg, "{\"name\":\"VIP clients\",\"definition\":"
                + "{\"tags\":[\"" + vip + "\"],\"brands\":[\"" + quick + "\"]}}");
        assertThat(edited.statusCode()).as(edited.body()).isEqualTo(200);
        assertThat(edited.body()).contains("\"version\":2", "\"names\":{", "\"VIP\"", "\"Quick Loans\"")
                .containsSubsequence("\"versions\":[{\"version\":2", "\"matched\":1", "{\"version\":1", "\"matched\":2");
        assertThat(get("/api/v1/segments/" + seg + "/versions/1").body()).contains("\"current\":false",
                "\"brands\":[]", "\"tags\":[\"" + vip + "\"]");
        assertThat(get("/api/v1/segments/" + seg + "/count").body()).contains("\"count\":1");
        // Same filter again, only a new description: no new version.
        assertThat(put(owner, "/api/v1/segments/" + seg, "{\"name\":\"VIP clients\",\"description\":\"Best\","
                + "\"definition\":{\"brands\":[\"" + quick + "\"],\"tags\":[\"" + vip + "\"]}}").body())
                .contains("\"version\":2", "\"description\":\"Best\"");
        assertThatThrownBy(() -> jdbc.update("update segment_versions set matched = 0")).hasMessageContaining(
                "never edited");

        // A tag used by a segment can't be deleted.
        HttpResponse<String> inUse = client.send("DELETE", "/api/v1/tags/" + vip, owner, null);
        assertThat(inUse.statusCode()).isEqualTo(409);
        assertThat(inUse.body()).contains("\"code\":\"TAG_IN_USE\"", "VIP clients");

        assertThat(jdbc.queryForList("select action from activity_log where action like 'SEGMENT_%' order by id",
                String.class)).containsExactly("SEGMENT_CREATED", "SEGMENT_UPDATED", "SEGMENT_UPDATED");

        // Permissions.
        String viewer = member("SEGMENTS:VIEW");
        assertThat(client.send("POST", "/api/v1/segments/preview", viewer, "{\"definition\":{}}").statusCode())
                .isEqualTo(200);
        assertThat(client.send("POST", "/api/v1/segments", viewer, "{\"name\":\"x\",\"definition\":{}}").statusCode())
                .isEqualTo(403);
        assertThat(client.send("GET", "/api/v1/segments/options", member("AUDIENCES:VIEW"), null).statusCode())
                .isEqualTo(200);

        // Archived: gone from the lists, the tag is free again.
        assertThat(client.send("DELETE", "/api/v1/segments/" + seg, owner, null).statusCode()).isEqualTo(204);
        assertThat(get("/api/v1/segments").body()).isEqualTo("[]");
        assertThat(client.send("DELETE", "/api/v1/tags/" + vip, owner, null).statusCode()).isEqualTo(204);
    }

    // ---- sending rules -----------------------------------------------------------------

    @Test
    void sendingRulesAreVersionedPerBusinessAndBrandAndNeedTheirPermission() throws Exception {
        String quick = brand("Quick Loans", true);
        String easy = brand("Easy Cash", false);
        String overview = get("/api/v1/sending-rules").body();
        assertThat(overview).doesNotContain("\"business\":");
        assertThat(overview).contains("\"from\":\"DEFAULT\"", "\"requireFresh\":true",
                "\"freshMonths\":6", "\"consentRequired\":true", "Do Not Email");

        String viewer = member("SENDING_RULES:VIEW");
        assertThat(client.send("GET", "/api/v1/sending-rules", viewer, null).statusCode()).isEqualTo(200);
        assertThat(put(viewer, "/api/v1/sending-rules", "{\"requireFresh\":false}").statusCode()).isEqualTo(403);

        HttpResponse<String> business = put(owner, "/api/v1/sending-rules", "{\"freshMonths\":3,\"excludeCatchAll\":"
                + "true,\"maxEmailsPerWeek\":2,\"note\":\"Tighter for Q1\"}");
        assertThat(business.statusCode()).as(business.body()).isEqualTo(200);
        assertThat(business.body()).contains("\"business\":{", "\"version\":1", "\"freshMonths\":3",
                "\"maxEmailsPerWeek\":2", "\"from\":\"BUSINESS\"");
        HttpResponse<String> brandRule = put(owner, "/api/v1/sending-rules", "{\"brandId\":\"" + easy + "\","
                + "\"requireConsent\":true}");
        assertThat(brandRule.body()).containsSubsequence("Easy Cash", "\"from\":\"BRAND\"", "\"requireConsent\":true",
                "\"freshMonths\":3", "Quick Loans", "\"from\":\"BUSINESS\"");
        assertThat(put(owner, "/api/v1/sending-rules", "{\"freshMonths\":40}").statusCode()).isEqualTo(400);
        assertThat(put(owner, "/api/v1/sending-rules", "{\"inherit\":true}").statusCode()).isEqualTo(400);
        assertThat(put(owner, "/api/v1/sending-rules", "{\"brandId\":\"" + easy + "\",\"inherit\":true}").body())
                .doesNotContain("\"from\":\"BRAND\"");
        assertThat(get("/api/v1/sending-rules/history?brand=" + easy).body()).containsSubsequence("\"version\":2",
                "\"inherit\":true", "\"version\":1", "\"inherit\":false");
        assertThatThrownBy(() -> jdbc.update("update sending_rules set fresh_months = 1"))
                .hasMessageContaining("never edited");

        // The Owner can grant the change to an Admin.
        String editor = member("SENDING_RULES:EDIT");
        assertThat(put(editor, "/api/v1/sending-rules", "{\"requireFresh\":false}").statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForObject("select count(*) from activity_log where action = 'SENDING_RULES_CHANGED'",
                Integer.class)).isEqualTo(4);
        assertThat(jdbc.queryForObject("select details::text from activity_log where action = 'SENDING_RULES_CHANGED' "
                + "order by id limit 1", String.class)).contains("fresh 6 months", "fresh 3 months", "Tighter for Q1");
    }

    // ---- audience builder --------------------------------------------------------------

    @Test
    void theAudienceAppliesEveryRuleInOrderAndExportsOnlyTheEligible() throws Exception {
        String quick = brand("Quick Loans", true);
        String easy = brand("Easy Cash", false);
        String w = wording(quick);
        String ok = validated("ok@aud.test", quick, "VALID", 10);
        String vipOne = validated("vip@aud.test", quick, "VALID", 10);
        String catchAll = validated("catch@aud.test", quick, "CATCH_ALL", 20);
        String blocked = validated("blocked@aud.test", quick, "VALID", 10);
        String unsub = validated("unsub@aud.test", quick, "VALID", 10);
        String bounce = validated("bounce@aud.test", quick, "BOUNCE", 10);
        validated("noconsent@aud.test", quick, "VALID", 10);
        String stale = validated("stale@aud.test", quick, "VALID", 250);
        String never = validated("never@aud.test", quick, null, null);
        validated("elsewhere@aud.test", easy, "VALID", 10);
        for (String c : new String[] {ok, vipOne, catchAll, blocked, unsub, bounce, stale, never}) {
            optIn(c, w);
        }
        clock.advance(Duration.ofMinutes(1));
        block("{\"email\":\"blocked@aud.test\",\"scope\":\"GLOBAL\",\"reason\":\"COMPLAINT\",\"note\":\"Feed\"}");
        block("{\"email\":\"unsub@aud.test\",\"scope\":\"BRAND\",\"brandId\":\"" + quick + "\",\"reason\":"
                + "\"UNSUBSCRIBE\",\"note\":\"Link\"}");
        String vip = tag("VIP");
        post("/api/v1/contacts/" + vipOne + "/tags", "{\"tagId\":\"" + vip + "\"}");
        String everyone = segment("Everyone", "{}");
        String vips = segment("VIPs", "{\"tags\":[\"" + vip + "\"]}");

        HttpResponse<String> preview = post("/api/v1/audiences/preview", audienceBody(quick, everyone, vips));
        assertThat(preview.statusCode()).as(preview.body()).isEqualTo(200);
        assertThat(preview.body()).contains("\"matched\":8", "\"eligible\":2", "\"brandConsentRequired\":true")
                .containsSubsequence("\"rule\":\"ERASED\"", "\"removed\":0", "\"remaining\":8",
                        "\"rule\":\"BLOCKED\"", "\"removed\":2", "\"remaining\":6",
                        "\"rule\":\"INVALID\"", "\"removed\":1", "\"remaining\":5",
                        "\"rule\":\"NO_CONSENT\"", "\"applied\":true", "\"removed\":1", "\"remaining\":4",
                        "\"rule\":\"NOT_FRESH\"", "\"removed\":2", "\"remaining\":2",
                        "\"rule\":\"UNKNOWN\"", "\"removed\":0",
                        "\"rule\":\"CATCH_ALL\"", "\"applied\":false", "\"removed\":0", "\"remaining\":2");

        // Rules tightened for the brand: catch-all out too.
        put(owner, "/api/v1/sending-rules", "{\"brandId\":\"" + quick + "\",\"excludeCatchAll\":true}");
        assertThat(post("/api/v1/audiences/preview", audienceBody(quick, everyone, vips)).body())
                .contains("\"eligible\":1", "\"from\":\"BRAND\"")
                .containsSubsequence("\"rule\":\"CATCH_ALL\"", "\"applied\":true", "\"removed\":1");

        assertThat(post("/api/v1/audiences/preview", "{\"brandId\":\"" + quick + "\",\"include\":[]}").statusCode())
                .isEqualTo(400);
        assertThat(post("/api/v1/audiences/preview", audienceBody(quick, everyone, everyone)).statusCode())
                .isEqualTo(400);

        // Viewers preview; only EXPORT exports.
        String viewer = member("AUDIENCES:VIEW");
        assertThat(client.send("POST", "/api/v1/audiences/preview", viewer, audienceBody(quick, everyone, vips))
                .body()).contains("\"eligible\":1");
        assertThat(client.send("POST", "/api/v1/audiences/exports", viewer, audienceBody(quick, everyone, vips))
                .statusCode()).isEqualTo(403);

        HttpResponse<String> made = post("/api/v1/audiences/exports", audienceBody(quick, everyone, vips));
        assertThat(made.statusCode()).as(made.body()).isEqualTo(201);
        assertThat(made.body()).contains("\"eligible\":1", "\"available\":true", "\"name\":\"Everyone\"",
                "\"version\":1", "\"name\":\"VIPs\"");
        String export = id(made.body());
        HttpResponse<String> csv = get("/api/v1/audiences/exports/" + export + "/download");
        assertThat(csv.statusCode()).isEqualTo(200);
        assertThat(csv.body()).isEqualTo("﻿email,first_name,last_name\r\n\"ok@aud.test\",\"\",\"\"\r\n");
        assertThat(get("/api/v1/audiences/exports").body()).contains("\"downloads\":1", "\"matched\":8");

        // Logged with counts and segment versions, never an address.
        String logged = jdbc.queryForObject("select details::text from activity_log where action = "
                + "'AUDIENCE_EXPORTED'", String.class);
        assertThat(logged).contains("\"eligible\": 1", "\"VIPs\"", "\"version\": 1", "\"BLOCKED\": 2")
                .doesNotContain("@");
        assertThat(jdbc.queryForObject("select count(*) from activity_log where action = 'AUDIENCE_DOWNLOADED'",
                Integer.class)).isEqualTo(1);

        // A block added after the export is respected by a later download.
        block("{\"email\":\"ok@aud.test\",\"scope\":\"WORKSPACE\",\"reason\":\"MANUAL\",\"note\":\"Asked\"}");
        assertThat(get("/api/v1/audiences/exports/" + export + "/download").body())
                .isEqualTo("﻿email,first_name,last_name\r\n");

        // Erasing a contact removes it from kept exports.
        assertThat(post("/api/v1/contacts/" + ok + "/erase", "{\"email\":\"ok@aud.test\"}").statusCode())
                .isEqualTo(204);
        assertThat(jdbc.queryForObject("select count(*) from audience_export_members", Integer.class)).isZero();

        // After the download time the rows are purged: 410, the record and its counts stay.
        // (The download time is moved instead of the clock: an 8-day jump would end the test sign-in.)
        assertThat(jdbc.queryForObject("select expires_at - created_at from audience_exports", String.class))
                .isEqualTo("7 days");
        assertThat(audiences.purgeExpired()).isZero();
        jdbc.update("update audience_exports set expires_at = ?", Timestamp.from(clock.instant().minusSeconds(1)));
        assertThat(audiences.purgeExpired()).isEqualTo(1);
        HttpResponse<String> gone = get("/api/v1/audiences/exports/" + export + "/download");
        assertThat(gone.statusCode()).isEqualTo(410);
        assertThat(gone.body()).contains("\"code\":\"EXPORT_EXPIRED\"");
        assertThat(get("/api/v1/audiences/exports/" + export).body()).contains("\"available\":false",
                "\"eligible\":1");
    }

    @Test
    void aBrandWithoutConsentRequiredSkipsTheConsentRuleUnlessTheRulesAskForIt() throws Exception {
        String easy = brand("Easy Cash", false);
        validated("a@free.test", easy, "VALID", 3);
        validated("b@free.test", easy, "CATCH_ALL", 3);
        String all = segment("All", "{}");
        assertThat(post("/api/v1/audiences/preview", audienceBody(easy, all, null)).body())
                .contains("\"eligible\":2").containsSubsequence("\"rule\":\"NO_CONSENT\"", "\"applied\":false");
        put(owner, "/api/v1/sending-rules", "{\"requireConsent\":true}");
        assertThat(post("/api/v1/audiences/preview", audienceBody(easy, all, null)).body())
                .contains("\"eligible\":0").containsSubsequence("\"rule\":\"NO_CONSENT\"", "\"applied\":true",
                        "\"removed\":2");
        // Fresh off and unknown in: a never-validated address is allowed (blocks still apply).
        put(owner, "/api/v1/sending-rules", "{\"requireConsent\":false,\"requireFresh\":false,\"excludeUnknown\":"
                + "false}");
        validated("c@free.test", easy, null, null);
        assertThat(post("/api/v1/audiences/preview", audienceBody(easy, all, null)).body()).contains("\"eligible\":3");
    }
}
