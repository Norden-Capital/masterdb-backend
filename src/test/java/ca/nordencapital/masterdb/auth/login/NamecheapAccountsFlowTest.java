package ca.nordencapital.masterdb.auth.login;

import ca.nordencapital.testsupport.NamecheapStub;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import javax.sql.DataSource;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Several Namecheap accounts (2026-11-10): add/edit/delete/test per account,
 * import from each, every DNS call goes through the domain's own account,
 * and an account in use can't be deleted. Fake Namecheap only.
 *
 * <p>The base class saves the first account ("Namecheap", testuser) through the old single-account call.
 */
@ExtendWith(OutputCaptureExtension.class)
class NamecheapAccountsFlowTest extends DnsFlowTestBase {

    static final String ACCOUNTS = "/api/v1/dns/namecheap/accounts";
    static final String KEY2 = "FAKEKEYtest3333fake4444nope5555";
    static final String KEY_B64 = DnsRecordFlowTest.KEY_B64;

    @Autowired
    DataSource dataSource;

    String first;
    String second;

    @BeforeEach
    void twoAccounts() throws Exception {
        // Each fake account lists its own domains; records come from the same fake zone shape.
        NamecheapStub.answer("namecheap.domains.getList", p -> NamecheapStub.fixture(
                "seconduser".equals(p.get("ApiUser")) ? "getList-second" : "getList-ok"));
        NamecheapStub.answer("namecheap.domains.dns.getHosts", p -> NamecheapStub.fixture("getHosts-ok")
                .replace("example-one.com", p.get("SLD") + "." + p.get("TLD")));
        NamecheapStub.answer("namecheap.domains.dns.setHosts", "setHosts-ok");
        first = id(get(ACCOUNTS).body());
        HttpResponse<String> res = post(ACCOUNTS, "{\"label\":\"Second\",\"apiUser\":\"seconduser\",\"apiKey\":\""
                + KEY2 + "\",\"clientIp\":\"198.51.100.20\",\"environment\":\"sandbox\"}");
        assertThat(res.statusCode()).as(res.body()).isEqualTo(201);
        second = id(res.body());
    }

    @Test
    void accountsAreListedWithoutKeysAndChecked(CapturedOutput output) throws Exception {
        String list = get(ACCOUNTS).body();
        assertThat(list).contains("\"label\":\"Namecheap\"", "\"label\":\"Second\"", "\"apiKeySet\":true",
                "\"clientIp\":\"203.0.113.10\",\"customClientIp\":false,\"environment\":\"production\"",
                "\"clientIp\":\"198.51.100.20\",\"customClientIp\":true,\"environment\":\"sandbox\"")
                .doesNotContain(KEY).doesNotContain(KEY2);
        // Label unique (any case), API user unique per environment, fields checked.
        assertThat(post(ACCOUNTS, "{\"label\":\"SECOND\",\"apiUser\":\"other\",\"apiKey\":\"" + KEY2 + "\"}")
                .body()).contains("\"status\":409", "labelled \\\"SECOND\\\"");
        assertThat(post(ACCOUNTS, "{\"label\":\"Third\",\"apiUser\":\"seconduser\",\"environment\":\"sandbox\","
                + "\"apiKey\":\"" + KEY2 + "\"}").body()).contains("\"status\":409", "already saved for sandbox");
        HttpResponse<String> bad = post(ACCOUNTS, "{\"label\":\"\",\"apiUser\":\"x\",\"clientIp\":\"1.2.3\","
                + "\"environment\":\"staging\"}");
        assertThat(bad.body()).contains("\"field\":\"label\"", "\"field\":\"apiKey\"", "\"field\":\"clientIp\"",
                "\"field\":\"environment\"");
        // Edit keeps the key when blank; a new key is bound to this account.
        HttpResponse<String> edit = client.send("PUT", ACCOUNTS + "/" + second, owner,
                "{\"label\":\"Second account\",\"apiUser\":\"seconduser\",\"apiKey\":\"\",\"clientIp\":\"\","
                        + "\"environment\":\"sandbox\"}");
        assertThat(edit.body()).contains("\"label\":\"Second account\"", "\"customClientIp\":false");
        assertThat(jdbc.queryForObject("select key_context from namecheap_accounts where public_id = ?",
                Integer.class, UUID.fromString(second))).isEqualTo(2);
        assertThat(output.getAll()).doesNotContain(KEY).doesNotContain(KEY2);
        assertThat(String.join("", jdbc.queryForList("select details::text from activity_log", String.class)))
                .doesNotContain(KEY2).contains("\"label\": \"Second account\"");
    }

