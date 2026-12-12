package ca.nordencapital.masterdb.auth.login;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Module 2, brands: each workspace has its own; add, edit, archive and
 * restore; a name once per workspace, a domain once anywhere; who may do
 * what; a workspace with brands can't be deleted. Made-up names and domains
 * (*.test) only.
 */
class BrandFlowTest extends ListFlowTestBase {

    @AfterEach
    void resetWorkspaces() {
        cleanLists();
        jdbc.update("delete from workspaces where sort_order > 3");
    }

    String ws(String name) {
        return jdbc.queryForObject("select public_id::text from workspaces where name = ?", String.class, name);
    }

    HttpResponse<String> switchTo(String token, String name) throws Exception {
        return client.send("POST", "/api/v1/workspaces/current", token, "{\"workspaceId\":\"" + ws(name) + "\"}");
    }

    String brand(String token, String body) throws Exception {
        HttpResponse<String> res = client.send("POST", "/api/v1/brands", token, body);
        assertThat(res.statusCode()).as(res.body()).isEqualTo(201);
        return id(res.body());
    }

    @Test
    void theOwnerAddsEditsArchivesAndRestoresBrands() throws Exception {
        String id = brand(owner, "{\"name\":\"  Quick   Loans \",\"domain\":\"https://www.QuickLoans.test/apply\","
                + "\"sendingDomain\":\"mail.quickloans.test\",\"language\":\"fr\"}");
        HttpResponse<String> one = get("/api/v1/brands/" + id);
        assertThat(one.body()).contains("\"name\":\"Quick Loans\"", "\"domain\":\"quickloans.test\"",
                "\"sendingDomain\":\"mail.quickloans.test\"", "\"timeZone\":\"America/Toronto\"", "\"language\":\"fr\"",
                "\"archived\":false", "\"contacts\":0", "\"lists\":0");

        // A name once per workspace (any case), a domain once.
        assertThat(post("/api/v1/brands", "{\"name\":\"quick loans\"}").body()).contains("VALIDATION_FAILED",
                "another brand of this workspace already has this name");
        assertThat(post("/api/v1/brands", "{\"name\":\"Other\",\"domain\":\"quickloans.test\"}").body())
                .contains("another brand already uses this domain");
        assertThat(post("/api/v1/brands", "{\"name\":\"Other\",\"timeZone\":\"Mars/Base\"}").body())
                .contains("timeZone");
        assertThat(post("/api/v1/brands", "{\"name\":\"Other\",\"language\":\"de\"}").body()).contains("en or fr");
        assertThat(post("/api/v1/brands", "{\"name\":\"Other\",\"domain\":\"not a domain\"}").body())
                .contains("is not a domain name");

        HttpResponse<String> edited = client.send("PUT", "/api/v1/brands/" + id, owner,
                "{\"name\":\"Quick Loans CA\",\"domain\":\"quickloans.test\",\"timeZone\":\"America/Vancouver\"}");
        assertThat(edited.statusCode()).as(edited.body()).isEqualTo(200);
        assertThat(edited.body()).contains("\"name\":\"Quick Loans CA\"", "\"timeZone\":\"America/Vancouver\"",
                "\"language\":\"fr\"").doesNotContain("sendingDomain");
        assertThat(jdbc.queryForObject("select details::text from activity_log where action = 'BRAND_UPDATED'",
                String.class)).contains("Quick Loans → Quick Loans CA", "mail.quickloans.test → —");

        String second = brand(owner, "{\"name\":\"Easy Cash\"}");
        assertThat(client.send("POST", "/api/v1/brands/" + second + "/archive", owner, null).body())
                .contains("\"archived\":true");
        assertThat(get("/api/v1/brands").body()).contains("Quick Loans CA").doesNotContain("Easy Cash");
        assertThat(get("/api/v1/brands?archived=true").body()).containsSubsequence("Quick Loans CA", "Easy Cash");
        assertThat(get("/api/v1/brands/options").body()).containsSubsequence("\"name\":\"Quick Loans CA\","
                + "\"archived\":false", "\"name\":\"Easy Cash\",\"archived\":true");
        // An archived brand can't take an import.
        String imp = uploadImport(owner, "leads.csv", "lee@brand.test\n");
        HttpResponse<String> refused = post("/api/v1/contacts/imports/" + imp + "/map", "{\"columns\":{\"EMAIL\":0},"
                + "\"defaultBrandId\":\"" + second + "\"}");
        assertThat(refused.statusCode()).isEqualTo(409);
        assertThat(refused.body()).contains("\"code\":\"BRAND_ARCHIVED\"");
        assertThat(client.send("POST", "/api/v1/brands/" + second + "/restore", owner, null).body())
                .contains("\"archived\":false");
        assertThat(jdbc.queryForList("select action from activity_log where action like 'BRAND_%' order by id",
                String.class)).containsExactly("BRAND_CREATED", "BRAND_UPDATED", "BRAND_CREATED", "BRAND_ARCHIVED",
                "BRAND_RESTORED");
    }

