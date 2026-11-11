package ca.nordencapital.masterdb.mta;

import ca.nordencapital.masterdb.crypto.SecretCipher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

/**
 * The DKIM key of a server's MTA, made in the app as the old app did: a
 * 2048-bit RSA key per server and domain. The private key is stored encrypted
 * with ENCRYPTION_KEY (SecretCipher, bound to the server and domain), sent to
 * the server only inside the install script over the trusted SSH connection,
 * and never returned, logged or written to the install log. A re-install
 * reuses it unless a new one is asked for (or the domain changed).
 */
@Service
public class DkimKeyService {

    private final JdbcTemplate jdbc;
    private final SecretCipher cipher;
    private final Clock clock;

    public DkimKeyService(JdbcTemplate jdbc, SecretCipher cipher, Clock clock) {
        this.jdbc = jdbc;
        this.cipher = cipher;
        this.clock = clock;
    }

    /** What an install needs: the public key for DNS, the private key (PEM) for the server. */
    public record Key(String publicKey, String privatePem, boolean reused) {
        @Override
        public String toString() {
            return "Key[public=" + publicKey.substring(0, 16) + "…, reused=" + reused + "]";
        }
    }

    private record Saved(String domain, String publicKey, String privateEnc) {
    }

    /**
     * The key for an install of {@code domain} on this server: the saved one,
     * or a new one when there is none, the domain changed, or {@code fresh}.
     * Call inside the install's start transaction.
     */
    public Key forInstall(long serverId, UUID serverPublicId, String domain, boolean fresh) {
        Saved saved = saved(serverId);
        if (saved != null && !fresh && saved.domain().equals(domain)) {
            return new Key(saved.publicKey(), decrypt(serverPublicId, domain, saved.privateEnc()), true);
        }
        KeyPair pair = generate();
        String publicKey = Base64.getEncoder().encodeToString(pair.getPublic().getEncoded());
        String pem = pem(pair.getPrivate().getEncoded());
        String enc = cipher.encrypt(pem.getBytes(StandardCharsets.UTF_8), context(serverPublicId, domain));
        Timestamp now = Timestamp.from(clock.instant());
        jdbc.update("insert into mta_dkim_keys (server_id, domain_name, selector, public_key, private_key_enc, "
                + "created_at) values (?, ?, ?, ?, ?, ?) on conflict (server_id) do update set domain_name = "
                + "excluded.domain_name, selector = excluded.selector, public_key = excluded.public_key, "
                + "private_key_enc = excluded.private_key_enc, created_at = excluded.created_at", serverId, domain,
                MtaPlan.SELECTOR, publicKey, enc, now);
        return new Key(publicKey, pem, false);
    }

    /** The saved key, decrypted, for the install job; null if there is none for this domain. */
    public Key load(long serverId, UUID serverPublicId, String domain) {
        Saved saved = saved(serverId);
        if (saved == null || !saved.domain().equals(domain)) {
            return null;
        }
        return new Key(saved.publicKey(), decrypt(serverPublicId, domain, saved.privateEnc()), true);
    }

    public boolean has(long serverId) {
        return saved(serverId) != null;
    }

    private Saved saved(long serverId) {
        List<Saved> found = jdbc.query("select domain_name, public_key, private_key_enc from mta_dkim_keys where "
                + "server_id = ?", (rs, n) -> new Saved(rs.getString(1), rs.getString(2), rs.getString(3)), serverId);
        return found.isEmpty() ? null : found.getFirst();
    }

    private String decrypt(UUID serverPublicId, String domain, String enc) {
        return new String(cipher.decrypt(enc, context(serverPublicId, domain)), StandardCharsets.UTF_8);
    }

    static String context(UUID serverPublicId, String domain) {
        return "dkim:" + serverPublicId + ":" + domain;
    }

    static KeyPair generate() {
        try {
            KeyPairGenerator rsa = KeyPairGenerator.getInstance("RSA");
            rsa.initialize(2048);
            return rsa.generateKeyPair();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("RSA is not available", e);
        }
    }

    /** PKCS#8 PEM, as the old app wrote it (OpenDKIM reads it). */
    static String pem(byte[] pkcs8) {
        return "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(pkcs8)
                + "\n-----END PRIVATE KEY-----\n";
    }
}
