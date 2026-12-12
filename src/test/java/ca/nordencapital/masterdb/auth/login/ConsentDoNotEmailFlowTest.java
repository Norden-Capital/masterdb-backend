package ca.nordencapital.masterdb.auth.login;

import ca.nordencapital.masterdb.contacts.ContactLinker;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.net.http.HttpResponse;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Modules 4–5: consent (versioned wordings per brand, opt-ins with proof) and
 * Do Not Email (global hard bounces and complaints, unsubscribes per brand or
 * business, manual blocks with a reason, global removal by the Owner only,
 * the validation feed, lists respecting blocks). Made-up addresses only (*.test).
 */
class ConsentDoNotEmailFlowTest extends ListFlowTestBase {

    @Autowired
    ContactLinker linker;

    // ---- helpers -------------------------------------------------------------------

    String ws(String name) {
        return jdbc.queryForObject("select public_id::text from workspaces where name = ?", String.class, name);
    }

    void switchTo(String token, String name) throws Exception {
        HttpResponse<String> res = client.send("POST", "/api/v1/workspaces/current", token,
                "{\"workspaceId\":\"" + ws(name) + "\"}");
        assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
    }

    String brand(String name) throws Exception {
        HttpResponse<String> res = post("/api/v1/brands", "{\"name\":\"" + name + "\"}");
        assertThat(res.statusCode()).as(res.body()).isEqualTo(201);
        return id(res.body());
    }

    String contact(String email, String brand) throws Exception {
        HttpResponse<String> res = post("/api/v1/contacts", "{\"email\":\"" + email + "\",\"brandId\":\"" + brand
                + "\"}");
        assertThat(res.statusCode()).as(res.body()).isIn(200, 201);
        return jdbc.queryForObject("select public_id::text from contacts where email = ?", String.class, email);
    }

    String wording(String brand, String extra) throws Exception {
        HttpResponse<String> res = post("/api/v1/consent/wordings", "{\"brandId\":\"" + brand + "\",\"title\":"
                + "\"Sign-up form\",\"text\":\"Yes, send me offers.\"" + extra + "}");
        assertThat(res.statusCode()).as(res.body()).isEqualTo(201);
        return id(res.body());
    }

    HttpResponse<String> optIn(String token, String contact, String body) throws Exception {
        return client.send("POST", "/api/v1/contacts/" + contact + "/consent", token, body);
    }

    HttpResponse<String> block(String token, String body) throws Exception {
        return client.send("POST", "/api/v1/do-not-email", token, body);
    }

    String importList(String name, String brand, String... emails) throws Exception {
        String id = upload(name, String.join("\n", emails) + "\n", ",\"brandId\":\"" + brand + "\"");
        assertThat(importAndWait(id, null)).contains("\"status\":\"READY\"");
        return id;
    }

    /** Imports a file whose blocked rows are held, releases them, commits; returns the READY list. */
    String importReleasingBlocks(String name, String brand, int blocked, String... emails) throws Exception {
        String id = upload(name, String.join("\n", emails) + "\n", ",\"brandId\":\"" + brand + "\"");
        assertThat(post("/api/v1/lists/" + id + "/import", null).statusCode()).isEqualTo(200);
        assertThat(waitFor(id, "\"status\":\"REVIEW\"", "\"status\":\"READY\"", "\"status\":\"FAILED\""))
                .contains("\"status\":\"REVIEW\"", "{\"reason\":\"BLOCKED\",\"held\":" + blocked + ",");
        assertThat(post("/api/v1/lists/" + id + "/held/release", "{\"reason\":\"BLOCKED\",\"note\":\"Keep them "
                + "listed\"}").body()).contains("\"rows\":" + blocked);
        assertThat(post("/api/v1/lists/" + id + "/commit", null).statusCode()).isEqualTo(200);
        assertThat(waitFor(id, "\"status\":\"READY\"", "\"status\":\"FAILED\"")).contains("\"status\":\"READY\"");
        return id;
    }

    // ---- consent ---------------------------------------------------------------------

