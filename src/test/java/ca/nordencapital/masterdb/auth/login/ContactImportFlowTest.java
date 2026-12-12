package ca.nordencapital.masterdb.auth.login;

import ca.nordencapital.masterdb.contacts.ErasedEmails;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import javax.sql.DataSource;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Contacts → Import: upload, column mapping with defaults, the check (brand,
 * erased, Do Not Email, consent), the review (Do Not Email locked, rows
 * without consent imported anyway or dropped with a note), the import itself
 * (new contacts, existing ones filled or overwritten with history, brand links,
 * consent), the same file refused twice, and the CONTACTS:IMPORT permission.
 * Made-up addresses only (*.test).
 */
class ContactImportFlowTest extends ListFlowTestBase {

    @Autowired
    DataSource dataSource;

    @AfterEach
    void backToLoans() throws Exception {
        switchTo(owner, "Loans");
    }

    // ---- helpers -------------------------------------------------------------------

    void switchTo(String token, String name) throws Exception {
        String ws = jdbc.queryForObject("select public_id::text from workspaces where name = ?", String.class, name);
        HttpResponse<String> res = client.send("POST", "/api/v1/workspaces/current", token,
                "{\"workspaceId\":\"" + ws + "\"}");
        assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
    }

    String brand(String name, boolean consentRequired) throws Exception {
        HttpResponse<String> res = post("/api/v1/brands", "{\"name\":\"" + name + "\",\"consentRequired\":"
                + consentRequired + "}");
        assertThat(res.statusCode()).as(res.body()).isEqualTo(201);
        return id(res.body());
    }

    String wording(String brand) throws Exception {
        HttpResponse<String> w = post("/api/v1/consent/wordings", "{\"brandId\":\"" + brand + "\",\"title\":"
                + "\"Sign-up form\",\"text\":\"Yes, send me offers.\"}");
        assertThat(w.statusCode()).as(w.body()).isEqualTo(201);
        return id(w.body());
    }

    String contact(String email, String brand, String extra) throws Exception {
        HttpResponse<String> res = post("/api/v1/contacts", "{\"email\":\"" + email + "\",\"brandId\":\"" + brand
                + "\"" + extra + "}");
        assertThat(res.statusCode()).as(res.body()).isIn(200, 201);
        return jdbc.queryForObject("select public_id::text from contacts where email = ?", String.class, email);
    }

    void optIn(String contact, String wording) throws Exception {
        HttpResponse<String> res = post("/api/v1/contacts/" + contact + "/consent", "{\"wordingId\":\"" + wording
                + "\",\"source\":\"Website\",\"ip\":\"203.0.113.7\"}");
        assertThat(res.statusCode()).as(res.body()).isEqualTo(201);
    }

    void blockGlobally(String email) throws Exception {
        HttpResponse<String> res = post("/api/v1/do-not-email", "{\"email\":\"" + email + "\",\"scope\":\"GLOBAL\","
                + "\"reason\":\"HARD_BOUNCE\",\"note\":\"bounced\"}");
        assertThat(res.statusCode()).as(res.body()).isEqualTo(201);
    }

    HttpResponse<String> decide(String token, String id, String what, String body) throws Exception {
        return client.send("POST", "/api/v1/contacts/imports/" + id + "/held/" + what, token, body);
    }

    String view(String id) throws Exception {
        return get("/api/v1/contacts/imports/" + id).body();
    }

    static String emailOnly(String brand) {
        return "{\"hasHeader\":false,\"columns\":{\"EMAIL\":0},\"defaultBrandId\":\"" + brand + "\"}";
    }

    // ---- tests -----------------------------------------------------------------------

