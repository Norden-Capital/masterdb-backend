package ca.nordencapital.masterdb.auth.login;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import javax.sql.DataSource;
import java.net.http.HttpResponse;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Module 1, workspaces (one per business): who may use which, that the API
 * itself refuses (not only the website), that one workspace's lists, jobs and
 * checks never show in another, that contacts stay shared, and the V24
 * migration. Made-up addresses only (*.test, example.com).
 */
class WorkspaceFlowTest extends ListFlowTestBase {

    @Autowired
    DataSource dataSource;

    @AfterEach
    void resetWorkspaces() {
        cleanLists();
        jdbc.update("delete from validation_checks");
        jdbc.update("delete from workspaces where sort_order > 3");
        jdbc.update("update workspaces set name = case sort_order when 1 then 'Loans' when 2 then 'Travel' "
                + "else 'Web services' end");
    }

    // ---- helpers -------------------------------------------------------------------

    String ws(String name) {
        return jdbc.queryForObject("select public_id::text from workspaces where name = ?", String.class, name);
    }

    HttpResponse<String> switchTo(String token, String name) throws Exception {
        return client.send("POST", "/api/v1/workspaces/current", token, "{\"workspaceId\":\"" + ws(name) + "\"}");
    }

    void moveList(String listId, String workspace) {
        jdbc.update("update lists set workspace_id = (select id from workspaces where name = ?) where public_id = "
                + "?::uuid", workspace, listId);
    }

    String job(String name, String workspace) {
        String id = jdbc.queryForObject("insert into validation_jobs (name, status, total, pending, valid, created_at, "
                + "started_at, updated_at, workspace_id) values (?, 'COMPLETED', 1, 0, 1, now(), now(), now(), "
                + "(select id from workspaces where name = ?)) returning public_id::text", String.class, name,
                workspace);
        jdbc.update("insert into validation_job_emails (job_id, seq, email, category, checked_at) select id, 1, ?, "
                + "'VALID', now() from validation_jobs where public_id = ?::uuid", name.toLowerCase() + "@jobs.test",
                id);
        return id;
    }

    String check(String email, String workspace) {
        return jdbc.queryForObject("insert into validation_checks (email, domain, server_name, server_ip, helo_host, "
                + "mail_from, category, reason, duration_ms, created_at, workspace_id) values (?, 'checks.test', "
                + "'probe1', '127.0.0.1', 'mail.probe.example', 'postmaster@probe.example', 'VALID', 'ok', 5, now(), "
                + "(select id from workspaces where name = ?)) returning public_id::text", String.class, email,
                workspace);
    }

    HttpResponse<String> as(String token, String method, String path) throws Exception {
        return client.send(method, path, token, method.equals("GET") || method.equals("DELETE") ? null : "{}");
    }

    // ---- the Owner -------------------------------------------------------------------

    @Test
    void theOwnerSeesEveryWorkspaceAndStartsInLoans() throws Exception {
        HttpResponse<String> mine = get("/api/v1/workspaces");
        assertThat(mine.statusCode()).isEqualTo(200);
        assertThat(mine.body()).containsSubsequence("\"name\":\"Loans\",\"current\":true",
                "\"name\":\"Travel\",\"current\":false", "\"name\":\"Web services\",\"current\":false");
        String me = client.me(owner).body();
        assertThat(me).contains("\"workspace\":{\"publicId\":\"" + ws("Loans") + "\",\"name\":\"Loans\"}")
                .containsSubsequence("\"workspaces\":[", "\"Loans\"", "\"Travel\"", "\"Web services\"");

        // A workspace added later is the Owner's at once, with no grant.
        HttpResponse<String> added = post("/api/v1/workspaces", "{\"name\":\"Insurance\"}");
        assertThat(added.statusCode()).as(added.body()).isEqualTo(201);
        assertThat(switchTo(owner, "Insurance").statusCode()).isEqualTo(200);
        assertThat(get("/api/v1/workspaces").body()).contains("\"name\":\"Insurance\",\"current\":true");
    }