    @Test
    void wordingsAreVersionedAndNeverEdited() throws Exception {
        String quick = brand("Quick Loans");
        String v1 = wording(quick, "");
        HttpResponse<String> second = post("/api/v1/consent/wordings", "{\"brandId\":\"" + quick + "\",\"title\":"
                + "\"Sign-up form\",\"text\":\"Yes, send me loan offers by email.\",\"consentType\":\"IMPLIED\"}");
        assertThat(second.statusCode()).as(second.body()).isEqualTo(201);
        assertThat(second.body()).contains("\"version\":2", "\"consentType\":\"IMPLIED\"", "\"impliedMonths\":24",
                "\"latest\":true");

        String list = get("/api/v1/consent/wordings").body();
        assertThat(list).containsSubsequence("\"version\":2", "\"version\":1");
        assertThat(list).contains("\"publicId\":\"" + v1 + "\"", "\"text\":\"Yes, send me offers.\"",
                "\"latest\":false");
        // The database itself refuses an edit or a delete.
        assertThatThrownBy(() -> jdbc.update("update consent_wordings set text = 'changed'"))
                .hasMessageContaining("never edited");
        assertThatThrownBy(() -> jdbc.update("delete from consent_wordings")).hasMessageContaining("never edited");

        assertThat(post("/api/v1/consent/wordings", "{\"brandId\":\"" + quick + "\",\"title\":\"x\"}").body())
                .contains("the exact words shown");
        assertThat(post("/api/v1/consent/wordings", "{\"brandId\":\"" + quick + "\",\"title\":\"x\",\"text\":\"y\","
                + "\"impliedMonths\":12}").statusCode()).isEqualTo(400);

        String viewer = member("CONSENT:VIEW");
        assertThat(client.send("GET", "/api/v1/consent/wordings", viewer, null).statusCode()).isEqualTo(200);
        assertThat(client.send("POST", "/api/v1/consent/wordings", viewer, "{\"brandId\":\"" + quick
                + "\",\"title\":\"x\",\"text\":\"y\"}").statusCode()).isEqualTo(403);
        assertThat(client.send("GET", "/api/v1/consent/wordings", member("CONTACTS:VIEW"), null).statusCode())
                .isEqualTo(403);
    }

    @Test
    void anOptInNeedsWordingSourceAndIpOrFormAndIsKeptForGood() throws Exception {
        String quick = brand("Quick Loans");
        String ann = contact("ann@consent.test", quick);
        String w = wording(quick, "");

        assertThat(optIn(owner, ann, "{\"source\":\"Website\",\"ip\":\"203.0.113.7\"}").body())
                .contains("wordingId", "is required");
        assertThat(optIn(owner, ann, "{\"wordingId\":\"" + w + "\",\"ip\":\"203.0.113.7\"}").body())
                .contains("\"source\"", "is required");
        assertThat(optIn(owner, ann, "{\"wordingId\":\"" + w + "\",\"source\":\"Website\"}").body())
                .contains("give the IP address or the form/page");
        assertThat(optIn(owner, ann, "{\"wordingId\":\"" + w + "\",\"source\":\"Website\",\"ip\":\"999.1.1.1\"}")
                .body()).contains("is not an IP address");
        assertThat(optIn(owner, ann, "{\"wordingId\":\"" + w + "\",\"source\":\"Website\",\"ip\":\"203.0.113.7\","
                + "\"optedInAt\":\"2027-01-01T00:00:00Z\"}").body()).contains("is in the future");

        HttpResponse<String> ok = optIn(owner, ann, "{\"wordingId\":\"" + w + "\",\"source\":\"Website\",\"ip\":"
                + "\"203.0.113.7\",\"form\":\"quickloans.test/apply\",\"optedInAt\":\"2026-11-01T10:00:00Z\"}");
        assertThat(ok.statusCode()).as(ok.body()).isEqualTo(201);
        assertThat(ok.body()).contains("\"wordingVersion\":1", "\"ip\":\"203.0.113.7\"",
                "\"optedInAt\":\"2026-11-01T10:00:00Z\"");

        String consent = get("/api/v1/contacts/" + ann + "/consent").body();
        assertThat(consent).contains("\"status\":\"VALID\"", "\"emailable\":true", "\"blocked\":false",
                "\"source\":\"Website\"");
        assertThat(get("/api/v1/contacts/" + ann + "/timeline").body()).contains("\"type\":\"CONSENT_GIVEN\"",
                "\"form\":\"quickloans.test/apply\"");
        assertThat(jdbc.queryForObject("select count(*) from activity_log where action = 'CONSENT_RECORDED'",
                Integer.class)).isEqualTo(1);
        assertThatThrownBy(() -> jdbc.update("update consent_records set source = 'changed'"))
                .hasMessageContaining("never edited");
        assertThatThrownBy(() -> jdbc.update("delete from consent_records")).hasMessageContaining("never deleted");

        // Recording needs CONSENT:CREATE; reading it on the contact needs only CONTACTS:VIEW.
        String viewer = member("CONTACTS:VIEW");
        assertThat(client.send("GET", "/api/v1/contacts/" + ann + "/consent", viewer, null).statusCode())
                .isEqualTo(200);
        assertThat(optIn(viewer, ann, "{\"wordingId\":\"" + w + "\",\"source\":\"x\",\"form\":\"y\"}").statusCode())
                .isEqualTo(403);
        assertThat(optIn(member("CONTACTS:VIEW", "CONSENT:CREATE"), ann, "{\"wordingId\":\"" + w + "\",\"source\":"
                + "\"Phone\",\"form\":\"Call script A\"}").statusCode()).isEqualTo(201);
    }

