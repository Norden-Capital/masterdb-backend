package ca.nordencapital.masterdb.mta;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The MTA install, ported from the old app's MtaPlans.mtaScript (Postfix,
 * Dovecot IMAP, OpenDKIM with selector "mail", Roundcube as an option), split
 * into steps that each run as their own root script and are safe to repeat.
 * As in the old app: the user picks the OS and the first step stops with
 * "OS mismatch" (changing nothing) if the server runs another one; packages
 * are per OS (AlmaLinux 8 enables powertools, 9 and 10 crb); and the DKIM key
 * is made by MasterDB and written to the server in the install script. Ubuntu
 * installs never prompt.
 *
 * <p>Every value put into a script is checked first: host and domain names
 * by {@link #NAME}, the mailbox login by {@link #LOGIN}, the key must be a PEM
 * private key; the mailbox password is single-quoted. Secrets (the DKIM
 * private key, the mailbox password) are only ever in a script sent on stdin,
 * never on a command line, and are scrubbed from the log.
 */
public final class MtaPlan {

    public static final String SELECTOR = "mail";
    public static final Pattern LOGIN = Pattern.compile("[a-z][a-z0-9_.-]{0,31}");
    static final Pattern NAME = Pattern.compile("[a-z0-9](?:[a-z0-9.-]{0,251}[a-z0-9])?");
    static final Pattern PEM = Pattern.compile("-----BEGIN PRIVATE KEY-----\n[A-Za-z0-9+/=\n]+-----END PRIVATE KEY-----\n");
    static final String MARKER = "# masterdb-step: ";
    static final String MISMATCH = "OS mismatch:";

    public record Step(String key, String label, String script, Duration timeout) {
        /** Done by the backend, not on the server. */
        public boolean local() {
            return script == null;
        }

        @Override
        public String toString() {
            return "Step[" + key + "]";
        }
    }

    /**
     * What to install. {@code dkimPrivatePem} may be null only to list the
     * steps (job view); an install always has it.
     */
    public record Input(MtaOs os, String domain, String heloHost, boolean webmail, String webmailLogin,
            String webmailPassword, String dkimPrivatePem) {
        @Override
        public String toString() {
            return "Input[" + os.key() + ", " + domain + "]";
        }
    }

    private MtaPlan() {
    }

    public static List<Step> steps(Input in) {
        MtaOs os = in.os();
        String d = checked(in.domain());
        String h = checked(in.heloHost());
        String keys = "/etc/opendkim/keys/" + d;
        String pem = in.dkimPrivatePem() == null ? "" : in.dkimPrivatePem();
        if (in.dkimPrivatePem() != null && !PEM.matcher(pem).matches()) {
            throw new IllegalArgumentException("not a PEM private key");
        }
        List<Step> out = new ArrayList<>();
        String versionTest = os.ubuntu() ? "[ \"$VERSION_ID\" = '" + os.version() + "' ]"
                : "[ \"${VERSION_ID%%.*}\" = '" + os.version() + "' ]";
        out.add(new Step("preflight", "Check the server runs " + os.label(), script("preflight", """
                [ "$(id -u)" -eq 0 ] || { echo 'Run as root'; exit 1; }
                . /etc/os-release
                echo "Operating system: ${PRETTY_NAME:-$ID $VERSION_ID}"
                if [ "$ID" = '%1$s' ] && %2$s; then
                  echo "Matches the chosen %3$s."
                else
                  echo "%4$s server runs ${PRETTY_NAME:-$ID $VERSION_ID}, you picked %3$s."
                  exit 3
                fi
                """.formatted(os.id(), versionTest, os.label(), MISMATCH)), Duration.ofMinutes(1)));
        String packages;
        if (os.ubuntu()) {
            packages = """
                    export DEBIAN_FRONTEND=noninteractive
                    echo "postfix postfix/mailname string %1$s" | debconf-set-selections
                    echo "postfix postfix/main_mailer_type string 'Internet Site'" | debconf-set-selections
                    apt-get -o DPkg::Lock::Timeout=300 update -q
                    apt-get -o DPkg::Lock::Timeout=300 install -y -q postfix dovecot-imapd opendkim opendkim-tools
                    echo "Packages ready."
                    """.formatted(d);
        } else {
            packages = """
                    dnf install -y -q epel-release dnf-plugins-core
                    dnf config-manager --set-enabled %1$s
                    dnf install -y -q postfix dovecot opendkim
                    echo "Packages ready."
                    """.formatted(os.version().equals("8") ? "powertools" : "crb");
        }
        out.add(new Step("packages", "Install Postfix, Dovecot and OpenDKIM", script("packages", packages),
                Duration.ofMinutes(20)));
        out.add(new Step("hostname", "Set the host name to " + h, script("hostname", """
                hostnamectl set-hostname '%1$s'
                echo "Host name: $(hostname)"
                """.formatted(h)), Duration.ofMinutes(1)));
        out.add(new Step("postfix", "Configure Postfix", script("postfix", """
                postconf -e 'myhostname = %2$s'
                postconf -e 'mydomain = %1$s'
                postconf -e 'myorigin = $mydomain'
                postconf -e 'mydestination = $myhostname, localhost.$mydomain, localhost, $mydomain'
                postconf -e 'inet_interfaces = all'
                postconf -e 'mynetworks = 127.0.0.0/8, [::1]/128'
                postconf -e 'smtpd_relay_restrictions = permit_mynetworks, reject_unauth_destination'
                postconf -e 'home_mailbox = Maildir/'
                echo "Postfix configured for %1$s."
                """.formatted(d, h)), Duration.ofMinutes(2)));
        // The key goes in through the script on stdin (never a command line), into a temp file first.
        out.add(new Step("dkim-key", "Install MasterDB's DKIM key", script("dkim-key", """
                install -d -m 0750 -o opendkim -g opendkim '%1$s'
                umask 077
                cat > '%1$s/%2$s.private.tmp' <<'MASTERDB_DKIM_KEY'
                %3$sMASTERDB_DKIM_KEY
                chown opendkim:opendkim '%1$s/%2$s.private.tmp'
                chmod 0600 '%1$s/%2$s.private.tmp'
                mv -f '%1$s/%2$s.private.tmp' '%1$s/%2$s.private'
                echo "DKIM key installed (selector %2$s)."
                """.formatted(keys, SELECTOR, pem)), Duration.ofMinutes(1)));
        out.add(new Step("opendkim", "Configure OpenDKIM signing", script("opendkim", """
                cat > /etc/opendkim.conf <<'MASTERDB_DKIM_CONFIG'
                Syslog yes
                UMask 007
                Mode sv
                Canonicalization relaxed/simple
                Socket inet:8891@localhost
                UserID opendkim:opendkim
                KeyTable /etc/opendkim/KeyTable
                SigningTable refile:/etc/opendkim/SigningTable
                InternalHosts /etc/opendkim/TrustedHosts
                MASTERDB_DKIM_CONFIG
                printf '%%s\\n' '%2$s._domainkey.%1$s %1$s:%2$s:%3$s/%2$s.private' > /etc/opendkim/KeyTable
                printf '%%s\\n' '*@%1$s %2$s._domainkey.%1$s' > /etc/opendkim/SigningTable
                printf '%%s\\n' '127.0.0.1' '::1' 'localhost' '%1$s' > /etc/opendkim/TrustedHosts
                postconf -e 'smtpd_milters = inet:localhost:8891'
                postconf -e 'non_smtpd_milters = inet:localhost:8891'
                postconf -e 'milter_default_action = tempfail'
                echo "OpenDKIM signs mail from %1$s."
                """.formatted(d, SELECTOR, keys)), Duration.ofMinutes(2)));
        out.add(new Step("services", "Start the services", script("services", """
                systemctl enable opendkim postfix dovecot
                systemctl restart opendkim postfix dovecot
                postfix check
                systemctl is-active postfix opendkim dovecot
                echo "MTA services active."
                """), Duration.ofMinutes(3)));
        if (in.webmail()) {
            String login = in.webmailLogin();
            if (login == null || !LOGIN.matcher(login).matches() || List.of("root", "postfix", "opendkim", "dovecot")
                    .contains(login)) {
                throw new IllegalArgumentException("webmail login");
            }
            String webmailPackages = os.ubuntu() ? """
                    export DEBIAN_FRONTEND=noninteractive
                    echo "roundcube-core roundcube/dbconfig-install boolean true" | debconf-set-selections
                    echo "roundcube-core roundcube/database-type select sqlite3" | debconf-set-selections
                    apt-get -o DPkg::Lock::Timeout=300 install -y -q apache2 libapache2-mod-php roundcube roundcube-sqlite3 dovecot-imapd certbot python3-certbot-apache
                    a2enconf roundcube || true
                    systemctl restart apache2
                    """ : """
                    dnf install -y -q epel-release
                    dnf install -y -q httpd php php-fpm roundcubemail dovecot certbot python3-certbot-apache
                    systemctl enable --now httpd php-fpm
                    """;
            out.add(new Step("webmail", "Install Roundcube webmail and the mailbox", script("webmail",
                    webmailPackages + """
                    id '%1$s' >/dev/null 2>&1 || useradd -m '%1$s'
                    printf '%%s\\n' %2$s | chpasswd
                    install -d -m 0700 -o '%1$s' -g '%1$s' '/home/%1$s/Maildir'
                    systemctl enable --now dovecot
                    echo "Roundcube installed; mailbox %1$s ready. Point webmail.%3$s at this server and add HTTPS before use."
                    """.formatted(login, shellQuote(login + ":" + nullToEmpty(in.webmailPassword())), d)),
                    Duration.ofMinutes(20)));
        }
        out.add(new Step("dkim-check", "Check the DKIM key on the server", script("dkim-check", """
                test -s '%1$s/%2$s.private'
                if command -v openssl >/dev/null 2>&1; then
                  printf 'MASTERDB_DKIM_PUBLIC %%s\\n' "$(openssl pkey -in '%1$s/%2$s.private' -pubout -outform DER 2>/dev/null | base64 | tr -d '\\n')"
                else
                  echo MASTERDB_DKIM_NO_OPENSSL
                fi
                """.formatted(keys, SELECTOR)), Duration.ofMinutes(1)));
        out.add(new Step("dns", "Hand the DKIM key to the domain's DNS settings", null, Duration.ofSeconds(30)));
        return out;
    }

    /**
     * What the check step says: the public key the server derives from its
     * private key, "" when openssl isn't there to tell, null when unreadable.
     */
    static String serverPublicKey(String output) {
        for (String line : output.split("\\R")) {
            String l = line.trim();
            if (l.equals("MASTERDB_DKIM_NO_OPENSSL")) {
                return "";
            }
            if (l.startsWith("MASTERDB_DKIM_PUBLIC ")) {
                return l.substring(21).trim();
            }
        }
        return null;
    }

    /** The "OS mismatch: ..." line of the first step's output, if any. */
    static String mismatch(String output) {
        return output.lines().map(String::trim).filter(l -> l.startsWith(MISMATCH)).findFirst().orElse(null);
    }

    private static String script(String key, String body) {
        return "#!/usr/bin/env bash\n" + MARKER + key + "\nset -euo pipefail\n" + body;
    }

    private static String checked(String name) {
        if (name == null || name.length() > 253 || !NAME.matcher(name).matches() || name.contains("..")) {
            throw new IllegalArgumentException("not a host name");
        }
        return name;
    }

    static String shellQuote(String v) {
        return "'" + v.replace("'", "'\\''") + "'";
    }

    private static String nullToEmpty(String v) {
        return v == null ? "" : v;
    }
}
