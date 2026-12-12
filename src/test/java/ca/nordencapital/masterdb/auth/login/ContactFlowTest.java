package ca.nordencapital.masterdb.auth.login;

import ca.nordencapital.masterdb.contacts.ContactLinker;
import ca.nordencapital.masterdb.contacts.ErasedEmails;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.net.http.HttpResponse;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Module 3, contacts: one shared record per address, linked to brands per
 * workspace; list imports create and link them; first source never
 * overwritten; timeline; add by hand, edit, merge, erase (Owner). Made-up
 * addresses only (*.test).
 */
class ContactFlowTest extends ListFlowTestBase {

    @Autowired
    ContactLinker linker;

    @AfterEach
    void resetWorkspaces() {
        cleanLists();
        jdbc.update("delete from validation_checks");
    }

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

    /** Imports a one-column file "name.csv" as contacts of this brand (Contacts → Import); returns the import id. */
    String importList(String name, String brand, String... emails) throws Exception {
        return importContacts(name + ".csv", brand, emails);
    }

    /** Uploads a one-column list to check (bounce check only); returns the list id. */
    String checkList(String name, String... emails) throws Exception {
        String id = upload(name, String.join("\n", emails) + "\n", "");
        assertThat(importAndWait(id, null)).contains("\"status\":\"READY\"");
        return id;
    }

    String contactId(String email) {
        return jdbc.queryForObject("select public_id::text from contacts where email = ?", String.class, email);
    }

    HttpResponse<String> addContact(String token, String body) throws Exception {
        return client.send("POST", "/api/v1/contacts", token, body);
    }

    // ---- import hook, sharing, first source -------------------------------------------

    @Test
    void anImportCreatesContactsAndLinksThemToItsBrand() throws Exception {
        String quick = brand("Quick Loans");
        String imp = uploadImport(owner, "June leads.csv", "Ann@Leads.test\nbob@leads.test\nann@leads.test\n");
        assertThat(mapImport(owner, imp, "{\"hasHeader\":false,\"columns\":{\"EMAIL\":0},\"defaultBrandId\":\""
                + quick + "\"}")).contains("\"status\":\"REVIEW\"", "\"ready\":2,\"readyNew\":2,\"readyUpdates\":0",
                "\"duplicates\":1");
        // Nothing is saved before "Import".
        assertThat(jdbc.queryForObject("select count(*) from contacts", Integer.class)).isZero();
        assertThat(commitImport(owner, imp)).contains("\"result\":{\"created\":2,\"updated\":0,\"consents\":0");

        HttpResponse<String> page = get("/api/v1/contacts");
        assertThat(page.statusCode()).as(page.body()).isEqualTo(200);
        assertThat(page.body()).contains("\"totalItems\":2", "ann@leads.test", "bob@leads.test",
                "\"brands\":[{\"publicId\":\"" + quick + "\",\"name\":\"Quick Loans\"}]");

        String ann = contactId("ann@leads.test");
        HttpResponse<String> detail = get("/api/v1/contacts/" + ann);
        assertThat(detail.body()).contains("\"sourceType\":\"CONTACT_IMPORT\"", "\"sourceLabel\":\"June leads.csv\"",
                "\"sourceList\":\"" + imp + "\"");
        // Newest first; same instant → the order they were written, latest first.
        assertThat(get("/api/v1/contacts/" + ann + "/timeline").body()).containsSubsequence(
                "\"type\":\"BRAND_LINKED\"", "\"type\":\"CREATED\"").contains("\"via\":\"CONTACT_IMPORT\"",
                "\"importName\":\"June leads.csv\"");

        // A later file with the same address: same contact, first source untouched; the new one is created.
        clock.advance(Duration.ofHours(2));
        String second = uploadImport(owner, "July leads.csv", "ann@leads.test\ncat@leads.test\n");
        assertThat(mapImport(owner, second, "{\"hasHeader\":false,\"columns\":{\"EMAIL\":0},\"defaultBrandId\":\""
                + quick + "\"}")).contains("\"readyNew\":1,\"readyUpdates\":1");
        assertThat(commitImport(owner, second)).contains("\"created\":1");
        assertThat(jdbc.queryForObject("select count(*) from contacts where email = 'ann@leads.test'", Integer.class))
                .isEqualTo(1);
        assertThat(get("/api/v1/contacts/" + ann).body()).contains("\"sourceLabel\":\"June leads.csv\"")
                .doesNotContain("\"sourceLabel\":\"July leads.csv\"");
        String timeline = get("/api/v1/contacts/" + ann + "/timeline").body();
        assertThat(timeline.split("\"type\":\"BRAND_LINKED\"", -1)).hasSize(2);
        assertThat(timeline.split("\"type\":\"CREATED\"", -1)).hasSize(2);
        assertThat(get("/api/v1/contacts/imports").body()).contains("\"totalItems\":2");
    }

