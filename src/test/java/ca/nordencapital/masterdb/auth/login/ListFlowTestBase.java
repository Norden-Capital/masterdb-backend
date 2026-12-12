package ca.nordencapital.masterdb.auth.login;

import ca.nordencapital.testsupport.FakeDriveServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.context.annotation.Import;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Shared set-up of the List management tests: the DNS test users (Owner,
 * member without permissions) and helpers that put a ready list straight into
 * the database. Only made-up addresses at example.invalid / *.test.
 */
@Import(FakeDriveServer.Config.class)
abstract class ListFlowTestBase extends DnsFlowTestBase {

    static final FakeDriveServer DRIVE = FakeDriveServer.SHARED;
    static final int CHUNK = 64 * 1024;
    private final HttpClient raw = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @BeforeEach
    void setUpLists() {
        cleanLists();
        DRIVE.reset();
    }

    @AfterEach
    void tearDownLists() {
        cleanLists();
    }

    void cleanLists() {
        cleanLists(jdbc);
    }

    static void cleanLists(org.springframework.jdbc.core.JdbcTemplate jdbc) {
        jdbc.update("update validation_jobs set status = 'STOPPED'");
        jdbc.update("delete from validation_jobs");
        jdbc.update("delete from list_import_rows");
        jdbc.update("update validation_recheck set enabled = false, daily_cap = 500, last_run_at = null, "
                + "last_queued = null, last_message = null where id = 1");
        // Consent history refuses row deletes (V27 trigger); TRUNCATE skips row triggers.
        jdbc.update("truncate consent_records, consent_wordings, suppressions");
        jdbc.update("truncate audience_export_members, audience_exports, sending_rules, segment_versions, segments, "
                + "contact_tags, tags");
        jdbc.update("delete from lists");
        jdbc.update("delete from contacts");
        jdbc.update("delete from erased_emails");
        jdbc.update("delete from brands");
    }

    /**
     * A READY list with these addresses (and, when {@code columns} is given, each
     * row's cells from {@code rows}), split into parts of {@code split}.
     */
    String seedList(String name, String esp, String country, int split, List<String> columns, List<List<String>> rows,
            String... emails) {
        return seed(jdbc, Timestamp.from(clock.instant()), name, esp, country, split, columns, rows, emails);
    }

    static String seed(org.springframework.jdbc.core.JdbcTemplate jdbc, Timestamp now, String name, String esp,
            String country, int split, List<String> columns, List<List<String>> rows, String... emails) {
        UUID publicId = UUID.randomUUID();
        int size = split > 0 ? split : Math.max(1, emails.length);
        int parts = emails.length == 0 ? 0 : (emails.length + size - 1) / size;
        Long id = jdbc.queryForObject("insert into lists (public_id, name, esp, country, vertical, remove_duplicates, "
                + "split_size, source, source_name, status, records, parts, total_lines, columns, email_column, "
                + "has_header, delimiter, imported_at, created_at, updated_at, workspace_id) values (?,?,?,?,'',false,?,"
                + "'FILE',?,'READY',?,?,?,?::jsonb,0,?,',',?,?,?," + LOANS + ") returning id", Long.class, publicId,
                name, esp, country, split, name + ".csv", emails.length, parts, emails.length,
                columns == null ? null : json(columns), columns != null, now, now, now);
        for (int i = 0; i < emails.length; i++) {
            String norm = emails[i].toLowerCase();
            jdbc.update("insert into contacts (email, domain) values (?, ?) on conflict do nothing", norm,
                    norm.substring(norm.indexOf('@') + 1));
            Long contact = jdbc.queryForObject("select id from contacts where email = ?", Long.class, norm);
            jdbc.update("insert into list_members (list_id, seq, part_no, contact_id, email, fields) values "
                    + "(?,?,?,?,?,?::jsonb)", id, i + 1, i / size + 1, contact, emails[i],
                    rows == null ? null : json(rows.get(i)));
        }
        for (int p = 1; p <= parts; p++) {
            int first = (p - 1) * size + 1;
            int last = Math.min(emails.length, p * size);
            jdbc.update("insert into list_parts (list_id, part_no, records, first_seq, last_seq) values (?,?,?,?,?)", id,
                    p, last - first + 1, first, last);
        }
        return publicId.toString();
    }

    String seedList(String name, String... emails) {
        return seedList(name, "", "", 0, null, null, emails);
    }