    @Test
    void theOwnerRenamesAddsAndDeletesButNotAWorkspaceWithData() throws Exception {
        String travel = ws("Travel");
        HttpResponse<String> renamed = client.send("PATCH", "/api/v1/workspaces/" + travel, owner,
                "{\"name\":\"  Travel   & Tours \"}");
        assertThat(renamed.statusCode()).as(renamed.body()).isEqualTo(200);
        assertThat(renamed.body()).contains("\"name\":\"Travel & Tours\"");
        assertThat(client.send("PATCH", "/api/v1/workspaces/" + travel, owner, "{\"name\":\"loans\"}").body())
                .contains("VALIDATION_FAILED", "another workspace already has this name");

        String insurance = id(post("/api/v1/workspaces", "{\"name\":\"Insurance\"}").body());
        assertThat(client.send("DELETE", "/api/v1/workspaces/" + insurance, owner, null).statusCode()).isEqualTo(204);

        seedList("Kept", "kept@a.test");
        HttpResponse<String> refused = client.send("DELETE", "/api/v1/workspaces/" + ws("Loans"), owner, null);
        assertThat(refused.statusCode()).isEqualTo(409);
        assertThat(refused.body()).contains("\"code\":\"WORKSPACE_IN_USE\"", "1 lists");
        assertThat(jdbc.queryForObject("select count(*) from lists", Integer.class)).isEqualTo(1);

        // Only the Owner manages workspaces, whatever an Admin was granted.
        String admin = member("USERS:EDIT", "SETTINGS:EDIT");
        assertThat(client.send("POST", "/api/v1/workspaces", admin, "{\"name\":\"Mine\"}").statusCode())
                .isEqualTo(403);
        assertThat(client.send("PATCH", "/api/v1/workspaces/" + travel, admin, "{\"name\":\"X\"}").statusCode())
                .isEqualTo(403);
        assertThat(client.send("DELETE", "/api/v1/workspaces/" + travel, admin, null).statusCode()).isEqualTo(403);
        String memberId = users.findByEmail(MEMBER).orElseThrow().getPublicId().toString();
        assertThat(client.send("PUT", "/api/v1/users/" + memberId + "/workspaces", admin,
                "{\"workspaceIds\":[\"" + travel + "\"]}").statusCode()).isEqualTo(403);
    }

    // ---- an Admin -------------------------------------------------------------------

    @Test
    void anAdminWithoutAccessToAWorkspaceGets403OnItsListsAndJobsEvenByDirectCall() throws Exception {
        String travelList = seedList("Travel leads", "t1@travel.test");
        moveList(travelList, "Travel");
        String travelJob = job("TravelJob", "Travel");
        String travelCheck = check("solo@travel.test", "Travel");

        // Every right on lists and validation, but only the Loans workspace.
        String admin = member("LISTS:VIEW", "LISTS:EDIT", "LISTS:DELETE", "LISTS:EXPORT", "LISTS:RUN",
                "VALIDATION:VIEW", "VALIDATION:RUN", "VALIDATION:EXPORT", "VALIDATION:DELETE");
        assertThat(get("/api/v1/workspaces").statusCode()).isEqualTo(200);
        assertThat(as(admin, "GET", "/api/v1/workspaces").body()).contains("\"name\":\"Loans\"")
                .doesNotContain("Travel", "Web services");

        for (String[] call : new String[][] {
                {"GET", "/api/v1/lists/" + travelList},
                {"GET", "/api/v1/lists/" + travelList + "/emails"},
                {"GET", "/api/v1/lists/" + travelList + "/export"},
                {"DELETE", "/api/v1/lists/" + travelList},
                {"GET", "/api/v1/validation/jobs/" + travelJob},
                {"GET", "/api/v1/validation/jobs/" + travelJob + "/emails"},
                {"GET", "/api/v1/validation/jobs/" + travelJob + "/export?category=VALID"},
                {"POST", "/api/v1/validation/jobs/" + travelJob + "/stop"},
                {"DELETE", "/api/v1/validation/jobs/" + travelJob},
                {"GET", "/api/v1/validation/checks/" + travelCheck}}) {
            HttpResponse<String> res = as(admin, call[0], call[1]);
            assertThat(res.statusCode()).as(call[0] + " " + call[1] + " " + res.body()).isEqualTo(403);
            assertThat(res.body()).contains("\"code\":\"FORBIDDEN\"").doesNotContain("Travel leads", "TravelJob");
        }
        HttpResponse<String> edit = client.send("PUT", "/api/v1/lists/" + travelList, admin, "{\"name\":\"Mine\"}");
        assertThat(edit.statusCode()).isEqualTo(403);
        HttpResponse<String> validate = client.send("POST", "/api/v1/validation/jobs", admin,
                "{\"listId\":\"" + travelList + "\",\"serverIds\":[\"" + java.util.UUID.randomUUID() + "\"]}");
        assertThat(validate.statusCode()).isEqualTo(403);

        // Nor can it move its sign-in into that workspace.
        HttpResponse<String> sneak = switchTo(admin, "Travel");
        assertThat(sneak.statusCode()).isEqualTo(403);
        assertThat(jdbc.queryForObject("select count(*) from user_sessions s join users u on u.id = s.user_id "
                + "where u.email = ? and s.workspace_id = (select id from workspaces where name = 'Travel')",
                Integer.class, MEMBER)).isZero();
        // Nothing changed.
        assertThat(jdbc.queryForObject("select name from lists where public_id = ?::uuid", String.class, travelList))
                .isEqualTo("Travel leads");
        assertThat(jdbc.queryForObject("select count(*) from validation_jobs", Integer.class)).isEqualTo(1);
    }