    @Test
    void heldRowsWaitForReviewDoNotEmailIsLockedAndTheRestIsImported() throws Exception {
        String quick = brand("Quick Loans", true);
        String w = wording(quick);
        optIn(contact("ok@held.test", quick, ""), w);
        optIn(contact("gone@held.test", quick, ""), w);
        blockGlobally("gone@held.test");
        String file = "email,first,opt-in,proof\nok@held.test,Ok,,\nnew@held.test,New,yes,Paper form\n"
                + "Gone@Held.test,Gone,yes,x\nalso@held.test,Also,,\nnope@held.test,Nope,no,\n";
        String id = uploadImport(owner, "held.csv", file);
        assertThat(view(id)).contains("\"status\":\"MAPPING\"", "\"fileName\":\"held.csv\"");
        String preview = get("/api/v1/contacts/imports/" + id + "/preview").body();
        assertThat(preview).contains("\"hasHeader\":true", "\"EMAIL\":0", "\"FIRST_NAME\":1", "\"CONSENT\":2",
                "\"CONSENT_PROOF\":3");

        String review = mapImport(owner, id, "{\"hasHeader\":true,\"columns\":{\"EMAIL\":0,\"FIRST_NAME\":1,"
                + "\"CONSENT\":2,\"CONSENT_PROOF\":3},\"defaultBrandId\":\"" + quick + "\"}");
        assertThat(review).contains("\"status\":\"REVIEW\"", "\"totalLines\":5,\"ready\":2,\"readyNew\":1,"
                + "\"readyUpdates\":1", "{\"reason\":\"BLOCKED\",\"held\":1,\"released\":0,\"dropped\":0}",
                "{\"reason\":\"NO_CONSENT\",\"held\":2,\"released\":0,\"dropped\":0}");
        assertThat(jdbc.queryForObject("select count(*) from contacts where email in ('new@held.test', "
                + "'also@held.test')", Integer.class)).as("nothing saved before the import").isZero();

        String held = get("/api/v1/contacts/imports/" + id + "/held").body();
        assertThat(held).contains("\"email\":\"Gone@held.test\",\"firstName\":\"Gone\"", "\"reason\":\"BLOCKED\","
                + "\"detail\":\"Bounced (added by hand, ", "\"locked\":true", "\"detail\":\"Opt-in is empty\"",
                "\"detail\":\"Opt-in is “no” for Quick Loans\"").doesNotContain("ok@held.test",
                "new@held.test");

        // Do Not Email rows are never imported; a decision needs a note.
        assertThat(decide(owner, id, "release", "{\"reason\":\"BLOCKED\",\"note\":\"x\"}").statusCode())
                .isEqualTo(400);
        assertThat(decide(owner, id, "release", "{\"seqs\":[3],\"note\":\"x\"}").body()).contains("\"rows\":0");
        assertThat(decide(owner, id, "release", "{\"seqs\":[4]}").statusCode()).isEqualTo(400);
        HttpResponse<String> released = decide(owner, id, "release", "{\"seqs\":[4],\"note\":\"Signed paper form\"}");
        assertThat(released.statusCode()).as(released.body()).isEqualTo(200);
        assertThat(released.body()).contains("\"rows\":1", "\"ready\":3,\"readyNew\":2");
        assertThat(decide(owner, id, "drop", "{\"reason\":\"NO_CONSENT\",\"note\":\"Said no\"}").body())
                .contains("\"rows\":1");

        String done = commitImport(owner, id);
        assertThat(done).contains("\"status\":\"READY\"", "\"result\":{\"created\":2,\"updated\":1,\"consents\":1",
                "{\"reason\":\"BLOCKED\",\"held\":1,\"released\":0,\"dropped\":0}",
                "{\"reason\":\"NO_CONSENT\",\"held\":0,\"released\":1,\"dropped\":1}", "\"reviewedBy\":\"" + OWNER);
        assertThat(post("/api/v1/contacts/imports/" + id + "/commit", null).statusCode()).isEqualTo(409);
        assertThat(jdbc.queryForList("select email from contacts order by email", String.class)).containsExactly(
                "also@held.test", "gone@held.test", "new@held.test", "ok@held.test");
        String newId = jdbc.queryForObject("select public_id::text from contacts where email = 'new@held.test'",
                String.class);
        assertThat(get("/api/v1/contacts/" + newId + "/consent").body()).contains("\"status\":\"VALID\"",
                "\"form\":\"Paper form\"");
        String also = jdbc.queryForObject("select public_id::text from contacts where email = 'also@held.test'",
                String.class);
        assertThat(get("/api/v1/contacts/" + also + "/consent").body()).contains("\"status\":\"NONE\"");
        String ok = jdbc.queryForObject("select public_id::text from contacts where email = 'ok@held.test'",
                String.class);
        assertThat(get("/api/v1/contacts/" + ok).body()).contains("\"firstName\":\"Ok\"");
        assertThat(get("/api/v1/contacts/" + ok + "/timeline").body()).contains("\"firstName\":\"— → Ok\"");
        assertThat(jdbc.queryForList("select action from activity_log where action like 'CONTACT_IMPORT%' or action "
                + "= 'CONTACT_IMPORTED' order by id", String.class)).containsExactly("CONTACT_IMPORT_CREATED",
                "CONTACT_IMPORT_UPLOADED", "CONTACT_IMPORT_STARTED", "CONTACT_IMPORT_CHECKED",
                "CONTACT_IMPORT_ROWS_RELEASED", "CONTACT_IMPORT_ROWS_DROPPED", "CONTACT_IMPORT_COMMITTED",
                "CONTACT_IMPORTED");
    }