    @Test
    void testIsPerAccountWithItsOwnEndpointAndClientIp() throws Exception {
        assertThat(post(ACCOUNTS + "/" + second + "/test", null).body()).contains("\"ok\":true", "2 domains");
        Map<String, String> sent = NamecheapStub.requests().getLast();
        assertThat(sent).containsEntry("ApiUser", "seconduser").containsEntry("ApiKey", KEY2)
                .containsEntry("ClientIp", "198.51.100.20").containsEntry("_endpoint", "sandbox");

        NamecheapStub.answer("namecheap.domains.getList", "error-ip-not-whitelisted");
        assertThat(post(ACCOUNTS + "/" + first + "/test", null).body()).contains("\"ok\":false",
                "NAMECHEAP_IP_NOT_WHITELISTED");
        assertThat(NamecheapStub.requests().getLast()).containsEntry("ApiKey", KEY)
                .containsEntry("ClientIp", "203.0.113.10").containsEntry("_endpoint", "production");
        // Each account keeps its own last result.
        assertThat(get(ACCOUNTS + "/" + second).body()).contains("\"lastTest\":{", "\"ok\":true");
        assertThat(get(ACCOUNTS + "/" + first).body()).contains("\"lastTest\":{", "\"ok\":false");
    }

    @Test
    void importFromEachAccountAndWriteThroughTheRightOne() throws Exception {
        // Two accounts: the import has to say which one.
        assertThat(get("/api/v1/dns/namecheap/domains").body()).contains("\"field\":\"accountId\"");
        assertThat(get("/api/v1/dns/namecheap/domains?accountId=" + second).body())
                .contains("second-one.com", "second-two.net").doesNotContain("example-one.com");

        assertThat(post("/api/v1/dns/domains/import", "{\"accountId\":\"" + first
                + "\",\"names\":[\"example-one.com\"]}").statusCode()).isEqualTo(200);
        assertThat(post("/api/v1/dns/domains/import", "{\"accountId\":\"" + second
                + "\",\"names\":[\"second-one.com\"]}").statusCode()).isEqualTo(200);
        // A name of the other account is refused.
        assertThat(post("/api/v1/dns/domains/import", "{\"accountId\":\"" + first
                + "\",\"names\":[\"second-two.net\"]}").body()).contains("not on the Namecheap account Namecheap");

        assertThat(get("/api/v1/dns/domains?account=" + second).body())
                .contains("\"name\":\"second-one.com\"", "\"namecheapAccount\":{\"publicId\":\"" + second
                        + "\",\"label\":\"Second\"}").doesNotContain("example-one.com");

        String b = id(get("/api/v1/dns/domains?q=second-one").body());
        String a = id(get("/api/v1/dns/domains?q=example-one").body());
        for (String domain : List.of(a, b)) {
            client.send("PUT", "/api/v1/dns/domains/" + domain + "/dns-settings", owner,
                    "{\"mailIp\":\"203.0.113.10\",\"dkimPublicKey\":\"" + KEY_B64 + "\"}");
        }
        NamecheapStub.reset();
        twoAccountsAnswers();
        String token = DnsRecordFlowTest.token(get("/api/v1/dns/domains/" + b + "/records/preview").body());
        HttpResponse<String> res = post("/api/v1/dns/domains/" + b + "/records/apply", "{\"token\":\"" + token + "\"}");
        assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
        // Every call for second-one.com (read, write, read back) used the second account.
        assertThat(NamecheapStub.requests()).isNotEmpty().allSatisfy(r -> assertThat(r)
                .containsEntry("ApiUser", "seconduser").containsEntry("ApiKey", KEY2)
                .containsEntry("ClientIp", "198.51.100.20").containsEntry("_endpoint", "sandbox")
                .containsEntry("SLD", "second-one"));
        assertThat(NamecheapStub.requests("namecheap.domains.dns.setHosts")).hasSize(1);

        NamecheapStub.reset();
        twoAccountsAnswers();
        get("/api/v1/dns/domains/" + a + "/records/preview");
        assertThat(NamecheapStub.requests()).singleElement().satisfies(r -> assertThat(r)
                .containsEntry("ApiUser", "testuser").containsEntry("ApiKey", KEY).containsEntry("_endpoint", "production"));
        // Snapshot + restore preview go through it too.
        String snap = id(get("/api/v1/dns/domains/" + b + "/snapshots").body());
        NamecheapStub.reset();
        twoAccountsAnswers();
        assertThat(get("/api/v1/dns/domains/" + b + "/snapshots/" + snap + "/restore-preview").statusCode()).isEqualTo(200);
        assertThat(NamecheapStub.requests()).singleElement().satisfies(r -> assertThat(r).containsEntry("ApiKey", KEY2));
    }