    @Test
    void anAdminWithNoWorkspaceOrOneTakenAwayMustChooseAgain() throws Exception {
        String admin = member("LISTS:VIEW", "VALIDATION:VIEW", "DASHBOARD:VIEW");
        assertThat(as(admin, "GET", "/api/v1/lists").statusCode()).isEqualTo(200);

        // The Owner gives Travel instead of Loans: the Admin's open sign-in loses Loans at its next request.
        String memberId = users.findByEmail(MEMBER).orElseThrow().getPublicId().toString();
        HttpResponse<String> set = client.send("PUT", "/api/v1/users/" + memberId + "/workspaces", owner,
                "{\"workspaceIds\":[\"" + ws("Travel") + "\"]}");
        assertThat(set.statusCode()).as(set.body()).isEqualTo(200);
        assertThat(set.body()).contains("\"name\":\"Travel\"").doesNotContain("Loans");
        for (String path : List.of("/api/v1/lists", "/api/v1/validation/jobs", "/api/v1/validation/status",
                "/api/v1/validation/checks")) {
            HttpResponse<String> res = as(admin, "GET", path);
            assertThat(res.statusCode()).as(path).isEqualTo(403);
            assertThat(res.body()).contains("\"code\":\"WORKSPACE_REQUIRED\"");
        }
        // No current workspace: the field is left out (the API omits empty fields).
        assertThat(client.me(admin).body()).contains("\"name\":\"Travel\"").doesNotContain("\"workspace\":");
        assertThat(as(admin, "GET", "/api/v1/dashboard/summary").body()).doesNotContain("\"workspace\":");
        assertThat(switchTo(admin, "Travel").statusCode()).isEqualTo(200);
        assertThat(as(admin, "GET", "/api/v1/lists").statusCode()).isEqualTo(200);

        // With no workspace at all, the shared parts still work but no workspace data.
        set = client.send("PUT", "/api/v1/users/" + memberId + "/workspaces", owner, "{\"workspaceIds\":[]}");
        assertThat(set.statusCode()).isEqualTo(200);
        String fresh = fixture.signIn(MEMBER, PASSWORD);
        assertThat(client.me(fresh).body()).contains("\"workspaces\":[]").doesNotContain("\"workspace\":");
        assertThat(as(fresh, "GET", "/api/v1/lists").body()).contains("WORKSPACE_REQUIRED");
        assertThat(as(fresh, "GET", "/api/v1/dashboard/summary").statusCode()).isEqualTo(200);

        // The Owner always has every workspace: it can't be narrowed.
        String ownerId = users.findByEmail(OWNER).orElseThrow().getPublicId().toString();
        assertThat(client.send("PUT", "/api/v1/users/" + ownerId + "/workspaces", owner,
                "{\"workspaceIds\":[]}").statusCode()).isEqualTo(400);
        assertThat(get("/api/v1/users/" + ownerId + "/workspaces").body()).contains("Loans", "Travel",
                "Web services");
    }