    @Test
    void impliedConsentExpiresAndUnsubscribeCancelsIt() throws Exception {
        String quick = brand("Quick Loans");
        String easy = brand("Easy Cash");
        String bo = contact("bo@consent.test", quick);
        contact("bo@consent.test", easy);
        String implied = wording(quick, ",\"consentType\":\"IMPLIED\",\"impliedMonths\":1");
        String express = wording(easy, "");

        optIn(owner, bo, "{\"wordingId\":\"" + implied + "\",\"source\":\"Customer\",\"form\":\"Loan file\","
                + "\"optedInAt\":\"2026-09-01T00:00:00Z\"}");
        optIn(owner, bo, "{\"wordingId\":\"" + express + "\",\"source\":\"Website\",\"ip\":\"198.51.100.4\"}");
        String consent = get("/api/v1/contacts/" + bo + "/consent").body();
        assertThat(consent).containsSubsequence("Easy Cash", "\"status\":\"VALID\"", "Quick Loans",
                "\"status\":\"EXPIRED\"");
        assertThat(consent).contains("\"expiresAt\":\"2026-10-01T00:00:00Z\"");

        // Unsubscribing from Easy Cash withdraws only that brand's consent.
        clock.advance(Duration.ofMinutes(1));
        HttpResponse<String> unsub = block(owner, "{\"email\":\"bo@consent.test\",\"scope\":\"BRAND\",\"brandId\":\""
                + easy + "\",\"reason\":\"UNSUBSCRIBE\",\"note\":\"Replied STOP\"}");
        assertThat(unsub.statusCode()).as(unsub.body()).isEqualTo(201);
        consent = get("/api/v1/contacts/" + bo + "/consent").body();
        assertThat(consent).containsSubsequence("Easy Cash", "\"status\":\"WITHDRAWN\"", "\"blocked\":true",
                "\"emailable\":false", "Quick Loans", "\"status\":\"EXPIRED\"", "\"blocked\":false");

        // A new opt-in after the unsubscribe is valid again, but the block still stops sending until removed.
        clock.advance(Duration.ofMinutes(1));
        optIn(owner, bo, "{\"wordingId\":\"" + express + "\",\"source\":\"Website\",\"ip\":\"198.51.100.4\"}");
        assertThat(get("/api/v1/contacts/" + bo + "/consent").body()).containsSubsequence("Easy Cash",
                "\"status\":\"VALID\"", "\"blocked\":true", "\"emailable\":false");
    }

    @Test
    void consentForOneBusinessDoesNotCoverAnother() throws Exception {
        String quick = brand("Quick Loans");
        String cy = contact("cy@both.test", quick);
        optIn(owner, cy, "{\"wordingId\":\"" + wording(quick, "") + "\",\"source\":\"Website\",\"form\":\"apply\"}");

        switchTo(owner, "Travel");
        String trips = brand("Trips");
        contact("cy@both.test", trips);
        String travel = get("/api/v1/contacts/" + cy + "/consent").body();
        assertThat(travel).contains("Trips", "\"status\":\"NONE\"", "\"emailable\":false", "\"history\":[]")
                .doesNotContain("Quick Loans");
        // Loans' wording can't be used in Travel.
        String loansWording = jdbc.queryForObject("select public_id::text from consent_wordings", String.class);
        assertThat(optIn(owner, cy, "{\"wordingId\":\"" + loansWording + "\",\"source\":\"x\",\"form\":\"y\"}")
                .body()).contains("is not a wording of this workspace");
        switchTo(owner, "Loans");
    }