    @Test
    void anAccountInUseCanNotBeDeletedUntilItsDomainsMoveOrUnlink() throws Exception {
        post("/api/v1/dns/domains/import", "{\"accountId\":\"" + second + "\",\"names\":[\"second-one.com\",\"second-two.net\"]}");
        String one = id(get("/api/v1/dns/domains?q=second-one").body());
        String two = id(get("/api/v1/dns/domains?q=second-two").body());

        HttpResponse<String> refused = client.send("DELETE", ACCOUNTS + "/" + second, owner, null);
        assertThat(refused.statusCode()).isEqualTo(409);
        assertThat(refused.body()).contains("\"code\":\"NAMECHEAP_ACCOUNT_IN_USE\"", "2 domains use this account");
        assertThat(get(ACCOUNTS + "/" + second).body()).contains("\"domainCount\":2");

        // Move one to an account that doesn't list it: refused. Unlink it instead.
        HttpResponse<String> wrong = client.send("PUT", "/api/v1/dns/domains/" + one + "/account", owner,
                "{\"accountId\":\"" + first + "\"}");
        assertThat(wrong.statusCode()).isEqualTo(400);
        assertThat(wrong.body()).contains("second-one.com is not on the Namecheap account Namecheap");
        HttpResponse<String> unlinked = client.send("PUT", "/api/v1/dns/domains/" + one + "/account", owner,
                "{\"accountId\":null}");
        assertThat(unlinked.body()).contains("\"source\":\"NAMECHEAP\"").doesNotContain("namecheapAccount");
        // Unlinked: it can't be written.
        client.send("PUT", "/api/v1/dns/domains/" + one + "/dns-settings", owner, "{\"mailIp\":\"203.0.113.10\"}");
        assertThat(get("/api/v1/dns/domains/" + one + "/records/preview").body()).contains("DNS_WRITE_REFUSED",
                "not linked to a Namecheap account");
        assertThat(client.send("DELETE", ACCOUNTS + "/" + second, owner, null).body()).contains("1 domain uses");
        client.send("PUT", "/api/v1/dns/domains/" + two + "/account", owner, "{\"accountId\":null}");
        assertThat(client.send("DELETE", ACCOUNTS + "/" + second, owner, null).statusCode()).isEqualTo(204);
        assertThat(jdbc.queryForList("select action from activity_log where action in "
                        + "('DOMAIN_ACCOUNT_CHANGED', 'NAMECHEAP_ACCOUNT_REMOVED') order by id", String.class))
                .containsExactly("DOMAIN_ACCOUNT_CHANGED", "DOMAIN_ACCOUNT_CHANGED", "NAMECHEAP_ACCOUNT_REMOVED");
    }

    @Test
    void aManualDomainCanBeLinkedLaterToTheAccountItIsOn() throws Exception {
        String manual = addManual("second-two.net");
        assertThat(get("/api/v1/dns/domains/" + manual).body()).doesNotContain("namecheapAccount");
        HttpResponse<String> linked = client.send("PUT", "/api/v1/dns/domains/" + manual + "/account", owner,
                "{\"accountId\":\"" + second + "\"}");
        assertThat(linked.statusCode()).as(linked.body()).isEqualTo(200);
        assertThat(linked.body()).contains("\"source\":\"MANUAL\"", "\"label\":\"Second\"", "\"expiresAt\":\"2027-04-01\"");
        client.send("PUT", "/api/v1/dns/domains/" + manual + "/dns-settings", owner, "{\"mailIp\":\"203.0.113.10\"}");
        NamecheapStub.reset();
        twoAccountsAnswers();
        assertThat(get("/api/v1/dns/domains/" + manual + "/records/preview").statusCode()).isEqualTo(200);
        assertThat(NamecheapStub.requests()).singleElement().satisfies(r -> assertThat(r).containsEntry("ApiKey", KEY2));
    }