    @Test
    void signInWithTwoFactorWorksForAnAdminWithZeroOneOrSeveralWorkspaces() throws Exception {
        long memberId = users.findByEmail(MEMBER).orElseThrow().getId();
        String memberPublic = users.findByEmail(MEMBER).orElseThrow().getPublicId().toString();
        permissions.replace(memberId, java.util.Set.of(ca.nordencapital.masterdb.auth.permission.Permission
                .parse("LISTS:VIEW")), null);

        // Zero: signed in, no workspace, an empty choice.
        String none = fixture.signIn(MEMBER, PASSWORD);
        assertThat(client.me(none).body()).contains("\"workspaces\":[]").doesNotContain("\"workspace\":");

        // One: straight into it.
        client.send("PUT", "/api/v1/users/" + memberPublic + "/workspaces", owner,
                "{\"workspaceIds\":[\"" + ws("Travel") + "\"]}");
        String one = fixture.signIn(MEMBER, PASSWORD);
        assertThat(client.me(one).body()).contains("\"workspace\":{\"publicId\":\"" + ws("Travel") + "\"");
        assertThat(as(one, "GET", "/api/v1/lists").statusCode()).isEqualTo(200);

        // Several: starts in the first (by order) until one is chosen, then in the last one used.
        HttpResponse<String> set = client.send("PUT", "/api/v1/users/" + memberPublic + "/workspaces", owner,
                "{\"workspaceIds\":[\"" + ws("Web services") + "\",\"" + ws("Loans") + "\"]}");
        assertThat(set.body()).containsSubsequence("\"Loans\"", "\"Web services\"").doesNotContain("Travel");
        String several = fixture.signIn(MEMBER, PASSWORD);
        assertThat(client.me(several).body())
                .contains("\"workspace\":{\"publicId\":\"" + ws("Loans") + "\"")
                .containsSubsequence("\"workspaces\":[", "\"Loans\"", "\"Web services\"").doesNotContain("Travel");
        assertThat(switchTo(several, "Web services").statusCode()).isEqualTo(200);
        String next = fixture.signIn(MEMBER, PASSWORD);
        assertThat(client.me(next).body())
                .contains("\"workspace\":{\"publicId\":\"" + ws("Web services") + "\"");
        assertThat(as(next, "GET", "/api/v1/lists").statusCode()).isEqualTo(200);

        // The Owner signs in with 2FA into its last workspace too.
        switchTo(owner, "Travel");
        assertThat(client.me(fixture.signIn(OWNER, PASSWORD)).body())
                .contains("\"workspace\":{\"publicId\":\"" + ws("Travel") + "\"");
    }

    @Test
    void anAdminOnlyGetsTheModulesItWasGiven() throws Exception {
        String admin = member("LISTS:VIEW");
        assertThat(client.me(admin).body()).contains("\"permissions\":[\"LISTS:VIEW\"]");
        assertThat(as(admin, "GET", "/api/v1/lists").statusCode()).isEqualTo(200);
        for (String[] call : new String[][] {
                {"POST", "/api/v1/lists"},
                {"GET", "/api/v1/validation/jobs"},
                {"GET", "/api/v1/validation/checks"},
                {"GET", "/api/v1/servers"},
                {"GET", "/api/v1/dns/domains"},
                {"GET", "/api/v1/users"},
                {"GET", "/api/v1/dashboard/summary"},
                {"GET", "/api/v1/activity"},
                {"GET", "/api/v1/backups"}}) {
            assertThat(as(admin, call[0], call[1]).statusCode()).as(call[0] + " " + call[1]).isEqualTo(403);
        }
    }

    // ---- what stays apart, what is shared ----------------------------------------------

