package ca.nordencapital.masterdb.auth.login;

import ca.nordencapital.masterdb.contacts.ErasedEmails;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Consent-checked imports: rows blocked for the list's brand or without valid
 * consent (where the brand requires it) are held, erased ones only counted;
 * the review before the commit; release and drop with a note; the same file
 * refused twice in one workspace. Made-up addresses only (*.test).
 */
class ImportReviewFlowTest extends ListFlowTestBase {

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
        assertThat(res.body()).contains("\"consentRequired\":" + consentRequired);
        return id(res.body());
    }

    /** A contact of the brand with a valid express opt-in. */
    void consented(String email, String brand) throws Exception {
        assertThat(post("/api/v1/contacts", "{\"email\":\"" + email + "\",\"brandId\":\"" + brand + "\"}")
                .statusCode()).isIn(200, 201);
        String contact = jdbc.queryForObject("select public_id::text from contacts where email = ?", String.class,
                email);
        HttpResponse<String> w = post("/api/v1/consent/wordings", "{\"brandId\":\"" + brand + "\",\"title\":"
                + "\"Sign-up form\",\"text\":\"Yes, send me offers.\"}");
        String wording = w.statusCode() == 201 ? id(w.body()) : jdbc.queryForObject("select w.public_id::text from "
                + "consent_wordings w join brands b on b.id = w.brand_id where b.public_id = ?::uuid order by version "
                + "desc limit 1", String.class, brand);
        HttpResponse<String> res = post("/api/v1/contacts/" + contact + "/consent", "{\"wordingId\":\"" + wording
                + "\",\"source\":\"Website\",\"ip\":\"203.0.113.7\"}");
        assertThat(res.statusCode()).as(res.body()).isEqualTo(201);
    }

    void blockGlobally(String email) throws Exception {
        HttpResponse<String> res = post("/api/v1/do-not-email", "{\"email\":\"" + email + "\",\"scope\":\"GLOBAL\","
                + "\"reason\":\"HARD_BOUNCE\",\"note\":\"bounced\"}");
        assertThat(res.statusCode()).as(res.body()).isEqualTo(201);
    }

    /** Uploads and starts the import; waits until it is READY, in REVIEW, or FAILED. */
    String importFile(String name, String content, String brand) throws Exception {
        String id = upload(name, content, brand == null ? "" : ",\"brandId\":\"" + brand + "\"");
        HttpResponse<String> started = post("/api/v1/lists/" + id + "/import", null);
        assertThat(started.statusCode()).as(started.body()).isEqualTo(200);
        waitFor(id, "\"status\":\"READY\"", "\"status\":\"REVIEW\"", "\"status\":\"FAILED\"");
        return id;
    }

    String list(String id) throws Exception {
        return get("/api/v1/lists/" + id).body();
    }

    HttpResponse<String> decide(String token, String id, String what, String body) throws Exception {
        return client.send("POST", "/api/v1/lists/" + id + "/held/" + what, token, body);
    }

    // ---- tests -----------------------------------------------------------------------

    @Test
    void blockedAndUnconsentedRowsAreHeldUntilReviewedAndTheCleanRowsAreCommitted() throws Exception {
        String quick = brand("Quick Loans", true);
        consented("ok@held.test", quick);
        consented("gone@held.test", quick);
        blockGlobally("gone@held.test");
        String file = "email,name\nok@held.test,Ok\nnew@held.test,New\nGone@Held.test,Gone\nalso@held.test,Also\n";
        String id = importFile("Held", file, quick);

        String review = list(id);
        assertThat(review).contains("\"status\":\"REVIEW\"", "\"records\":0", "\"clean\":1", "\"totalLines\":4",
                "{\"reason\":\"BLOCKED\",\"held\":1,\"released\":0,\"dropped\":0}",
                "{\"reason\":\"NO_CONSENT\",\"held\":2,\"released\":0,\"dropped\":0}").doesNotContain("reviewedAt");
        assertThat(emails(id)).isEmpty();
        assertThat(jdbc.queryForObject("select count(*) from contacts where email in ('new@held.test', "
                + "'also@held.test')", Integer.class)).as("nothing saved before the commit").isZero();
        String held = get("/api/v1/lists/" + id + "/held?reason=NO_CONSENT").body();
        assertThat(held).contains("\"email\":\"new@held.test\"", "\"email\":\"also@held.test\"", "\"status\":\"HELD\"")
                .doesNotContain("ok@held.test");
        // Its brand can't change now (the rows were checked for this one).
        String other = brand("Other", false);
        assertThat(client.send("PUT", "/api/v1/lists/" + id + "/brand", owner, "{\"brandId\":\"" + other + "\"}")
                .statusCode()).isEqualTo(409);

        // A decision needs a note; one row is released before the commit, the blocked one dropped.
        assertThat(decide(owner, id, "release", "{\"seqs\":[2]}").statusCode()).isEqualTo(400);
        assertThat(decide(owner, id, "release", "{\"note\":\"why\"}").statusCode()).isEqualTo(400);
        HttpResponse<String> released = decide(owner, id, "release", "{\"seqs\":[2],\"note\":\"Signed paper form\"}");
        assertThat(released.statusCode()).as(released.body()).isEqualTo(200);
        assertThat(released.body()).contains("\"rows\":1");
        assertThat(decide(owner, id, "drop", "{\"reason\":\"BLOCKED\",\"note\":\"Bounced before\"}").body())
                .contains("\"rows\":1");

        HttpResponse<String> committed = post("/api/v1/lists/" + id + "/commit", null);
        assertThat(committed.statusCode()).as(committed.body()).isEqualTo(200);
        String done = waitFor(id, "\"status\":\"READY\"", "\"status\":\"FAILED\"");
        assertThat(done).contains("\"status\":\"READY\"", "\"records\":2",
                "{\"reason\":\"BLOCKED\",\"held\":0,\"released\":0,\"dropped\":1}",
                "{\"reason\":\"NO_CONSENT\",\"held\":1,\"released\":1,\"dropped\":0}", "\"reviewedBy\":\"" + OWNER);
        assertThat(emails(id)).containsExactly("ok@held.test", "new@held.test");
        assertThat(post("/api/v1/lists/" + id + "/commit", null).statusCode()).isEqualTo(409);

        // The last held row, released on the ready list, is added after its last member at once.
        assertThat(decide(owner, id, "release", "{\"reason\":\"NO_CONSENT\",\"note\":\"Customer called\"}").body())
                .contains("\"rows\":1", "\"records\":3");
        assertThat(emails(id)).containsExactly("ok@held.test", "new@held.test", "also@held.test");
        assertThat(jdbc.queryForObject("select l.records from list_parts l join lists x on x.id = l.list_id where "
                + "x.public_id = ?::uuid", Integer.class, id)).isEqualTo(3);
        assertThat(get("/api/v1/contacts?q=also@held.test").body()).contains("\"email\":\"also@held.test\"");
        assertThat(get("/api/v1/lists/" + id + "/held").body()).contains("\"note\":\"Customer called\"",
                "\"memberSeq\":3", "\"note\":\"Bounced before\"", "\"status\":\"DROPPED\"");
        assertThat(jdbc.queryForList("select action from activity_log where action in ('LIST_IMPORT_HELD', "
                + "'LIST_ROWS_RELEASED', 'LIST_ROWS_DROPPED', 'LIST_IMPORT_COMMITTED', 'LIST_IMPORTED') order by id",
                String.class)).containsExactly("LIST_IMPORT_HELD", "LIST_ROWS_RELEASED", "LIST_ROWS_DROPPED",
                "LIST_IMPORT_COMMITTED", "LIST_IMPORTED", "LIST_ROWS_RELEASED");
    }

    @Test
    void aBlockedReleasedRowStaysBlockedAndABrandWithoutTheRuleHoldsOnlyBlocks() throws Exception {
        String travel = brand("Easy Travel", false);
        blockGlobally("bad@held.test");
        String id = importFile("Blocks", "bad@held.test\nfine@held.test\nnew@held.test\n", travel);
        assertThat(list(id)).contains("\"status\":\"REVIEW\"", "\"clean\":2",
                "{\"reason\":\"BLOCKED\",\"held\":1,", "{\"reason\":\"NO_CONSENT\",\"held\":0,");
        decide(owner, id, "release", "{\"reason\":\"BLOCKED\",\"note\":\"Keep it in the file\"}");
        post("/api/v1/lists/" + id + "/commit", null);
        String done = waitFor(id, "\"status\":\"READY\"", "\"status\":\"FAILED\"");
        // Imported, but still on Do Not Email: an import never revives a blocked address.
        assertThat(done).contains("\"records\":3", "\"blocked\":1", "\"usable\":2");
        assertThat(get("/api/v1/lists/" + id + "/emails").body()).contains("\"blocked\":\"HARD_BOUNCE\"");
        assertThat(jdbc.queryForObject("select count(*) from suppressions where email = 'bad@held.test' and "
                + "removed_at is null", Integer.class)).isEqualTo(1);
    }

    @Test
    void aCleanFileImportsStraightAwayAndErasedAddressesAreOnlyCounted() throws Exception {
        jdbc.update("insert into erased_emails (email_hash, erased_at) values (?, now())",
                ErasedEmails.hash("forgot@held.test"));
        String id = importFile("Clean", "a@held.test\nforgot@held.test\nb@held.test\n", null);
        String body = list(id);
        assertThat(body).contains("\"status\":\"READY\"", "\"records\":2", "\"erased\":1", "\"clean\":2",
                "\"holds\":[]");
        assertThat(emails(id)).containsExactly("a@held.test", "b@held.test");
        assertThat(jdbc.queryForObject("select count(*) from list_held_rows", Integer.class)).isZero();
        // An erased-only file still has nothing to review.
        String only = importFile("Only erased", "forgot@held.test\n", null);
        assertThat(list(only)).contains("\"status\":\"FAILED\"", "every address in this file was erased");
    }

    @Test
    void theSameFileCantBeImportedTwiceInOneWorkspace() throws Exception {
        String file = "x@same.test\ny@same.test\n";
        String first = importFile("First", file, null);
        assertThat(list(first)).contains("\"status\":\"READY\"");
        String second = importFile("Second", file, null);
        String refused = list(second);
        assertThat(refused).contains("\"status\":\"FAILED\"", "already imported into this business as",
                "First", "can't be imported twice");
        assertThat(emails(second)).isEmpty();
        // A different file is fine; so is the same file in another business.
        assertThat(list(importFile("Third", file + "z@same.test\n", null))).contains("\"status\":\"READY\"");
        switchTo(owner, "Travel");
        assertThat(list(importFile("Elsewhere", file, null))).contains("\"status\":\"READY\"");
        switchTo(owner, "Loans");
        // Once the first list is deleted, the file may come in again.
        assertThat(client.send("DELETE", "/api/v1/lists/" + first, owner, null).statusCode()).isEqualTo(204);
        assertThat(list(importFile("Again", file, null))).contains("\"status\":\"READY\"");
    }

    @Test
    void heldRowsNeedTheImportReviewPermissionAndAReviewedListCanBeDeleted() throws Exception {
        String quick = brand("Quick Loans", true);
        String id = importFile("Perm", "p@held.test\nq@held.test\n", quick);
        assertThat(list(id)).contains("\"status\":\"REVIEW\"");

        String lists = member("LISTS:VIEW", "LISTS:CREATE");
        assertThat(client.send("GET", "/api/v1/lists/" + id, lists, null).body()).contains("\"NO_CONSENT\"");
        assertThat(client.send("GET", "/api/v1/lists/" + id + "/held", lists, null).statusCode()).isEqualTo(403);
        assertThat(decide(lists, id, "release", "{\"seqs\":[1],\"note\":\"x\"}").statusCode()).isEqualTo(403);
        String viewer = member("LISTS:VIEW", "IMPORT_REVIEW:VIEW");
        assertThat(client.send("GET", "/api/v1/lists/" + id + "/held", viewer, null).statusCode()).isEqualTo(200);
        assertThat(decide(viewer, id, "drop", "{\"seqs\":[1],\"note\":\"x\"}").statusCode()).isEqualTo(403);
        assertThat(client.send("POST", "/api/v1/lists/" + id + "/commit", viewer, null).statusCode()).isEqualTo(403);
        String editor = member("LISTS:VIEW", "IMPORT_REVIEW:EDIT");
        assertThat(decide(editor, id, "drop", "{\"seqs\":[1],\"note\":\"Not ours\"}").body()).contains("\"rows\":1");

        assertThat(client.send("DELETE", "/api/v1/lists/" + id, owner, null).statusCode()).isEqualTo(204);
        assertThat(jdbc.queryForObject("select count(*) from list_held_rows", Integer.class)).isZero();
    }

    @Test
    void erasingAContactRemovesItsHeldRows() throws Exception {
        String quick = brand("Quick Loans", true);
        String id = importFile("Erase", "kim@held.test\nlee@held.test\n", quick);
        assertThat(list(id)).contains("\"status\":\"REVIEW\"");
        assertThat(post("/api/v1/contacts", "{\"email\":\"kim@held.test\",\"brandId\":\"" + quick + "\"}")
                .statusCode()).isIn(200, 201);
        String kim = jdbc.queryForObject("select public_id::text from contacts where email = 'kim@held.test'",
                String.class);
        assertThat(post("/api/v1/contacts/" + kim + "/erase", "{\"email\":\"kim@held.test\"}").statusCode())
                .isEqualTo(204);
        assertThat(jdbc.queryForList("select norm from list_held_rows", String.class)).containsExactly(
                "lee@held.test");
    }
}