    @Test
    void aListToCheckAddsNoContactsAndItsRowsJoinTheirContactLater() throws Exception {
        String list = checkList("No contacts", "dan@leads.test", "Eve@Leads.test");
        assertThat(jdbc.queryForObject("select count(*) from contacts", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from contact_events", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from list_members where contact_id is null", Integer.class))
                .isEqualTo(2);
        assertThat(get("/api/v1/lists/" + list).body()).doesNotContain("\"brand\"", "\"review\"");

        // Added by hand, or imported: the list's row now points to the contact.
        String easy = brand("Easy Cash");
        assertThat(addContact(owner, "{\"email\":\"dan@leads.test\",\"brandId\":\"" + easy + "\"}").statusCode())
                .isEqualTo(201);
        importList("Eve", easy, "eve@leads.test");
        assertThat(jdbc.queryForObject("select count(*) from list_members where contact_id is null", Integer.class))
                .isZero();
        assertThat(get("/api/v1/contacts/" + contactId("eve@leads.test")).body()).contains("\"lists\":[{"
                + "\"publicId\":\"" + list + "\",\"name\":\"No contacts\",\"rows\":1}]");
    }

    @Test
    void onePersonInTwoBusinessesIsOneContactWithTwoBrandsAndEachSeesOnlyItsOwn() throws Exception {
        String loans = brand("Quick Loans");
        HttpResponse<String> made = addContact(owner, "{\"email\":\" Fay@Both.test \",\"brandId\":\"" + loans
                + "\",\"firstName\":\"Fay\"}");
        assertThat(made.statusCode()).as(made.body()).isEqualTo(201);
        assertThat(made.body()).contains("\"created\":true", "\"email\":\"fay@both.test\"", "\"firstName\":\"Fay\"",
                "\"sourceType\":\"MANUAL\"", "\"sourceLabel\":\"Added by hand\"");
        String fay = contactId("fay@both.test");

        switchTo(owner, "Travel");
        assertThat(get("/api/v1/contacts/" + fay).statusCode()).isEqualTo(404);
        assertThat(get("/api/v1/contacts").body()).contains("\"totalItems\":0");
        String trips = brand("Trips");
        HttpResponse<String> again = addContact(owner, "{\"email\":\"fay@both.test\",\"brandId\":\"" + trips
                + "\",\"firstName\":\"Someone else\",\"lastName\":\"Smith\"}");
        assertThat(again.statusCode()).as(again.body()).isEqualTo(200);
        // Empty fields filled, nothing overwritten.
        assertThat(again.body()).contains("\"created\":false", "\"firstName\":\"Fay\"", "\"lastName\":\"Smith\"");
        assertThat(jdbc.queryForObject("select count(*) from contacts", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from contact_brands", Integer.class)).isEqualTo(2);
        // Travel sees its brand only, and not Loans' brand entry on the timeline.
        assertThat(get("/api/v1/contacts").body()).contains("Trips").doesNotContain("Quick Loans");
        String travelTimeline = get("/api/v1/contacts/" + fay + "/timeline").body();
        assertThat(travelTimeline).contains("Trips", "\"type\":\"CREATED\"", "\"shared\":true")
                .doesNotContain("Quick Loans");

        switchTo(owner, "Loans");
        assertThat(get("/api/v1/contacts/" + fay).body()).contains("Quick Loans").doesNotContain("Trips");
        // A brand of another workspace can't be used here.
        assertThat(addContact(owner, "{\"email\":\"gus@both.test\",\"brandId\":\"" + trips + "\"}").body())
                .contains("VALIDATION_FAILED", "is not a brand of this workspace");
        assertThat(addContact(owner, "{\"email\":\"not-an-address\",\"brandId\":\"" + loans + "\"}").body())
                .contains("is not an email address");
    }

    // ---- search, edit, permissions ---------------------------------------------------

    @Test
    void searchFiltersAndEditing() throws Exception {
        String quick = brand("Quick Loans");
        String easy = brand("Easy Cash");
        importList("Leads", quick, "hal@one.test", "ivy@two.test");
        addContact(owner, "{\"email\":\"jo@two.test\",\"brandId\":\"" + easy + "\",\"firstName\":\"Joanna\","
                + "\"lastName\":\"Park\"}");

        assertThat(get("/api/v1/contacts?q=joanna").body()).contains("\"totalItems\":1", "jo@two.test");
        assertThat(get("/api/v1/contacts?q=two.test").body()).contains("\"totalItems\":2");
        assertThat(get("/api/v1/contacts?brand=" + quick).body()).contains("\"totalItems\":2")
                .doesNotContain("jo@two.test");
        assertThat(get("/api/v1/contacts?source=MANUAL").body()).contains("\"totalItems\":1", "jo@two.test");
        assertThat(get("/api/v1/contacts?domain=one.test").body()).contains("\"totalItems\":1", "hal@one.test");
        assertThat(get("/api/v1/contacts?sort=email,desc").body()).containsSubsequence("jo@two.test", "ivy@two.test",
                "hal@one.test");
        assertThat(get("/api/v1/contacts?source=OTHER").statusCode()).isEqualTo(400);
        assertThat(get("/api/v1/contacts?sort=phone").statusCode()).isEqualTo(400);

        String hal = contactId("hal@one.test");
        HttpResponse<String> edited = client.send("PUT", "/api/v1/contacts/" + hal, owner,
                "{\"firstName\":\" Hal \",\"lastName\":\"Jordan\",\"phone\":\"555-0100\"}");
        assertThat(edited.statusCode()).as(edited.body()).isEqualTo(200);
        assertThat(edited.body()).contains("\"firstName\":\"Hal\"", "\"phone\":\"555-0100\"");
        assertThat(get("/api/v1/contacts/" + hal + "/timeline").body()).contains("\"type\":\"EDITED\"",
                "\"phone\":\"— → 555-0100\"");
        // The log names the fields, never their values.
        assertThat(jdbc.queryForObject("select details::text from activity_log where action = 'CONTACT_UPDATED'",
                String.class)).contains("firstName, lastName, phone").doesNotContain("555-0100");

        // Linking another brand by hand keeps the first one's source.
        clock.advance(Duration.ofMinutes(5));
        HttpResponse<String> linked = client.send("POST", "/api/v1/contacts/" + hal + "/brands", owner,
                "{\"brandId\":\"" + easy + "\"}");
        assertThat(linked.body()).containsSubsequence("\"name\":\"Quick Loans\"", "\"sourceLabel\":\"Leads.csv\"",
                "\"name\":\"Easy Cash\"", "\"sourceLabel\":\"Added by hand\"");
    }

    @Test
    void adminsNeedTheContactsPermissionsAndOnlyTheOwnerErases() throws Exception {
        String quick = brand("Quick Loans");
        importList("Leads", quick, "kim@perm.test", "lee@perm.test");
        String kim = contactId("kim@perm.test");
        String lee = contactId("lee@perm.test");

        String none = member();
        assertThat(client.send("GET", "/api/v1/contacts", none, null).statusCode()).isEqualTo(403);
        String viewer = member("CONTACTS:VIEW");
        assertThat(client.send("GET", "/api/v1/contacts/" + kim, viewer, null).statusCode()).isEqualTo(200);
        assertThat(client.send("GET", "/api/v1/contacts/" + kim + "/timeline", viewer, null).statusCode())
                .isEqualTo(200);
        assertThat(addContact(viewer, "{\"email\":\"x@perm.test\",\"brandId\":\"" + quick + "\"}").statusCode())
                .isEqualTo(403);
        assertThat(client.send("PUT", "/api/v1/contacts/" + kim, viewer, "{}").statusCode()).isEqualTo(403);
        assertThat(client.send("POST", "/api/v1/contacts/" + kim + "/merge", viewer,
                "{\"contactId\":\"" + lee + "\"}").statusCode()).isEqualTo(403);
        String all = member("CONTACTS:VIEW", "CONTACTS:CREATE", "CONTACTS:EDIT", "CONTACTS:DELETE",
                "CONTACTS:EXPORT");
        assertThat(client.send("POST", "/api/v1/contacts/" + kim + "/erase", all,
                "{\"email\":\"kim@perm.test\"}").statusCode()).isEqualTo(403);
        assertThat(client.send("POST", "/api/v1/contacts/" + kim + "/merge", all,
                "{\"contactId\":\"" + lee + "\"}").statusCode()).isEqualTo(200);
    }

    // ---- merge -----------------------------------------------------------------------

    @Test
    void mergeMovesLinksListRowsAndTimelineAndKeepsTheEarliestFirstSource() throws Exception {
        String quick = brand("Quick Loans");
        String easy = brand("Easy Cash");
        String early = importList("Early", quick, "max@dup.test");
        clock.advance(Duration.ofHours(1));
        importList("Late", quick, "m.a.x@dup.test");
        addContact(owner, "{\"email\":\"m.a.x@dup.test\",\"brandId\":\"" + easy + "\",\"phone\":\"555-0199\"}");
        clock.advance(Duration.ofHours(1));
        String max = contactId("max@dup.test");
        String dup = contactId("m.a.x@dup.test");
        checkList("Both", "max@dup.test", "m.a.x@dup.test");

        // Keep the later one: the brand link with the earlier first source wins.
        HttpResponse<String> merged = client.send("POST", "/api/v1/contacts/" + dup + "/merge", owner,
                "{\"contactId\":\"" + max + "\"}");
        assertThat(merged.statusCode()).as(merged.body()).isEqualTo(200);
        assertThat(merged.body()).contains("\"email\":\"m.a.x@dup.test\"", "\"phone\":\"555-0199\"",
                "\"sourceLabel\":\"Early.csv\"", "\"sourceList\":\"" + early + "\"", "Easy Cash")
                .doesNotContain("\"sourceLabel\":\"Late.csv\"");
        assertThat(jdbc.queryForObject("select count(*) from contacts", Integer.class)).isEqualTo(1);
        assertThat(get("/api/v1/contacts/" + max).statusCode()).isEqualTo(404);
        assertThat(jdbc.queryForObject("select count(distinct contact_id) from list_members", Integer.class))
                .isEqualTo(1);
        String timeline = get("/api/v1/contacts/" + dup + "/timeline").body();
        assertThat(timeline).startsWith("{\"items\":[{").contains("\"type\":\"MERGED\"", "\"merged\":\"max@dup.test\"",
                "\"importName\":\"Early.csv\"", "\"importName\":\"Late.csv\"");
        assertThat(timeline.indexOf("\"type\":\"MERGED\"")).isLessThan(timeline.indexOf("\"importName\":\"Early.csv\""));
        assertThat(jdbc.queryForObject("select target_label from activity_log where action = 'CONTACTS_MERGED'",
                String.class)).isEqualTo("m.a.x@dup.test");

        assertThat(client.send("POST", "/api/v1/contacts/" + dup + "/merge", owner,
                "{\"contactId\":\"" + dup + "\"}").statusCode()).isEqualTo(400);
    }

    // ---- erase -----------------------------------------------------------------------

    @Test
    void erasingRemovesThePersonalDataKeepsAHashAndBlocksReimport() throws Exception {
        String quick = brand("Quick Loans");
        importList("Leads", quick, "nia@gone.test", "oz@stay.test");
        String list = checkList("Leads", "nia@gone.test", "oz@stay.test");
        String nia = contactId("nia@gone.test");
        client.send("PUT", "/api/v1/contacts/" + nia, owner, "{\"firstName\":\"Nia\"}");
        jdbc.update("insert into validation_checks (email, domain, server_name, server_ip, helo_host, mail_from, "
                + "category, reason, reply, transcript, duration_ms, created_at, workspace_id) values ('nia@gone.test', "
                + "'gone.test', 'probe1', '127.0.0.1', 'mail.probe.test', 'postmaster@probe.test', 'VALID', 'ok', "
                + "'250 nia@gone.test ok', 'RCPT TO:<nia@gone.test>', 5, now(), " + LOANS + ")");

        assertThat(client.send("POST", "/api/v1/contacts/" + nia + "/erase", owner, "{\"email\":\"wrong@gone.test\"}")
                .statusCode()).isEqualTo(400);
        HttpResponse<String> erased = client.send("POST", "/api/v1/contacts/" + nia + "/erase", owner,
                "{\"email\":\"NIA@gone.test\"}");
        assertThat(erased.statusCode()).as(erased.body()).isEqualTo(204);

        assertThat(jdbc.queryForObject("select count(*) from contacts where email = 'nia@gone.test'", Integer.class))
                .isZero();
        assertThat(jdbc.queryForObject("select email_hash from erased_emails", String.class))
                .isEqualTo(ErasedEmails.hash("nia@gone.test"));
        assertThat(get("/api/v1/lists/" + list).body()).contains("\"records\":1");
        assertThat(emails(list)).containsExactly("oz@stay.test");
        assertThat(jdbc.queryForObject("select count(*) from validation_checks where email like '%nia@%' or reply "
                + "like '%nia@%' or transcript like '%nia@%'", Integer.class)).isZero();
        // Nothing in the log names the address any more.
        assertThat(jdbc.queryForObject("select count(*) from activity_log where target_label like '%nia@%' or "
                + "details::text like '%nia@%'", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("select details::text from activity_log where action = 'CONTACT_ERASED'",
                String.class)).contains("\"hash\": \"" + ErasedEmails.hash("nia@gone.test").substring(0, 12) + "\"",
                "\"listRows\": 1");

        // Never again: not by hand, not by import.
        HttpResponse<String> byHand = addContact(owner, "{\"email\":\"nia@gone.test\",\"brandId\":\"" + quick + "\"}");
        assertThat(byHand.statusCode()).isEqualTo(409);
        assertThat(byHand.body()).contains("\"code\":\"CONTACT_ERASED\"");
        String again = checkList("Again", "Nia@Gone.test", "pat@new.test");
        assertThat(get("/api/v1/lists/" + again).body()).contains("\"erased\":1", "\"records\":1");
        assertThat(emails(again)).containsExactly("pat@new.test");
        String imp = uploadImport(owner, "Again.csv", "Nia@Gone.test\npat@new.test\n");
        assertThat(mapImport(owner, imp, "{\"hasHeader\":false,\"columns\":{\"EMAIL\":0},\"defaultBrandId\":\""
                + quick + "\"}")).contains("\"erased\":1", "\"ready\":1");
        assertThat(commitImport(owner, imp)).contains("\"created\":1");
        assertThat(jdbc.queryForObject("select count(*) from contacts where email = 'nia@gone.test'", Integer.class))
                .isZero();
    }

    // ---- validation results on the timeline ----------------------------------------------

    @Test
    void aCompletedValidationJobGoesOnTheTimeline() throws Exception {
        String quick = brand("Quick Loans");
        importList("Leads", quick, "quinn@check.test");
        String list = checkList("Leads", "quinn@check.test");
        long job = jdbc.queryForObject("insert into validation_jobs (name, status, total, pending, valid, created_at, "
                + "started_at, updated_at, workspace_id, list_id) values ('Leads check', 'COMPLETED', 1, 0, 1, now(), "
                + "now(), now(), " + LOANS + ", (select id from lists where public_id = ?::uuid)) returning id",
                Long.class, list);
        jdbc.update("insert into validation_job_emails (job_id, seq, email, category, checked_at, member_id) select ?, "
                + "1, m.email, 'VALID', now(), m.id from list_members m", job);
        assertThat(linker.validated(job)).isEqualTo(1);
        // A retried job replaces its entries rather than adding more.
        assertThat(linker.validated(job)).isEqualTo(1);

        String quinn = contactId("quinn@check.test");
        assertThat(get("/api/v1/contacts/" + quinn).body()).contains("\"validation\":{\"category\":\"VALID\"",
                "\"jobName\":\"Leads check\"");
        String timeline = get("/api/v1/contacts/" + quinn + "/timeline").body();
        assertThat(timeline.split("\"type\":\"VALIDATED\"", -1)).hasSize(2);
    }
}