    @Test
    void dataFromOneWorkspaceNeverAppearsInAnother() throws Exception {
        String loansList = seedList("Loans leads", "Banks", "CA", 0, null, null, "a@loans.test");
        String travelList = seedList("Travel leads", "Hotels", "FR", 0, null, null, "b@travel.test");
        moveList(travelList, "Travel");
        String loansJob = job("LoansJob", "Loans");
        String travelJob = job("TravelJob", "Travel");
        check("one@loans.test", "Loans");
        String travelCheck = check("two@travel.test", "Travel");

        // In Loans (where the Owner starts).
        assertThat(get("/api/v1/lists").body()).contains("Loans leads").doesNotContain("Travel leads");
        assertThat(get("/api/v1/lists/facets").body()).contains("Banks").doesNotContain("Hotels");
        assertThat(get("/api/v1/validation/jobs").body()).contains("LoansJob").doesNotContain("TravelJob");
        assertThat(get("/api/v1/validation/status").body()).contains("\"addresses\":1,\"jobs\":1");
        assertThat(get("/api/v1/validation/status/emails").body()).contains("loansjob@jobs.test")
                .doesNotContain("traveljob@jobs.test");
        assertThat(get("/api/v1/validation/checks").body()).contains("one@loans.test")
                .doesNotContain("two@travel.test");
        assertThat(get("/api/v1/dashboard/summary").body()).contains("\"name\":\"Loans\",\"lists\":1,"
                + "\"listAddresses\":1,\"validationJobs\":1");
        // The Owner may use Travel: its rows are "not here" (404), not forbidden.
        HttpResponse<String> elsewhere = get("/api/v1/lists/" + travelList);
        assertThat(elsewhere.statusCode()).isEqualTo(404);
        assertThat(elsewhere.body()).contains("another workspace").doesNotContain("Travel leads");
        assertThat(get("/api/v1/validation/jobs/" + travelJob).statusCode()).isEqualTo(404);
        assertThat(get("/api/v1/validation/checks/" + travelCheck).statusCode()).isEqualTo(404);
        HttpResponse<String> bulk = post("/api/v1/validation/jobs/delete", "{\"ids\":[\"" + travelJob + "\"]}");
        assertThat(bulk.body()).contains("\"deleted\":0", "\"notFound\":[\"" + travelJob + "\"]");

        // Switched to Travel: the other way round.
        HttpResponse<String> switched = switchTo(owner, "Travel");
        assertThat(switched.statusCode()).as(switched.body()).isEqualTo(200);
        assertThat(get("/api/v1/lists").body()).contains("Travel leads").doesNotContain("Loans leads");
        assertThat(get("/api/v1/lists/facets").body()).contains("Hotels").doesNotContain("Banks");
        assertThat(get("/api/v1/validation/jobs").body()).contains("TravelJob").doesNotContain("LoansJob");
        assertThat(get("/api/v1/validation/status/emails").body()).contains("traveljob@jobs.test")
                .doesNotContain("loansjob@jobs.test");
        assertThat(get("/api/v1/validation/checks").body()).contains("two@travel.test")
                .doesNotContain("one@loans.test");
        assertThat(get("/api/v1/lists/" + loansList).statusCode()).isEqualTo(404);
        assertThat(get("/api/v1/validation/jobs/" + loansJob).statusCode()).isEqualTo(404);
        assertThat(get("/api/v1/validation/jobs/" + travelJob).statusCode()).isEqualTo(200);

        // Web services is empty.
        switchTo(owner, "Web services");
        assertThat(get("/api/v1/lists").body()).contains("\"totalItems\":0");
        assertThat(get("/api/v1/validation/jobs").body()).contains("\"totalItems\":0");
        assertThat(get("/api/v1/dashboard/summary").body()).contains("\"name\":\"Web services\",\"lists\":0,");

        // The switch is remembered: the next sign-in starts in Web services, and the log says where things happened.
        String again = fixture.signIn(OWNER, PASSWORD);
        assertThat(client.me(again).body()).contains("\"workspace\":{\"publicId\":\"" + ws("Web services") + "\"");
        assertThat(jdbc.queryForList("select workspace_name from activity_log where action = 'WORKSPACE_SWITCHED' "
                + "order by id", String.class)).containsExactly("Travel", "Web services");
    }