    static String json(List<String> values) {
        StringBuilder b = new StringBuilder("[");
        for (String v : values) {
            if (b.length() > 1) {
                b.append(',');
            }
            b.append('"').append(v.replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
        }
        return b.append(']').toString();
    }

    // ---- upload helpers ----------------------------------------------------------

    /** POST /api/v1/lists for a file; {@code extra} = more JSON fields (",\"splitBy\":2"). */
    HttpResponse<String> create(String name, String fileName, long size, String extra) throws Exception {
        return post("/api/v1/lists", "{\"name\":\"" + name + "\",\"source\":\"FILE\",\"fileName\":\"" + fileName
                + "\",\"fileSize\":" + size + extra + "}");
    }

    /** PUT one chunk (raw bytes) as the Owner. */
    HttpResponse<String> chunk(String id, long offset, byte[] bytes) throws Exception {
        return chunk(owner, id, offset, bytes);
    }

    HttpResponse<String> chunk(String token, String id, long offset, byte[] bytes) throws Exception {
        return raw.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/lists/" + id
                        + "/upload?offset=" + offset)).header("Cookie", "md_session=" + token)
                .header("Content-Type", "application/octet-stream")
                .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes)).build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Creates the list and sends the whole file in 64 KB chunks; returns its id (status MAPPING). */
    String upload(String name, String content, String extra) throws Exception {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> created = create(name, name + ".csv", bytes.length, extra);
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        String id = id(created.body());
        for (int off = 0; off < bytes.length; off += CHUNK) {
            HttpResponse<String> res = chunk(id, off, Arrays.copyOfRange(bytes, off, Math.min(bytes.length,
                    off + CHUNK)));
            assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
        }
        return id;
    }

    /** Starts the import with this body (null = the guess) and waits for READY or FAILED. */
    String importAndWait(String id, String body) throws Exception {
        HttpResponse<String> started = post("/api/v1/lists/" + id + "/import", body);
        assertThat(started.statusCode()).as(started.body()).isEqualTo(200);
        return waitFor(id, "\"status\":\"READY\"", "\"status\":\"FAILED\"");
    }

    /**
     * Polls the list until its body contains one of the texts (30 s at most; a passing test returns as soon as the
     * text shows). Imports here run in 3-row test chunks, one transaction each, so keep test files to a few
     * thousand rows: with so many tiny chunks the planner's statistics lag behind the growing tables and each
     * chunk may scan them, which made a 7,000-row file take 9 to 50 s depending on when autovacuum ran.
     */
    String waitFor(String id, String... texts) throws Exception {
        Instant end = Instant.now().plus(Duration.ofSeconds(30));
        String body = get("/api/v1/lists/" + id).body();
        while (Arrays.stream(texts).noneMatch(body::contains) && Instant.now().isBefore(end)) {
            Thread.sleep(50);
            body = get("/api/v1/lists/" + id).body();
        }
        assertThat(body).containsAnyOf(texts);
        return body;
    }

    // ---- contacts import helpers (Contacts → Import) ------------------------------------------------

    /** Starts a contacts import of this file and sends it in 64 KB chunks; returns its id (status MAPPING). */
    String uploadImport(String token, String fileName, String content) throws Exception {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> created = client.send("POST", "/api/v1/contacts/imports", token, "{\"source\":\"FILE\","
                + "\"fileName\":\"" + fileName + "\",\"fileSize\":" + bytes.length + "}");
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        String id = id(created.body());
        for (int off = 0; off < bytes.length; off += CHUNK) {
            HttpResponse<String> res = raw.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port
                            + "/api/v1/contacts/imports/" + id + "/upload?offset=" + off))
                    .header("Cookie", "md_session=" + token).header("Content-Type", "application/octet-stream")
                    .PUT(HttpRequest.BodyPublishers.ofByteArray(Arrays.copyOfRange(bytes, off, Math.min(bytes.length,
                            off + CHUNK)))).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
        }
        return id;
    }

    /** Maps the columns ({@code mapping}: the body of POST …/map) and waits for REVIEW (or FAILED). */
    String mapImport(String token, String id, String mapping) throws Exception {
        HttpResponse<String> res = client.send("POST", "/api/v1/contacts/imports/" + id + "/map", token, mapping);
        assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
        return waitForImport(token, id, "\"status\":\"REVIEW\"", "\"status\":\"FAILED\"");
    }

    /** "Import N contacts" and wait for READY (or FAILED). */
    String commitImport(String token, String id) throws Exception {
        HttpResponse<String> res = client.send("POST", "/api/v1/contacts/imports/" + id + "/commit", token, null);
        assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
        return waitForImport(token, id, "\"status\":\"READY\"", "\"status\":\"FAILED\"");
    }

    String waitForImport(String token, String id, String... texts) throws Exception {
        Instant end = Instant.now().plus(Duration.ofSeconds(30));
        String body = client.send("GET", "/api/v1/contacts/imports/" + id, token, null).body();
        while (Arrays.stream(texts).noneMatch(body::contains) && Instant.now().isBefore(end)) {
            Thread.sleep(50);
            body = client.send("GET", "/api/v1/contacts/imports/" + id, token, null).body();
        }
        assertThat(body).containsAnyOf(texts);
        return body;
    }

    /**
     * Imports a one-column file of addresses as contacts of this brand (as the Owner), held rows left held;
     * returns the import id (READY).
     */
    String importContacts(String fileName, String brand, String... emails) throws Exception {
        String id = uploadImport(owner, fileName, String.join("\n", emails) + "\n");
        assertThat(mapImport(owner, id, "{\"hasHeader\":false,\"columns\":{\"EMAIL\":0},\"defaultBrandId\":\""
                + brand + "\"}")).contains("\"status\":\"REVIEW\"");
        assertThat(commitImport(owner, id)).contains("\"status\":\"READY\"");
        return id;
    }

    List<String> emails(String id) {
        return jdbc.queryForList("select m.email from list_members m join lists l on l.id = m.list_id where "
                + "l.public_id = ?::uuid order by m.seq", String.class, id);
    }
}
