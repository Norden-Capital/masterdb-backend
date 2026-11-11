package ca.nordencapital.masterdb.auth.login;

import ca.nordencapital.masterdb.mta.MtaInstallService;
import ca.nordencapital.testsupport.FakeSshServer.Exchange;
import ca.nordencapital.testsupport.FakeSshServer.Reply;
import ca.nordencapital.testsupport.NamecheapStub;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.net.http.HttpResponse;
import java.security.KeyFactory;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Install MTA against the fake SSH server, like the old app: the user picks
 * the OS (default AlmaLinux 9) and a mismatch stops before any change; the
 * DKIM key is made by MasterDB, pushed in the install script and never shown
 * or logged; the public key goes to the DNS preview flow; restart recovery,
 * live progress, permissions.
 */
@ExtendWith(OutputCaptureExtension.class)
class MtaInstallFlowTest extends ServerFlowTestBase {

    static final String MAILBOX_PASSWORD = "Mailbox-Pass-2026!";

    @Autowired
    MtaInstallService installs;

    final AtomicReference<String> zone = new AtomicReference<>();
    final CountDownLatch release = new CountDownLatch(1);
    String domain;
    String server;

    @BeforeEach
    void serverWithDomain() throws Exception {
        zone.set(NamecheapStub.fixture("getHosts-ok"));
        NamecheapStub.answer("namecheap.domains.getList", "getList-ok");
        NamecheapStub.answer("namecheap.domains.dns.getHosts", p -> zone.get());
        NamecheapStub.answer("namecheap.domains.dns.setHosts", p -> {
            zone.set(DnsRecordFlowTest.render(p));
            return NamecheapStub.fixture("setHosts-ok");
        });
        assertThat(post("/api/v1/dns/domains/import", "{\"names\":[\"example-one.com\"]}").statusCode()).isEqualTo(200);
        domain = id(get("/api/v1/dns/domains?q=example-one").body());
        // The fake VPS runs AlmaLinux 9, the default choice.
        SSH.on("MASTERDB_LOGIN_TEST", 0, "MASTERDB_LOGIN_TEST\nID=\"almalinux\"\nVERSION_ID=\"9.4\"\n"
                + "PRETTY_NAME=\"AlmaLinux 9.4 (Seafoam Ocelot)\"\nMASTERDB_UID=0\n");
        server = connectedServer("mx1");
        HttpResponse<String> linked = client.send("PUT", "/api/v1/servers/" + server, owner, "{\"name\":\"mx1\","
                + "\"ip\":\"127.0.0.1\",\"sshPort\":" + SSH.port() + ",\"expiresOn\":\"2027-03-01\",\"domainId\":\""
                + domain + "\"}");
        assertThat(linked.statusCode()).as(linked.body()).isEqualTo(200);

        SSH.on("masterdb-step: preflight", 0, "Operating system: AlmaLinux 9.4 (Seafoam Ocelot)\n"
                + "Matches the chosen AlmaLinux 9.\n");
        // dnf prints a lot; one line carries a password-looking value, and something prints a private key.
        SSH.on("masterdb-step: packages", 0, "Last metadata expiration check: 0:00:01 ago\nInstalled: postfix-3.5.25\n"
                + "debconf: smtp_sasl_password=hunter2-from-dnf\n-----BEGIN OPENSSH PRIVATE KEY-----\n"
                + "b3BlbnNzaC1rZXktdjEAAAAABG5vbmUAAAAEbm9uZQAAAAAAAAABAAAAMwAAAAtzc2gtZW\n"
                + "-----END OPENSSH PRIVATE KEY-----\nPackages ready.\n");
        SSH.on("masterdb-step: dkim-key", 0, "DKIM key installed (selector mail).\n");
        SSH.on("masterdb-step: services", 0, "active\nactive\nactive\nMTA services active.\n");
        // Like openssl on the server: the public key of the private key that was really written there.
        SSH.on("masterdb-step: dkim-check", e -> new Reply(0, "MASTERDB_DKIM_PUBLIC " + publicOfPushedKey() + "\n",
                null));
        SSH.on("masterdb-step: webmail", 0, "Installed: roundcubemail\nchpasswd: anna:" + MAILBOX_PASSWORD
                + " ok\nRoundcube installed; mailbox anna ready.\n");
    }

    @AfterEach
    void releaseGates() {
        release.countDown();
    }