    @Test
    void theSameEmailInTwoWorkspacesIsOneContact() throws Exception {
        // Lists add no contacts: the address is a contact (by hand) in both businesses first.
        jdbc.update("insert into contacts (email, domain) values ('shared.person@example.com', 'example.com'), "
                + "('only@loans.test', 'loans.test'), ('only@travel.test', 'travel.test')");
        String loans = importAndWait(upload("Loans file", "email\nShared.Person@Example.com\nonly@loans.test\n",
                ""), null);
        assertThat(loans).contains("\"status\":\"READY\"");
        assertThat(switchTo(owner, "Travel").statusCode()).isEqualTo(200);
        String travelId = upload("Travel file", "email\nshared.person@example.com\nonly@travel.test\n", "");
        // "Already in other lists" only counts this workspace's lists: the Loans list is not mentioned.
        assertThat(importAndWait(travelId, null)).contains("\"status\":\"READY\"", "\"inOtherLists\":0");

        assertThat(jdbc.queryForObject("select count(*) from contacts where email = 'shared.person@example.com'",
                Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from contacts", Integer.class)).isEqualTo(3);
        assertThat(jdbc.queryForList("select w.name from list_members m join lists l on l.id = m.list_id join "
                + "workspaces w on w.id = l.workspace_id join contacts c on c.id = m.contact_id where c.email = "
                + "'shared.person@example.com' order by w.sort_order", String.class))
                .containsExactly("Loans", "Travel");
        // Each list lives in the workspace it was added in; the activity log says which.
        for (String action : List.of("LIST_CREATED", "LIST_UPLOADED", "LIST_IMPORTED")) {
            assertThat(jdbc.queryForList("select workspace_name from activity_log where action = ? order by id",
                    String.class, action)).as(action).containsExactly("Loans", "Travel");
        }
    }

    // ---- the migration ---------------------------------------------------------------

    @Test
    void theMigrationPutsExistingDataInLoansAndKeepsAdminsTheirAccess() {
        String schema = "m1_v24_check";
        try {
            Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema)
                    .locations("classpath:db/migration").target("23").cleanDisabled(false).load().migrate();
            String s = schema + ".";
            jdbc.update("insert into " + s + "users (email, full_name, status, is_owner, password_hash) values "
                    + "('o@example.com', 'O', 'ACTIVE', true, 'x'), ('a@example.com', 'A', 'ACTIVE', false, 'x')");
            jdbc.update("insert into " + s + "lists (name, remove_duplicates, source, source_name, status, created_at, "
                    + "updated_at) values ('Old list', false, 'FILE', 'old.csv', 'READY', now(), now())");
            jdbc.update("insert into " + s + "validation_jobs (name, status, total, pending, created_at, started_at, "
                    + "updated_at) values ('Old job', 'COMPLETED', 0, 0, now(), now(), now())");
            jdbc.update("insert into " + s + "validation_checks (email, domain, server_name, server_ip, helo_host, "
                    + "mail_from, category, reason, duration_ms, created_at) values ('x@old.test', 'old.test', 'p', "
                    + "'127.0.0.1', 'h', 'm@h', 'VALID', 'ok', 1, now())");

            Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema)
                    .locations("classpath:db/migration").load().migrate();

            assertThat(jdbc.queryForList("select name from " + s + "workspaces order by sort_order", String.class))
                    .containsExactly("Loans", "Travel", "Web services");
            for (String table : List.of("lists", "validation_jobs", "validation_checks")) {
                assertThat(jdbc.queryForList("select w.name from " + s + table + " t join " + s + "workspaces w on "
                        + "w.id = t.workspace_id", String.class)).as(table).containsExactly("Loans");
            }
            assertThat(jdbc.queryForList("select u.email || ' ' || w.name from " + s + "user_workspaces uw join " + s
                    + "users u on u.id = uw.user_id join " + s + "workspaces w on w.id = uw.workspace_id",
                    String.class)).containsExactly("a@example.com Loans");
        } finally {
            jdbc.execute("drop schema if exists " + schema + " cascade");
        }
    }
}
