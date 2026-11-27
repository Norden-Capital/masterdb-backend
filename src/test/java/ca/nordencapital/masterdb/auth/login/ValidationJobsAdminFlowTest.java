package ca.nordencapital.masterdb.auth.login;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

/** Results page: search jobs by name, list or id, and delete several at once (running ones are skipped). */
class ValidationJobsAdminFlowTest extends ValidationFlowTestBase {

    @AfterEach
    void cleanLists() {
        jdbc.update("delete from validation_jobs");
        jdbc.update("delete from lists");
    }

    /** A job row as the runner leaves it (no worker is started); returns its public id. */
    String job(String name, String status, Long listId) {
        return jdbc.queryForObject("insert into validation_jobs (name, source, status, total, pending, valid, list_id, "
                + "created_at, started_at, updated_at, workspace_id) values (?, ?, ?, 1, 0, 1, ?, now(), now(), now(), "
                + LOANS + ") "
                + "returning public_id::text", String.class, name, listId == null ? "PASTE" : "LIST", status, listId);
    }

    long list(String name) {
        return jdbc.queryForObject("insert into lists (name, remove_duplicates, source, source_name, status, "
                + "created_at, updated_at, workspace_id) values (?, true, 'FILE', 'leads.csv', 'READY', now(), now(), "
                + LOANS + ") returning id",
                Long.class, name);
    }

    @Test
    void searchMatchesJobNameListNameAndIdInAnyCase() throws Exception {
        String march = job("March Leads", "COMPLETED", null);
        String fromList = job("Run 7", "COMPLETED", list("Toronto Dentists"));
        String other = job("Other", "STOPPED", null);

        assertThat(get("/api/v1/validation/jobs?q=march%20leads").body()).contains("\"totalItems\":1", march);
        assertThat(get("/api/v1/validation/jobs?q=DENTISTS").body()).contains("\"totalItems\":1", fromList);
        assertThat(get("/api/v1/validation/jobs?q=" + other.substring(0, 8)).body()).contains(other);
        assertThat(get("/api/v1/validation/jobs?q=100%25").body()).contains("\"totalItems\":0");
        // Combined with the status filter and paging.
        assertThat(get("/api/v1/validation/jobs?q=r&status=STOPPED").body()).contains("\"totalItems\":1", other)
                .doesNotContain(march);
        assertThat(get("/api/v1/validation/jobs?q=r&size=1").body()).contains("\"totalItems\":3", "\"totalPages\":3");
    }

    @Test
    void bulkDeleteRemovesFinishedJobsAndSkipsRunningOnes() throws Exception {
        String done = job("Done", "COMPLETED", null);
        String stopped = job("Stopped", "STOPPED", null);
        String running = job("Busy", "RUNNING", null);
        String preparing = job("Copying", "PREPARING", null);
        jdbc.update("insert into validation_job_emails (job_id, seq, email, category) select id, 1, 'a@other.test', "
                + "'VALID' from validation_jobs where public_id::text = ?", done);

        HttpResponse<String> res = post("/api/v1/validation/jobs/delete", "{\"ids\":[\"" + done + "\",\"" + stopped
                + "\",\"" + running + "\",\"" + preparing + "\",\"00000000-0000-0000-0000-000000000001\"]}");
        assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
        assertThat(res.body()).contains("\"deleted\":2", "\"name\":\"Busy\"", "stop it first", "\"name\":\"Copying\"",
                "still preparing", "00000000-0000-0000-0000-000000000001");
        assertThat(jdbc.queryForList("select name from validation_jobs order by name", String.class))
                .containsExactly("Busy", "Copying");
        assertThat(jdbc.queryForObject("select count(*) from validation_job_emails", Integer.class)).isZero();
        assertThat(get("/api/v1/validation/jobs/" + done + "/export?category=VALID").statusCode()).isEqualTo(404);
        assertThat(jdbc.queryForList("select target_label from activity_log where action = 'VALIDATION_JOB_DELETED' "
                + "order by target_label", String.class)).containsExactly("Done", "Stopped");

        assertThat(post("/api/v1/validation/jobs/delete", "{\"ids\":[]}").statusCode()).isEqualTo(400);
    }

    @Test
    void bulkDeleteNeedsTheDeletePermission() throws Exception {
        String done = job("Done", "COMPLETED", null);
        String runner = member("VALIDATION:RUN", "VALIDATION:EXPORT");
        assertThat(client.send("POST", "/api/v1/validation/jobs/delete", runner, "{\"ids\":[\"" + done + "\"]}")
                .statusCode()).isEqualTo(403);
        assertThat(client.send("GET", "/api/v1/validation/jobs?q=done", runner, null).statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForObject("select count(*) from validation_jobs", Integer.class)).isEqualTo(1);
    }
}