    // ---- do not email ------------------------------------------------------------------

    @Test
    void aHardBounceBlocksEveryWorkspaceAndAnUnsubscribeOnlyItsBrand() throws Exception {
        String quick = brand("Quick Loans");
        String easy = brand("Easy Cash");
        String dee = contact("dee@dne.test", quick);
        contact("eli@dne.test", quick);

        assertThat(block(owner, "{\"email\":\"Dee@DNE.test\",\"scope\":\"GLOBAL\",\"reason\":\"HARD_BOUNCE\","
                + "\"note\":\"Bounced from our test send\"}").statusCode()).isEqualTo(201);
        HttpResponse<String> again = block(owner, "{\"email\":\"dee@dne.test\",\"scope\":\"GLOBAL\",\"reason\":"
                + "\"COMPLAINT\",\"note\":\"again\"}");
        assertThat(again.statusCode()).isEqualTo(200);
        assertThat(again.body()).contains("\"created\":false", "\"reason\":\"HARD_BOUNCE\"");
        assertThat(block(owner, "{\"email\":\"eli@dne.test\",\"scope\":\"BRAND\",\"brandId\":\"" + quick
                + "\",\"reason\":\"UNSUBSCRIBE\",\"note\":\"Clicked unsubscribe\"}").statusCode()).isEqualTo(201);
        // Not a contact yet: still blocked, so no import can bring it back.
        assertThat(block(owner, "{\"email\":\"fox@dne.test\",\"scope\":\"WORKSPACE\",\"reason\":\"MANUAL\","
                + "\"note\":\"Asked by phone\"}").statusCode()).isEqualTo(201);

        // Wrong combinations are refused; a reason is required.
        assertThat(block(owner, "{\"email\":\"x@dne.test\",\"scope\":\"GLOBAL\",\"reason\":\"UNSUBSCRIBE\","
                + "\"note\":\"n\"}").statusCode()).isEqualTo(400);
        assertThat(block(owner, "{\"email\":\"x@dne.test\",\"scope\":\"BRAND\",\"reason\":\"MANUAL\",\"note\":\"n\"}")
                .body()).contains("is required for a brand block");
        assertThat(block(owner, "{\"email\":\"x@dne.test\",\"scope\":\"WORKSPACE\",\"reason\":\"MANUAL\"}").body())
                .contains("give the reason");

        String page = get("/api/v1/do-not-email").body();
        assertThat(page).contains("\"totalItems\":3", "\"contactId\":\"" + dee + "\"");
        assertThat(get("/api/v1/do-not-email?scope=GLOBAL").body()).contains("\"totalItems\":1", "dee@dne.test");
        assertThat(get("/api/v1/do-not-email?brand=" + quick).body()).contains("\"totalItems\":1", "eli@dne.test");
        assertThat(get("/api/v1/do-not-email?q=fox").body()).contains("\"totalItems\":1");
        assertThat(get("/api/v1/do-not-email?status=OTHER").statusCode()).isEqualTo(400);

        // Contacts page: blocks on the rows, and the filter.
        assertThat(get("/api/v1/contacts?blocked=GLOBAL").body()).contains("\"totalItems\":1", "dee@dne.test",
                "\"scope\":\"GLOBAL\"");
        assertThat(get("/api/v1/contacts?blocked=BUSINESS").body()).contains("\"totalItems\":1", "eli@dne.test");
        assertThat(get("/api/v1/contacts?blocked=ANY").body()).contains("\"totalItems\":2");
        assertThat(get("/api/v1/contacts?blocked=NONE").body()).contains("\"totalItems\":0");
        assertThat(get("/api/v1/contacts?blocked=MAYBE").statusCode()).isEqualTo(400);
        assertThat(get("/api/v1/contacts/" + dee).body()).contains("\"blocks\":[{", "\"reason\":\"HARD_BOUNCE\"");
        assertThat(get("/api/v1/contacts/" + dee + "/timeline").body()).contains("\"type\":\"BLOCKED\"",
                "\"shared\":true");

        // Travel sees the global block, not Loans' unsubscribe or business block.
        switchTo(owner, "Travel");
        String trips = brand("Trips");
        contact("dee@dne.test", trips);
        contact("eli@dne.test", trips);
        assertThat(get("/api/v1/do-not-email").body()).contains("\"totalItems\":1", "dee@dne.test")
                .doesNotContain("eli@dne.test", "fox@dne.test");
        assertThat(get("/api/v1/contacts?blocked=ANY").body()).contains("\"totalItems\":1", "dee@dne.test");
        assertThat(get("/api/v1/contacts/" + dee + "/timeline").body()).contains("\"type\":\"BLOCKED\"");
        String eli = jdbc.queryForObject("select public_id::text from contacts where email = 'eli@dne.test'",
                String.class);
        assertThat(get("/api/v1/contacts/" + eli).body()).contains("\"blocks\":[]");
        assertThat(get("/api/v1/contacts/" + eli + "/timeline").body()).doesNotContain("BLOCKED");
        switchTo(owner, "Loans");
        assertThat(easy).isNotBlank();
    }