    @Test
    void brandsBelongToOneWorkspaceButADomainIsUsedOnceEverywhere() throws Exception {
        String loans = brand(owner, "{\"name\":\"Quick Loans\",\"domain\":\"quick.test\"}");
        assertThat(switchTo(owner, "Travel").statusCode()).isEqualTo(200);
        // Same name in another business is fine; the same domain is not.
        String travel = brand(owner, "{\"name\":\"Quick Loans\"}");
        assertThat(post("/api/v1/brands", "{\"name\":\"Trips\",\"domain\":\"quick.test\"}").body())
                .contains("another brand already uses this domain");
        assertThat(get("/api/v1/brands").body()).contains(travel).doesNotContain(loans);
        HttpResponse<String> other = get("/api/v1/brands/" + loans);
        assertThat(other.statusCode()).isEqualTo(404);
        assertThat(other.body()).contains("switch to it");
        assertThat(jdbc.queryForObject("select count(*) from brands", Integer.class)).isEqualTo(2);

        // A workspace with brands can't be deleted (brands are never deleted).
        String extra = id(post("/api/v1/workspaces", "{\"name\":\"Insurance\"}").body());
        assertThat(switchTo(owner, "Insurance").statusCode()).isEqualTo(200);
        brand(owner, "{\"name\":\"Cover\"}");
        HttpResponse<String> refused = client.send("DELETE", "/api/v1/workspaces/" + extra, owner, null);
        assertThat(refused.statusCode()).isEqualTo(409);
        assertThat(refused.body()).contains("WORKSPACE_IN_USE", "1 brands");
        assertThat(get("/api/v1/workspaces").body()).contains("\"brands\":1");
    }

    @Test
    void anAdminNeedsTheBrandsPermissionButEveryoneSeesTheChoices() throws Exception {
        String id = brand(owner, "{\"name\":\"Quick Loans\"}");
        String none = member();
        assertThat(client.send("GET", "/api/v1/brands", none, null).statusCode()).isEqualTo(403);
        assertThat(client.send("GET", "/api/v1/brands/" + id, none, null).statusCode()).isEqualTo(403);
        // The pickers (Add list, Contacts) only need the workspace.
        assertThat(client.send("GET", "/api/v1/brands/options", none, null).body()).contains("Quick Loans");

        String viewer = member("BRANDS:VIEW");
        assertThat(client.send("GET", "/api/v1/brands", viewer, null).statusCode()).isEqualTo(200);
        assertThat(client.send("POST", "/api/v1/brands", viewer, "{\"name\":\"X\"}").statusCode()).isEqualTo(403);
        assertThat(client.send("PUT", "/api/v1/brands/" + id, viewer, "{\"name\":\"X\"}").statusCode())
                .isEqualTo(403);
        assertThat(client.send("POST", "/api/v1/brands/" + id + "/archive", viewer, null).statusCode())
                .isEqualTo(403);

        String editor = member("BRANDS:CREATE", "BRANDS:EDIT");
        assertThat(client.send("POST", "/api/v1/brands", editor, "{\"name\":\"Easy Cash\"}").statusCode())
                .isEqualTo(201);
        assertThat(client.send("POST", "/api/v1/brands/" + id + "/archive", editor, null).statusCode())
                .isEqualTo(200);
        assertThat(get("/api/v1/permissions/catalogue").body()).contains("\"BRANDS\"");
    }
}