    @Test
    void anEmptyOptInIsHeldEvenWithADefaultConsentProof() throws Exception {
        String quick = brand("Quick Loans", true);
        wording(quick);
        String id = uploadImport(owner, "proof.csv", "email,opt-in\nyes@held.test,yes\nempty@held.test,\nno@held.test,no\n");
        assertThat(mapImport(owner, id, "{\"hasHeader\":true,\"columns\":{\"EMAIL\":0,\"CONSENT\":1},\"defaultBrandId\":\""
                + quick + "\",\"defaultProof\":\"Expo form\"}")).contains("\"ready\":1,",
                "{\"reason\":\"NO_CONSENT\",\"held\":2,");
        assertThat(get("/api/v1/contacts/imports/" + id + "/held").body()).contains("empty@held.test", "no@held.test")
                .doesNotContain("yes@held.test");
    }

    @Test
    void aRowWithoutConsentImportedAnywayAfterTheImportIsWrittenAtOnce() throws Exception {
        String quick = brand("Quick Loans", true);
        String id = uploadImport(owner, "late.csv", "p@held.test\nq@held.test\n");
        assertThat(mapImport(owner, id, emailOnly(quick))).contains("\"ready\":0",
                "{\"reason\":\"NO_CONSENT\",\"held\":2,");
        assertThat(commitImport(owner, id)).contains("\"created\":0");
        assertThat(decide(owner, id, "release", "{\"seqs\":[2],\"note\":\"Customer called\"}").body())
                .contains("\"rows\":1", "\"created\":1");
        assertThat(jdbc.queryForList("select email from contacts", String.class)).containsExactly("q@held.test");
        assertThat(get("/api/v1/contacts?q=q@held.test").body()).contains("\"name\":\"Quick Loans\"");
    }

    @Test
    void columnsDefaultsBrandsAndOverwriteWithHistory() throws Exception {
        String quick = brand("Quick Loans", false);
        String easy = brand("Easy Cash", false);
        String ann = contact("ann@map.test", quick, ",\"firstName\":\"Ann\",\"phone\":\"555-0100\"");
        String file = "email,first,brand,source\nann@map.test,Annie,easy cash,Fair\nbob@map.test,Bob,,\n"
                + "cat@map.test,Cat,Nope Brand,\n";
        String id = uploadImport(owner, "map.csv", file);

        // The mapping is checked: an email column, a brand (column or default), one field per column.
        assertThat(post("/api/v1/contacts/imports/" + id + "/map", "{\"columns\":{\"FIRST_NAME\":1}}").statusCode())
                .isEqualTo(400);
        assertThat(post("/api/v1/contacts/imports/" + id + "/map", "{\"columns\":{\"EMAIL\":0}}").body())
                .contains("defaultBrandId");
        assertThat(post("/api/v1/contacts/imports/" + id + "/map", "{\"columns\":{\"EMAIL\":0,\"BRAND\":0},"
                + "\"defaultBrandId\":\"" + quick + "\"}").statusCode()).isEqualTo(400);

        String review = mapImport(owner, id, "{\"hasHeader\":true,\"columns\":{\"EMAIL\":0,\"FIRST_NAME\":1,"
                + "\"BRAND\":2,\"SOURCE\":3},\"defaultBrandId\":\"" + quick + "\",\"defaultSource\":\"Spring Expo\","
                + "\"existing\":\"OVERWRITE\"}");
        assertThat(review).contains("\"ready\":2,\"readyNew\":1,\"readyUpdates\":1", "\"unknownBrand\":1",
                "\"existing\":\"OVERWRITE\"", "\"defaultBrand\":{\"publicId\":\"" + quick + "\"");
        assertThat(commitImport(owner, id)).contains("\"created\":1,\"updated\":1");

        assertThat(get("/api/v1/contacts/" + ann).body()).contains("\"firstName\":\"Annie\"", "\"phone\":\"555-0100\"",
                "\"name\":\"Easy Cash\",\"archived\":false,\"sourceType\":\"CONTACT_IMPORT\",\"sourceLabel\":\"Fair\"");
        assertThat(get("/api/v1/contacts/" + ann + "/timeline").body()).contains("\"firstName\":\"Ann → Annie\"");
        String bob = jdbc.queryForObject("select public_id::text from contacts where email = 'bob@map.test'",
                String.class);
        assertThat(get("/api/v1/contacts/" + bob).body()).contains("\"name\":\"Quick Loans\"",
                "\"sourceLabel\":\"Spring Expo\"");
        assertThat(jdbc.queryForObject("select count(*) from contacts where email = 'cat@map.test'", Integer.class))
                .isZero();
        assertThat(easy).isNotBlank();
    }