    @Test
    void removingNeedsAReasonAndTheGlobalOnesTheOwner() throws Exception {
        String quick = brand("Quick Loans");
        String gil = contact("gil@dne.test", quick);
        String global = id(block(owner, "{\"email\":\"gil@dne.test\",\"scope\":\"GLOBAL\",\"reason\":\"COMPLAINT\","
                + "\"note\":\"Spam complaint\"}").body());
        String unsub = id(block(owner, "{\"email\":\"gil@dne.test\",\"scope\":\"BRAND\",\"brandId\":\"" + quick
                + "\",\"reason\":\"UNSUBSCRIBE\",\"note\":\"Unsubscribed\"}").body());

        String none = member();
        assertThat(client.send("GET", "/api/v1/do-not-email", none, null).statusCode()).isEqualTo(403);
        String viewer = member("DO_NOT_EMAIL:VIEW");
        assertThat(client.send("GET", "/api/v1/do-not-email", viewer, null).statusCode()).isEqualTo(200);
        assertThat(block(viewer, "{\"email\":\"x@dne.test\",\"scope\":\"WORKSPACE\",\"reason\":\"MANUAL\","
                + "\"note\":\"n\"}").statusCode()).isEqualTo(403);
        assertThat(client.send("GET", "/api/v1/do-not-email/export", viewer, null).statusCode()).isEqualTo(403);
        assertThat(client.send("POST", "/api/v1/do-not-email/" + unsub + "/remove", viewer, "{\"note\":\"n\"}")
                .statusCode()).isEqualTo(403);

        String admin = member("DO_NOT_EMAIL:VIEW", "DO_NOT_EMAIL:CREATE", "DO_NOT_EMAIL:DELETE");
        assertThat(client.send("POST", "/api/v1/do-not-email/" + unsub + "/remove", admin, "{}").body())
                .contains("give the reason");
        HttpResponse<String> globalByAdmin = client.send("POST", "/api/v1/do-not-email/" + global + "/remove", admin,
                "{\"note\":\"Customer called\"}");
        assertThat(globalByAdmin.statusCode()).isEqualTo(403);
        assertThat(globalByAdmin.body()).contains("Only the Owner can remove a global block.");
        HttpResponse<String> removed = client.send("POST", "/api/v1/do-not-email/" + unsub + "/remove", admin,
                "{\"note\":\"Opted back in by phone\"}");
        assertThat(removed.statusCode()).as(removed.body()).isEqualTo(200);
        assertThat(removed.body()).contains("\"active\":false", "\"removedNote\":\"Opted back in by phone\"");
        assertThat(client.send("POST", "/api/v1/do-not-email/" + unsub + "/remove", admin, "{\"note\":\"x\"}")
                .statusCode()).isEqualTo(409);

        HttpResponse<String> byOwner = client.send("POST", "/api/v1/do-not-email/" + global + "/remove", owner,
                "{\"note\":\"Complaint withdrawn in writing\"}");
        assertThat(byOwner.statusCode()).as(byOwner.body()).isEqualTo(200);
        assertThat(get("/api/v1/do-not-email").body()).contains("\"totalItems\":0");
        assertThat(get("/api/v1/do-not-email?status=REMOVED").body()).contains("\"totalItems\":2");
        assertThat(get("/api/v1/contacts/" + gil + "/timeline").body()).contains("\"type\":\"UNBLOCKED\"",
                "Complaint withdrawn in writing");
        assertThat(jdbc.queryForObject("select count(*) from activity_log where action = 'DNE_UNBLOCKED'",
                Integer.class)).isEqualTo(2);
        // A new block after a removal is a new row.
        assertThat(block(owner, "{\"email\":\"gil@dne.test\",\"scope\":\"GLOBAL\",\"reason\":\"COMPLAINT\","
                + "\"note\":\"Complained again\"}").statusCode()).isEqualTo(201);

        // Export: CSV with the filters, logged.
        HttpResponse<String> csv = client.send("GET", "/api/v1/do-not-email/export?status=ALL", owner, null);
        assertThat(csv.statusCode()).isEqualTo(200);
        assertThat(csv.headers().firstValue("Content-Type").orElse("")).startsWith("text/csv");
        assertThat(csv.body()).contains("email,scope,brand,reason", "\"gil@dne.test\",\"BRAND\",\"Quick Loans\","
                + "\"UNSUBSCRIBE\"", "\"Complained again\"");
        assertThat(csv.body().split("\r\n")).hasSize(4);
        assertThat(jdbc.queryForObject("select details::text from activity_log where action = 'DNE_EXPORTED'",
                String.class)).contains("\"rows\": 3");
    }

