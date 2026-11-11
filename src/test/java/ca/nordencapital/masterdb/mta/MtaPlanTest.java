package ca.nordencapital.masterdb.mta;

import ca.nordencapital.masterdb.mta.MtaPlan.Input;
import ca.nordencapital.masterdb.mta.MtaPlan.Step;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The MTA plan (ported from the old app's mtaScript), the OS choice and the log scrubber. */
class MtaPlanTest {

    static final String PEM = DkimKeyService.pem(DkimKeyService.generate().getPrivate().getEncoded());

    static Input alma(int version) {
        MtaOs os = MtaOs.byKey("almalinux-" + version).orElseThrow();
        return new Input(os, "example.com", "mail.example.com", false, null, null, PEM);
    }

    static String all(List<Step> steps) {
        return String.join("\n", steps.stream().filter(s -> !s.local()).map(Step::script).toList());
    }

    @Test
    void theStepsPortTheOldScriptAndAreSafeToRepeat() {
        List<Step> steps = MtaPlan.steps(alma(9));
        assertThat(steps).extracting(Step::key).containsExactly("preflight", "packages", "hostname", "postfix",
                "dkim-key", "opendkim", "services", "dkim-check", "dns");
        assertThat(all(steps)).contains("dnf install -y -q epel-release dnf-plugins-core",
                        "dnf config-manager --set-enabled crb", "dnf install -y -q postfix dovecot opendkim",
                        "hostnamectl set-hostname 'mail.example.com'", "postconf -e 'myhostname = mail.example.com'",
                        "Socket inet:8891@localhost",
                        "printf '%s\\n' 'mail._domainkey.example.com example.com:mail:/etc/opendkim/keys/example.com/mail.private'",
                        "postconf -e 'milter_default_action = tempfail'", "systemctl restart opendkim postfix dovecot")
                .doesNotContain("apt-get", "powertools", "opendkim-genkey", ">>");
        assertThat(steps).allMatch(s -> s.local() || s.script().startsWith("#!/usr/bin/env bash\n# masterdb-step: "
                + s.key() + "\nset -euo pipefail\n"));
    }

    @Test
    void eachOsGetsItsOwnPackagesAndCheck() {
        assertThat(all(MtaPlan.steps(alma(8)))).contains("--set-enabled powertools", "[ \"$ID\" = 'almalinux' ] && "
                + "[ \"${VERSION_ID%%.*}\" = '8' ]").doesNotContain("crb");
        assertThat(all(MtaPlan.steps(alma(10)))).contains("--set-enabled crb", "= '10' ]");
        Input ubuntu = new Input(MtaOs.UBUNTU_22_04, "example.com", "mail.example.com", false, null, null, PEM);
        assertThat(all(MtaPlan.steps(ubuntu))).contains("[ \"$ID\" = 'ubuntu' ] && [ \"$VERSION_ID\" = '22.04' ]",
                "apt-get -o DPkg::Lock::Timeout=300 install -y -q postfix dovecot-imapd opendkim opendkim-tools",
                "debconf-set-selections").doesNotContain("dnf ");
        String preflight = MtaPlan.steps(alma(9)).getFirst().script();
        assertThat(preflight).contains("OS mismatch: server runs ${PRETTY_NAME:-$ID $VERSION_ID}, you picked "
                + "AlmaLinux 9.", "exit 3");
        assertThat(MtaPlan.mismatch("Operating system: Ubuntu 24.04.1 LTS\nOS mismatch: server runs Ubuntu 24.04.1 "
                + "LTS, you picked AlmaLinux 9.\n")).isEqualTo("OS mismatch: server runs Ubuntu 24.04.1 LTS, you "
                + "picked AlmaLinux 9.");
    }

    @Test
    void theOsChoiceDefaultsToAlmaLinux9AndMatchesOsRelease() {
        assertThat(MtaOs.DEFAULT).isEqualTo(MtaOs.ALMALINUX_9);
        assertThat(MtaOs.byKey("almalinux-9")).contains(MtaOs.ALMALINUX_9);
        assertThat(MtaOs.byKey("centos-7")).isEmpty();
        assertThat(MtaOs.ALMALINUX_9.matches("almalinux", "9.8")).isTrue();
        assertThat(MtaOs.ALMALINUX_9.matches("almalinux", "8.10")).isFalse();
        assertThat(MtaOs.UBUNTU_24_04.matches("ubuntu", "24.04")).isTrue();
        assertThat(MtaOs.UBUNTU_24_04.matches("ubuntu", "22.04")).isFalse();
        assertThat(MtaInstallService.osChoices()).extracting(MtaInstallService.OsChoice::key).containsExactly(
                "ubuntu-22.04", "ubuntu-24.04", "almalinux-8", "almalinux-9", "almalinux-10");
        assertThat(MtaInstallService.osChoices()).filteredOn(MtaInstallService.OsChoice::isDefault)
                .extracting(MtaInstallService.OsChoice::key).containsExactly("almalinux-9");
    }

    @Test
    void theAppsKeyIsWrittenToTheServerOnlyInTheKeyStep() {
        List<Step> steps = MtaPlan.steps(alma(9));
        assertThat(steps).filteredOn(s -> !s.local() && s.script().contains("PRIVATE KEY")).extracting(Step::key)
                .containsExactly("dkim-key");
        String keyStep = steps.get(4).script();
        assertThat(keyStep).contains("umask 077", "<<'MASTERDB_DKIM_KEY'\n" + PEM + "MASTERDB_DKIM_KEY\n",
                "mv -f '/etc/opendkim/keys/example.com/mail.private.tmp' '/etc/opendkim/keys/example.com/mail.private'");
        // Never in what is shown about a step.
        assertThat(steps.get(4).toString()).isEqualTo("Step[dkim-key]");
        assertThatThrownBy(() -> MtaPlan.steps(new Input(MtaOs.DEFAULT, "example.com", "mail.example.com", false, null,
                null, "-----BEGIN PRIVATE KEY-----\nabc'; reboot; '\n-----END PRIVATE KEY-----\n")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(MtaPlan.serverPublicKey("MASTERDB_DKIM_PUBLIC MIIBabc\n")).isEqualTo("MIIBabc");
        assertThat(MtaPlan.serverPublicKey("MASTERDB_DKIM_NO_OPENSSL\n")).isEmpty();
        assertThat(MtaPlan.serverPublicKey("cat: no such file")).isNull();
    }

    @Test
    void webmailIsAnOptionWithTheMailboxPasswordQuoted() {
        List<Step> steps = MtaPlan.steps(new Input(MtaOs.DEFAULT, "example.com", "mail.example.com", true, "anna",
                "it's \"secret\" $1", PEM));
        assertThat(steps).extracting(Step::key).contains("webmail").hasSize(10);
        String webmail = steps.stream().filter(s -> s.key().equals("webmail")).findFirst().orElseThrow().script();
        assertThat(webmail).contains("roundcubemail", "useradd -m 'anna'",
                "printf '%s\\n' 'anna:it'\\''s \"secret\" $1' | chpasswd");
    }

    @Test
    void namesThatCouldBreakTheScriptAreRefused() {
        assertThatThrownBy(() -> MtaPlan.steps(new Input(MtaOs.DEFAULT, "ex'ample.com", "mail.example.com", false,
                null, null, PEM))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MtaPlan.steps(new Input(MtaOs.DEFAULT, "example.com", "mail.example.com;reboot",
                false, null, null, PEM))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MtaPlan.steps(new Input(MtaOs.DEFAULT, "example.com", "mail.example.com", true,
                "root", "x", PEM))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theLogIsScrubbed() {
        LogScrubber s = new LogScrubber(List.of("Mailbox-Secret-42", "abc"));
        assertThat(s.line("chpasswd: anna:Mailbox-Secret-42 set")).isEqualTo("chpasswd: anna:[hidden] set");
        assertThat(s.line("abc def")).isEqualTo("abc def");
        assertThat(s.line("DB_PASSWORD=hunter2 token: \"x y z\" api_key=K1")).isEqualTo(
                "DB_PASSWORD=[hidden] token: [hidden] api_key=[hidden]");
        assertThat(s.line("note -----BEGIN OPENSSH PRIVATE KEY-----")).isEqualTo("note [private key hidden]");
        assertThat(s.line("b3BlbnNzaC1rZXktdjEAAAAABG5vbmUAAAAEbm9uZQAAAAAAAAABAAAAMwAAAAtzc2gtZW")).isNull();
        assertThat(s.line("-----END OPENSSH PRIVATE KEY-----")).isNull();
        assertThat(s.line("after the key")).isEqualTo("after the key");

        // The DKIM private key's own lines are hidden even without PEM markers around them.
        List<String> body = PEM.lines().filter(l -> !l.startsWith("-----")).toList();
        LogScrubber dkim = new LogScrubber(MtaInstallService.secrets(null,
                new DkimKeyService.Key("pub", PEM, true)));
        assertThat(dkim.line("leaked " + body.get(1))).isEqualTo("leaked [hidden]");
        assertThat(dkim.line(String.join("", body))).isEqualTo("[hidden]");
    }
}