    @Test
    void duplicatesErasedBackToMatchingCancelAndTheSameFileTwice() throws Exception {
        String quick = brand("Quick Loans", false);
        jdbc.update("insert into erased_emails (email_hash, erased_at) values (?, now())",
                ErasedEmails.hash("forgot@same.test"));
        String file = "a@same.test\nforgot@same.test\nb@same.test\nA@same.test\nnot-an-address\n";
        String id = uploadImport(owner, "same.csv", file);
        assertThat(mapImport(owner, id, emailOnly(quick))).contains("\"totalLines\":5,\"ready\":2", "\"invalid\":1",
                "\"duplicates\":1", "\"dropped\":2", "\"erased\":1");

        // Back to matching, then the same check again.
        assertThat(post("/api/v1/contacts/imports/" + id + "/remap", null).body()).contains("\"status\":\"MAPPING\"");
        assertThat(mapImport(owner, id, emailOnly(quick))).contains("\"status\":\"REVIEW\"", "\"ready\":2");
        assertThat(commitImport(owner, id)).contains("\"created\":2");
        assertThat(client.send("DELETE", "/api/v1/contacts/imports/" + id, owner, null).statusCode()).isEqualTo(409);

        // The same file again in this business: refused. A list may check it as often as needed.
        String again = uploadImport(owner, "same-again.csv", file);
        assertThat(mapImport(owner, again, emailOnly(quick))).contains("\"status\":\"FAILED\"",
                "already imported into this business as", "same.csv");
        String list = upload("Same list", file, "");
        assertThat(importAndWait(list, null)).contains("\"status\":\"READY\"");
        String list2 = upload("Same list again", file, "");
        assertThat(importAndWait(list2, null)).contains("\"status\":\"READY\"");

        // An import not written yet can be cancelled.
        String other = uploadImport(owner, "other.csv", "c@same.test\n");
        assertThat(mapImport(owner, other, emailOnly(quick))).contains("\"status\":\"REVIEW\"");
        assertThat(client.send("DELETE", "/api/v1/contacts/imports/" + other, owner, null).statusCode())
                .isEqualTo(204);
        assertThat(get("/api/v1/contacts/imports/" + other).statusCode()).isEqualTo(404);
        // Imports are not lists.
        assertThat(get("/api/v1/lists/" + id).statusCode()).isEqualTo(404);
        assertThat(get("/api/v1/lists").body()).contains("\"totalItems\":2").doesNotContain("same.csv");
    }