    // ---- lists and validation -------------------------------------------------------------

    @Test
    void listsShowBlockedAddressesAndDoNotCountThemAsUsable() throws Exception {
        String quick = brand("Quick Loans");
        String easy = brand("Easy Cash");
        block(owner, "{\"email\":\"hal@list.test\",\"scope\":\"GLOBAL\",\"reason\":\"HARD_BOUNCE\",\"note\":\"b\"}");
        block(owner, "{\"email\":\"ivy@list.test\",\"scope\":\"BRAND\",\"brandId\":\"" + quick
                + "\",\"reason\":\"UNSUBSCRIBE\",\"note\":\"u\"}");
        block(owner, "{\"email\":\"jo@list.test\",\"scope\":\"BRAND\",\"brandId\":\"" + easy
                + "\",\"reason\":\"UNSUBSCRIBE\",\"note\":\"u\"}");

        // The blocked addresses are held by the import; released, they are imported (the contact stays, with its
        // block) but shown as blocked.
        String list = importReleasingBlocks("Leads", quick, 2, "hal@list.test", "Ivy@List.test", "jo@list.test",
                "kai@list.test");
        String detail = get("/api/v1/lists/" + list).body();
        assertThat(detail).contains("\"imported\":4", "\"blocked\":2", "\"usable\":2");
        String members = get("/api/v1/lists/" + list + "/emails").body();
        // As in the file (the domain lowercased by the import); a member without a block has no "blocked".
        assertThat(members).containsSubsequence("hal@list.test\",\"blocked\":\"HARD_BOUNCE\"",
                "Ivy@list.test\",\"blocked\":\"UNSUBSCRIBE\"", "jo@list.test\"}", "kai@list.test\"}");
        assertThat(get("/api/v1/lists/" + list + "/emails?q=hal").body()).contains("\"blocked\":\"HARD_BOUNCE\"");

        HttpResponse<String> all = client.send("GET", "/api/v1/lists/" + list + "/export", owner, null);
        assertThat(all.body()).contains("hal@list.test", "kai@list.test");
        HttpResponse<String> clean = client.send("GET", "/api/v1/lists/" + list + "/export?excludeBlocked=true",
                owner, null);
        assertThat(clean.statusCode()).isEqualTo(200);
        assertThat(clean.body()).contains("jo@list.test", "kai@list.test").doesNotContain("hal@list.test",
                "Ivy@list.test");

        // A list in the same business with another brand: only the global block applies there... and Easy's own.
        String other = importReleasingBlocks("Easy leads", easy, 2, "hal@list.test", "ivy@list.test",
                "jo@list.test");
        assertThat(get("/api/v1/lists/" + other).body()).contains("\"blocked\":2", "\"usable\":1");
    }