    /** The private key from the last dkim-key script the fake received. */
    static String pushedPem() {
        List<Exchange> keySteps = SSH.exchanges().stream().filter(x -> x.has("masterdb-step: dkim-key")).toList();
        String stdin = keySteps.getLast().stdin();
        int a = stdin.indexOf("-----BEGIN PRIVATE KEY-----");
        int b = stdin.indexOf("-----END PRIVATE KEY-----") + "-----END PRIVATE KEY-----".length();
        return stdin.substring(a, b) + "\n";
    }

    static String publicOfPushedKey() {
        try {
            String body = pushedPem().replaceAll("-----[A-Z ]+-----|\\s", "");
            KeyFactory rsa = KeyFactory.getInstance("RSA");
            RSAPrivateCrtKey k = (RSAPrivateCrtKey) rsa.generatePrivate(new PKCS8EncodedKeySpec(
                    Base64.getDecoder().decode(body)));
            return Base64.getEncoder().encodeToString(rsa.generatePublic(new RSAPublicKeySpec(k.getModulus(),
                    k.getPublicExponent())).getEncoded());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    HttpResponse<String> start(String token, String body) throws Exception {
        return client.send("POST", "/api/v1/mta/installs", token, body);
    }

    String installNow(String extra) throws Exception {
        HttpResponse<String> res = start(owner, "{\"serverId\":\"" + server + "\"" + extra + "}");
        assertThat(res.statusCode()).as(res.body()).isEqualTo(202);
        assertThat(res.body()).contains("\"status\":\"QUEUED\"");
        return id(res.body());
    }

    String finished(String job) throws Exception {
        String path = "/api/v1/mta/installs/" + job;
        await(() -> {
            String b = body(path);
            return !b.contains("\"status\":\"QUEUED\"") && !b.contains("\"status\":\"RUNNING\"");
        });
        return get(path).body();
    }

    String body(String path) {
        try {
            return get(path).body();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static void await(Supplier<Boolean> condition) throws InterruptedException {
        long end = System.currentTimeMillis() + 30_000;
        while (!condition.get()) {
            assertThat(System.currentTimeMillis()).as("waited 30 s").isLessThan(end);
            Thread.sleep(50);
        }
    }

    String savedPublicKey() {
        return jdbc.queryForObject("select public_key from mta_dkim_keys", String.class);
    }

    @Test
    void theDefaultIsAlmaLinux9AndTheAppsKeyGoesToTheDnsPreview(CapturedOutput output) throws Exception {
        assertThat(get("/api/v1/mta/os-choices").body()).contains("{\"key\":\"almalinux-9\",\"label\":\"AlmaLinux 9\","
                + "\"isDefault\":true}", "\"key\":\"ubuntu-22.04\"", "\"key\":\"almalinux-8\"");
        assertThat(get("/api/v1/mta/candidates").body()).contains("\"name\":\"mx1\"", "\"ready\":true",
                "\"detectedOs\":\"almalinux-9\"", "\"dkimKeySaved\":false", "\"heloHost\":\"mail.example-one.com\"");
        List<String> bodies = new ArrayList<>();
        String job = installNow("");
        String done = finished(job);
        bodies.add(done);
        String dkim = savedPublicKey();
        assertThat(done).contains("\"status\":\"SUCCEEDED\"", "\"os\":\"almalinux-9\"", "\"osLabel\":\"AlmaLinux 9\"",
                "\"stepsDone\":9", "\"stepsTotal\":9", "\"dkimPublicKey\":\"" + dkim + "\"",
                "{\"key\":\"dkim-check\",\"label\":\"Check the DKIM key on the server\",\"state\":\"DONE\"}");
        assertThat(jdbc.queryForObject("select mta_os from servers", String.class)).isEqualTo("almalinux-9");

        // The key was made by MasterDB: 2048-bit RSA, the server got exactly it, in one script on stdin.
        assertThat(dkim).isEqualTo(publicOfPushedKey()).hasSizeGreaterThan(390);
        String pem = pushedPem();
        assertThat(SSH.exchanges()).filteredOn(e -> e.stdin().contains(pem)).hasSize(1)
                .allMatch(e -> e.has("masterdb-step: dkim-key") && e.command().equals("bash -s"));
        assertThat(SSH.exchanges()).noneMatch(e -> e.command().contains("PRIVATE KEY"))
                .noneMatch(e -> e.stdin().contains("opendkim-genkey"));
        assertThat(SSH.exchanges()).anyMatch(e -> e.stdin().contains("dnf config-manager --set-enabled crb"));

        String log = jdbc.queryForObject("select log from mta_installs", String.class);
        assertThat(log).contains("▶ Step 1 of 9: Check the server runs AlmaLinux 9", "smtp_sasl_password=[hidden]",
                "[private key hidden]", "The server's DKIM key matches MasterDB's.", "✓ MTA installed.")
                .doesNotContain("hunter2", "END OPENSSH");

        // The public key is the domain's DKIM setting; nothing was written at Namecheap yet.
        bodies.add(get("/api/v1/dns/domains/" + domain + "/dns-settings").body());
        assertThat(bodies.getLast()).contains("\"dkimSelector\":\"mail\"", "\"dkimPublicKey\":\"" + dkim + "\"");
        assertThat(NamecheapStub.requests("namecheap.domains.dns.setHosts")).isEmpty();
        HttpResponse<String> preview = get("/api/v1/dns/domains/" + domain + "/records/preview");
        bodies.add(preview.body());
        assertThat(preview.body()).contains("{\"change\":\"ADD\",\"managed\":true,\"record\":{\"name\":\"mail._domainkey\","
                + "\"type\":\"TXT\",\"address\":\"v=DKIM1; k=rsa; p=" + dkim + "\"");

        // The private key is nowhere: API answers, the job row, the activity log, the server log.
        bodies.add(get("/api/v1/mta/candidates").body());
        bodies.add(get("/api/v1/mta/installs?serverId=" + server).body());
        bodies.add(get("/api/v1/servers/" + server).body());
        bodies.add(get("/api/v1/activity?size=100").body());
        String stored = jdbc.queryForObject("select private_key_enc from mta_dkim_keys", String.class);
        assertThat(stored).startsWith("v1:").doesNotContain("PRIVATE");
        String everything = String.join("\n", bodies) + jdbc.queryForObject("select row_to_json(m)::text from "
                + "mta_installs m", String.class) + output.getAll();
        assertThat(everything).doesNotContain("BEGIN PRIVATE KEY", stored);
        for (String line : pem.lines().filter(l -> !l.startsWith("-----")).toList()) {
            assertThat(everything).doesNotContain(line);
        }
    }

    @Test
    void aReinstallKeepsTheKeyUnlessANewOneIsAsked() throws Exception {
        finished(installNow(""));
        String first = savedPublicKey();
        assertThat(get("/api/v1/mta/candidates").body()).contains("\"dkimKeySaved\":true");

        assertThat(finished(installNow(""))).contains("\"status\":\"SUCCEEDED\"", "\"newDkimKey\":false");
        assertThat(savedPublicKey()).isEqualTo(first);
        assertThat(publicOfPushedKey()).isEqualTo(first);

        assertThat(finished(installNow(",\"newDkimKey\":true"))).contains("\"status\":\"SUCCEEDED\"",
                "\"newDkimKey\":true");
        String second = savedPublicKey();
        assertThat(second).isNotEqualTo(first).isEqualTo(publicOfPushedKey());
        assertThat(get("/api/v1/dns/domains/" + domain + "/dns-settings").body()).contains(second);
        assertThat(jdbc.queryForList("select details->>'dkimKey' from activity_log where action = "
                + "'MTA_INSTALL_STARTED' order by id", String.class)).containsExactly("new", "reused", "new");
    }

    @Test
    void anOsMismatchStopsBeforeAnyChange() throws Exception {
        assertThat(start(owner, "{\"serverId\":\"" + server + "\",\"os\":\"centos-7\"}").statusCode()).isEqualTo(400);

        // What Connect read says AlmaLinux 9: Ubuntu is refused at once, nothing is queued or sent.
        int before = SSH.exchanges().size();
        HttpResponse<String> refused = start(owner, "{\"serverId\":\"" + server + "\",\"os\":\"ubuntu-22.04\"}");
        assertThat(refused.statusCode()).isEqualTo(409);
        assertThat(refused.body()).contains("OS mismatch: server runs AlmaLinux 9.4 (Seafoam Ocelot), you picked "
                + "Ubuntu 22.04. Nothing was changed.");
        assertThat(SSH.exchanges()).hasSize(before);
        assertThat(jdbc.queryForObject("select count(*) from mta_installs", Integer.class)).isZero();

        // The server was reinstalled since Connect: the first step on the server catches it, and stops there.
        SSH.on("masterdb-step: preflight", 3, "Operating system: Ubuntu 24.04.1 LTS\nOS mismatch: server runs Ubuntu "
                + "24.04.1 LTS, you picked AlmaLinux 9.\n");
        String failed = finished(installNow(""));
        assertThat(failed).contains("\"status\":\"FAILED\"", "\"stepsDone\":0",
                "\"error\":\"OS mismatch: server runs Ubuntu 24.04.1 LTS, you picked AlmaLinux 9. Nothing was changed.\"",
                "{\"key\":\"preflight\",\"label\":\"Check the server runs AlmaLinux 9\",\"state\":\"FAILED\"}");
        assertThat(SSH.exchanges()).filteredOn(e -> e.has("masterdb-step: ")).extracting(e -> e.stdin().contains(
                "masterdb-step: preflight")).containsOnly(true);
        assertThat(jdbc.queryForObject("select mta_installed_at from servers", Object.class)).isNull();
    }

    @Test
    void aWrongKeyOnTheServerFailsTheCheck() throws Exception {
        SSH.on("masterdb-step: dkim-check", 0, "MASTERDB_DKIM_PUBLIC MIIBnotTheSameKey\n");
        assertThat(finished(installNow(""))).contains("\"status\":\"FAILED\"",
                "The DKIM key on the server isn't the one MasterDB saved.");
        SSH.on("masterdb-step: dkim-check", 0, "MASTERDB_DKIM_NO_OPENSSL\n");
        assertThat(finished(installNow(""))).contains("\"status\":\"SUCCEEDED\"",
                "openssl isn't installed: the key file is there");
    }

    @Test
    void progressIsLiveAndOneInstallRunsAtATime() throws Exception {
        CountDownLatch gate = new CountDownLatch(1);
        SSH.on("masterdb-step: services", new Reply(0, "MTA services active.\n", gate));
        String job = installNow("");
        String path = "/api/v1/mta/installs/" + job;
        await(() -> body(path).contains("\"currentStep\":\"services\""));
        String mid = get(path).body();
        assertThat(mid).contains("\"status\":\"RUNNING\"", "\"stepsDone\":6", "\"stepsTotal\":9",
                "{\"key\":\"opendkim\",\"label\":\"Configure OpenDKIM signing\",\"state\":\"DONE\"}",
                "{\"key\":\"services\",\"label\":\"Start the services\",\"state\":\"RUNNING\"}",
                "{\"key\":\"dkim-check\",\"label\":\"Check the DKIM key on the server\",\"state\":\"PENDING\"}");
        int length = Integer.parseInt(mid.replaceAll(".*\"logLength\":(\\d+).*", "$1"));
        assertThat(get(path + "?logFrom=" + length).body()).contains("\"log\":\"\"", "\"logFrom\":" + length);

        HttpResponse<String> second = start(owner, "{\"serverId\":\"" + server + "\"}");
        assertThat(second.statusCode()).isEqualTo(409);
        assertThat(second.body()).contains("\"code\":\"MTA_INSTALL_RUNNING\"");
        assertThat(client.send("DELETE", "/api/v1/servers/" + server, owner, null).statusCode()).isEqualTo(409);

        gate.countDown();
        assertThat(finished(job)).contains("\"status\":\"SUCCEEDED\"");
    }

    @Test
    void aRestartMarksTheJobInterruptedAndItCanBeRunAgain() throws Exception {
        jdbc.update("insert into mta_installs (server_id, domain_id, domain_name, helo_host, status, steps_total, "
                + "steps_done, current_step, log, created_at, started_at, updated_at) select id, domain_id, "
                + "'example-one.com', 'mail.example-one.com', 'RUNNING', 9, 3, 'postfix', 'partial\n', now(), now(), "
                + "now() from servers");
        assertThat(start(owner, "{\"serverId\":\"" + server + "\"}").statusCode()).isEqualTo(409);

        assertThat(installs.recoverInterrupted()).isEqualTo(1);
        String old = jdbc.queryForObject("select public_id::text from mta_installs", String.class);
        assertThat(get("/api/v1/mta/installs/" + old).body()).contains("\"status\":\"INTERRUPTED\"",
                "\"stepsDone\":3", "The backend restarted during the install. Run it again",
                "{\"key\":\"postfix\",\"label\":\"Configure Postfix\",\"state\":\"FAILED\"}");

        assertThat(finished(installNow(""))).contains("\"status\":\"SUCCEEDED\"", "\"stepsDone\":9");
    }

    @Test
    void aFailedStepStopsTheJobWithTheReasonAndARerunFinishesIt() throws Exception {
        SSH.on("masterdb-step: dkim-key", 1, "install: invalid user 'opendkim'\n");
        String failed = finished(installNow(""));
        assertThat(failed).contains("\"status\":\"FAILED\"", "\"stepsDone\":4",
                "Step \\\"Install MasterDB's DKIM key\\\" failed (exit code 1)",
                "{\"key\":\"dkim-key\",\"label\":\"Install MasterDB's DKIM key\",\"state\":\"FAILED\"}",
                "invalid user 'opendkim'");
        assertThat(jdbc.queryForObject("select mta_installed_at from servers", Object.class)).isNull();

        SSH.on("masterdb-step: dkim-key", 0, "DKIM key installed (selector mail).\n");
        assertThat(finished(installNow(""))).contains("\"status\":\"SUCCEEDED\"");
        String creator = member("MTA:CREATE");
        assertThat(start(creator, "{\"serverId\":\"" + server + "\"}").statusCode()).isEqualTo(403);
    }

    @Test
    void theWebmailPasswordIsUsedOnceAndNeverStoredOrLogged() throws Exception {
        HttpResponse<String> bad = start(owner, "{\"serverId\":\"" + server + "\",\"webmail\":true,"
                + "\"webmailLogin\":\"root\",\"webmailPassword\":\"short\"}");
        assertThat(bad.statusCode()).isEqualTo(400);
        assertThat(bad.body()).contains("\"field\":\"webmailLogin\"", "\"field\":\"webmailPassword\"")
                .doesNotContain("short\"");

        String done = finished(installNow(",\"webmail\":true,\"webmailLogin\":\"anna\",\"webmailPassword\":\""
                + MAILBOX_PASSWORD + "\""));
        assertThat(done).contains("\"status\":\"SUCCEEDED\"", "\"stepsTotal\":10", "\"webmailLogin\":\"anna\"",
                "chpasswd: anna:[hidden] ok").doesNotContain(MAILBOX_PASSWORD);
        assertThat(SSH.exchanges()).filteredOn(e -> e.stdin().contains(MAILBOX_PASSWORD)).hasSize(1)
                .allMatch(e -> e.has("masterdb-step: webmail") && !e.command().contains(MAILBOX_PASSWORD));
        String everything = String.join("|", jdbc.queryForList("select row_to_json(m)::text from mta_installs m",
                String.class)) + String.join("|", jdbc.queryForList("select details::text from activity_log",
                String.class));
        assertThat(everything).doesNotContain(MAILBOX_PASSWORD);
    }

    @Test
    void notReadyServersAreRefusedWithTheReason() throws Exception {
        HttpResponse<String> created = post("/api/v1/servers", "{\"name\":\"bare\",\"ip\":\"127.0.0.1\","
                + "\"sshPort\":1,\"expiresOn\":\"2027-03-01\"}");
        String bare = id(created.body());
        assertThat(get("/api/v1/mta/candidates").body()).contains("\"name\":\"bare\"", "\"ready\":false",
                "Connect to this server first");
        HttpResponse<String> res = start(owner, "{\"serverId\":\"" + bare + "\"}");
        assertThat(res.statusCode()).isEqualTo(409);
        assertThat(res.body()).contains("\"code\":\"SERVER_NOT_READY\"", "Connect to this server first");
    }

    @Test
    void permissionsAreChecked() throws Exception {
        String none = member("SERVERS:VIEW");
        assertThat(client.send("GET", "/api/v1/mta/candidates", none, null).statusCode()).isEqualTo(403);
        assertThat(client.send("GET", "/api/v1/mta/os-choices", none, null).statusCode()).isEqualTo(403);
        assertThat(start(none, "{\"serverId\":\"" + server + "\"}").statusCode()).isEqualTo(403);
        String viewer = member("MTA:VIEW");
        assertThat(client.send("GET", "/api/v1/mta/candidates", viewer, null).statusCode()).isEqualTo(200);
        assertThat(start(viewer, "{\"serverId\":\"" + server + "\"}").statusCode()).isEqualTo(403);
        assertThat(jdbc.queryForObject("select count(*) from mta_installs", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from mta_dkim_keys", Integer.class)).isZero();
    }
}