    @Test
    void importingNeedsContactsImport() throws Exception {
        String quick = brand("Quick Loans", true);
        String id = uploadImport(owner, "perm.csv", "p@held.test\nq@held.test\n");
        mapImport(owner, id, emailOnly(quick));

        String viewer = member("CONTACTS:VIEW", "CONTACTS:CREATE", "LISTS:VIEW", "LISTS:CREATE");
        assertThat(client.send("GET", "/api/v1/contacts/imports", viewer, null).statusCode()).isEqualTo(403);
        assertThat(client.send("GET", "/api/v1/contacts/imports/" + id + "/held", viewer, null).statusCode())
                .isEqualTo(403);
        assertThat(decide(viewer, id, "drop", "{\"seqs\":[1],\"note\":\"x\"}").statusCode()).isEqualTo(403);
        assertThat(client.send("POST", "/api/v1/contacts/imports", viewer, "{\"fileName\":\"x.csv\",\"fileSize\":5}")
                .statusCode()).isEqualTo(403);
        String importer = member("CONTACTS:IMPORT");
        assertThat(client.send("GET", "/api/v1/contacts/imports/" + id + "/held", importer, null).statusCode())
                .isEqualTo(200);
        assertThat(decide(importer, id, "drop", "{\"seqs\":[1],\"note\":\"Not ours\"}").body()).contains("\"rows\":1");
        // The retired permission can't be granted any more.
        HttpResponse<String> perms = get("/api/v1/permissions/catalogue");
        assertThat(perms.statusCode()).isEqualTo(200);
        assertThat(perms.body()).contains("IMPORT").doesNotContain("IMPORT_REVIEW");
    }

    @Test
    void erasingAContactRemovesItsHeldRows() throws Exception {
        String quick = brand("Quick Loans", true);
        String id = uploadImport(owner, "erase.csv", "kim@held.test\nlee@held.test\n");
        assertThat(mapImport(owner, id, emailOnly(quick))).contains("\"status\":\"REVIEW\"");
        String kim = contact("kim@held.test", quick, "");
        assertThat(post("/api/v1/contacts/" + kim + "/erase", "{\"email\":\"kim@held.test\"}").statusCode())
                .isEqualTo(204);
        assertThat(jdbc.queryForList("select norm from list_held_rows", String.class)).containsExactly(
                "lee@held.test");
    }

    // ---- the migration ---------------------------------------------------------------

    @Test
    void v34GivesImportReviewersContactsImportAndFinishesListsInReviewAsPlainLists() {
        String schema = "v34_check";
        try {
            Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema)
                    .locations("classpath:db/migration").target("33").cleanDisabled(false).load().migrate();
            String s = schema + ".";
            jdbc.update("insert into " + s + "users (email, full_name, status, is_owner, password_hash) values "
                    + "('o@example.com', 'O', 'ACTIVE', true, 'x'), ('a@example.com', 'A', 'ACTIVE', false, 'x'), "
                    + "('b@example.com', 'B', 'ACTIVE', false, 'x')");
            jdbc.update("insert into " + s + "user_permissions (user_id, module, action, granted_at) select id, "
                    + "'IMPORT_REVIEW', a, now() from " + s + "users, unnest(array['VIEW', 'EDIT']) a where email = "
                    + "'a@example.com'");
            jdbc.update("insert into " + s + "user_permissions (user_id, module, action, granted_at) select id, "
                    + "'LISTS', 'VIEW', now() from " + s + "users where email = 'b@example.com'");
            jdbc.update("insert into " + s + "lists (name, remove_duplicates, source, source_name, status, created_at, "
                    + "updated_at, workspace_id, held_no_consent) select n, false, 'FILE', n || '.csv', st, now(), now(), "
                    + "(select min(id) from " + s + "workspaces), h from (values ('Waiting', 'REVIEW', 1), ('Done', "
                    + "'READY', 0)) v (n, st, h)");
            jdbc.update("insert into " + s + "list_held_rows (list_id, seq, email, norm, domain, reason, held_at) "
                    + "select id, 1, 'x@old.test', 'x@old.test', 'old.test', 'NO_CONSENT', now() from " + s + "lists "
                    + "where name = 'Waiting'");

            Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema)
                    .locations("classpath:db/migration").load().migrate();

            assertThat(jdbc.queryForList("select u.email || ' ' || p.module || ':' || p.action from " + s
                    + "user_permissions p join " + s + "users u on u.id = p.user_id order by 1", String.class))
                    .containsExactly("a@example.com CONTACTS:IMPORT", "a@example.com CONTACTS:VIEW",
                            "b@example.com LISTS:VIEW");
            assertThat(jdbc.queryForList("select name || ' ' || status || ' ' || kind || ' ' || (reviewed_at is not "
                    + "null) from " + s + "lists order by name", String.class)).containsExactly(
                    "Done READY CHECK false", "Waiting QUEUED CHECK true");
            assertThat(jdbc.queryForObject("select count(*) from " + s + "list_held_rows", Integer.class)).isZero();
        } finally {
            jdbc.execute("drop schema if exists " + schema + " cascade");
        }
    }
}