    @Test
    void aHardInvalidValidationResultBecomesAGlobalHardBounceBlock() throws Exception {
        String quick = brand("Quick Loans");
        String list = importList("Leads", quick, "lou@check.test", "mo@check.test", "ned@check.test");
        long job = jdbc.queryForObject("insert into validation_jobs (name, status, total, pending, valid, bounce, "
                + "soft_bounce, created_at, started_at, updated_at, workspace_id, list_id) values ('Leads check', "
                + "'COMPLETED', 3, 0, 1, 1, 1, now(), now(), now(), " + LOANS + ", (select id from lists where public_id = ?::uuid)) "
                + "returning id", Long.class, list);
        jdbc.update("insert into validation_job_emails (job_id, seq, email, category, checked_at, member_id) select ?, "
                + "m.seq, m.email, case m.email when 'lou@check.test' then 'BOUNCE' when 'mo@check.test' then 'VALID' "
                + "else 'SOFT_BOUNCE' end, now(), m.id from list_members m join lists l on l.id = m.list_id where "
                + "l.public_id = ?::uuid", job, list);
        linker.validated(job);
        // Ran again (a retried job): nothing added twice.
        linker.validated(job);

        assertThat(jdbc.queryForList("select email || ' ' || scope || ' ' || reason || ' ' || source from "
                + "suppressions", String.class)).containsExactly("lou@check.test GLOBAL HARD_BOUNCE VALIDATION");
        String lou = jdbc.queryForObject("select public_id::text from contacts where email = 'lou@check.test'",
                String.class);
        assertThat(get("/api/v1/contacts/" + lou + "/timeline").body()).contains("\"type\":\"BLOCKED\"",
                "\"source\":\"VALIDATION\"", "\"jobName\":\"Leads check\"");
        assertThat(get("/api/v1/lists/" + list).body()).contains("\"blocked\":1", "\"usable\":2");
        assertThat(jdbc.queryForObject("select details::text from activity_log where action = "
                + "'DNE_VALIDATION_BLOCKS'", String.class)).contains("\"blocked\": 1");
        assertThat(get("/api/v1/do-not-email?reason=HARD_BOUNCE").body()).contains("lou@check.test",
                "\"source\":\"VALIDATION\"", "\"createdBy\":\"MasterDB\"");
    }

    // ---- merge and erase ------------------------------------------------------------------

    @Test
    void mergeMovesConsentAndEraseRemovesConsentAndBlocks() throws Exception {
        String quick = brand("Quick Loans");
        String w = wording(quick, "");
        String keep = contact("pia@merge.test", quick);
        String dup = contact("p.i.a@merge.test", quick);
        optIn(owner, dup, "{\"wordingId\":\"" + w + "\",\"source\":\"Website\",\"form\":\"apply\"}");
        HttpResponse<String> merged = client.send("POST", "/api/v1/contacts/" + keep + "/merge", owner,
                "{\"contactId\":\"" + dup + "\"}");
        assertThat(merged.statusCode()).as(merged.body()).isEqualTo(200);
        assertThat(get("/api/v1/contacts/" + keep + "/consent").body()).contains("\"status\":\"VALID\"");

        block(owner, "{\"email\":\"pia@merge.test\",\"scope\":\"GLOBAL\",\"reason\":\"MANUAL\",\"note\":\"Asked\"}");
        HttpResponse<String> erased = client.send("POST", "/api/v1/contacts/" + keep + "/erase", owner,
                "{\"email\":\"pia@merge.test\"}");
        assertThat(erased.statusCode()).as(erased.body()).isEqualTo(204);
        assertThat(jdbc.queryForObject("select count(*) from consent_records", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from suppressions", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from activity_log where target_label like '%pia@%'",
                Integer.class)).isZero();
        // The wording stays (no personal data); the erased address can't be blocked (or stored) again.
        assertThat(jdbc.queryForObject("select count(*) from consent_wordings", Integer.class)).isEqualTo(1);
        assertThat(block(owner, "{\"email\":\"pia@merge.test\",\"scope\":\"GLOBAL\",\"reason\":\"MANUAL\","
                + "\"note\":\"x\"}").body()).contains("CONTACT_ERASED");
    }
}