    @Test
    void aMigratedKeyWithTheSharedContextStillWorks() throws Exception {
        // As V21 leaves the V8 account: key encrypted with the old shared context, key_context 1.
        String legacyEnc = cipher.encrypt("FAKEKEYlegacy000fake1111old2222".getBytes(StandardCharsets.UTF_8),
                "namecheap:api-key");
        Timestamp now = Timestamp.from(clock.instant());
        jdbc.update("insert into namecheap_accounts (label, api_user, username, api_key_enc, key_context, created_at, "
                + "updated_at) values ('Old', 'olduser', 'olduser', ?, 1, ?, ?)", legacyEnc, now, now);
        String old = jdbc.queryForObject("select public_id::text from namecheap_accounts where label = 'Old'", String.class);
        post(ACCOUNTS + "/" + old + "/test", null);
        assertThat(NamecheapStub.requests().getLast()).containsEntry("ApiKey", "FAKEKEYlegacy000fake1111old2222");
    }

    /** V21 turns the single V8 account into the first account and links the Namecheap domains to it. */
    @Test
    void theMigrationKeepsTheOldAccountAndItsDomains() {
        String schema = "dns_v21_check";
        FluentConfiguration flyway = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration").cleanDisabled(false);
        try {
            flyway.target("20").load().migrate();
            String enc = cipher.encrypt(KEY.getBytes(StandardCharsets.UTF_8), "namecheap:api-key");
            jdbc.update("insert into " + schema + ".namecheap_account (id, api_user, username, api_key_enc, created_at, "
                    + "updated_at, last_test_at, last_test_ok, last_test_message) values (1, 'testuser', 'testuser', ?, "
                    + "now(), now(), now(), true, 'Connected.')", enc);
            jdbc.update("insert into " + schema + ".domains (name, source) values ('from-namecheap.com', 'NAMECHEAP'), "
                    + "('typed-in.com', 'MANUAL')");
            Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema)
                    .locations("classpath:db/migration").load().migrate();

            assertThat(jdbc.queryForList("select label || ' ' || api_user || ' ' || environment || ' ' || key_context "
                    + "|| ' ' || coalesce(client_ip, '-') || ' ' || last_test_ok || ' ' || (api_key_enc = ?) from "
                    + schema + ".namecheap_accounts", String.class, enc))
                    .containsExactly("Namecheap testuser production 1 - true true");
            assertThat(new String(cipher.decrypt(jdbc.queryForObject("select api_key_enc from " + schema
                    + ".namecheap_accounts", String.class), "namecheap:api-key"), StandardCharsets.UTF_8)).isEqualTo(KEY);
            assertThat(jdbc.queryForList("select d.name || ' ' || coalesce(a.label, '-') from " + schema + ".domains d "
                    + "left join " + schema + ".namecheap_accounts a on a.id = d.namecheap_account_id order by d.name",
                    String.class)).containsExactly("from-namecheap.com Namecheap", "typed-in.com -");
            assertThat(jdbc.queryForObject("select count(*) from information_schema.tables where table_schema = ? "
                    + "and table_name = 'namecheap_account'", Integer.class, schema)).isZero();
        } finally {
            flyway.load().clean();
            jdbc.execute("drop schema if exists " + schema + " cascade");
        }
    }

    @Test
    void permissionsStayAsBefore() throws Exception {
        String viewer = member("DNS:VIEW");
        assertThat(client.send("GET", ACCOUNTS, viewer, null).statusCode()).isEqualTo(200);
        assertThat(client.send("POST", ACCOUNTS, viewer, "{}").statusCode()).isEqualTo(403);
        assertThat(client.send("PUT", ACCOUNTS + "/" + second, viewer, "{}").statusCode()).isEqualTo(403);
        assertThat(client.send("DELETE", ACCOUNTS + "/" + second, viewer, null).statusCode()).isEqualTo(403);
        assertThat(client.send("POST", ACCOUNTS + "/" + second + "/test", viewer, null).statusCode()).isEqualTo(403);
        assertThat(client.send("PUT", "/api/v1/dns/domains/" + UUID.randomUUID() + "/account", viewer,
                "{\"accountId\":null}").statusCode()).isEqualTo(403);
        assertThat(client.send("GET", ACCOUNTS, member(), null).statusCode()).isEqualTo(403);
        assertThat(client.send("DELETE", ACCOUNTS + "/" + second, member("DNS:DELETE"), null).statusCode())
                .isEqualTo(204);
    }

    private void twoAccountsAnswers() {
        NamecheapStub.answer("namecheap.domains.getList", p -> NamecheapStub.fixture(
                "seconduser".equals(p.get("ApiUser")) ? "getList-second" : "getList-ok"));
        NamecheapStub.answer("namecheap.domains.dns.getHosts", p -> NamecheapStub.fixture("getHosts-ok")
                .replace("example-one.com", p.get("SLD") + "." + p.get("TLD")));
        NamecheapStub.answer("namecheap.domains.dns.setHosts", "setHosts-ok");
    }
}
