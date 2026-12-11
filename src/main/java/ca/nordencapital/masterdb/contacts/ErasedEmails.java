package ca.nordencapital.masterdb.contacts;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;

/**
 * Right to be forgotten: an erased address is kept only as the hex SHA-256 of
 * its trimmed, lowercased form (the {@code contacts.email} form), in
 * {@code erased_emails} (V26). Java and SQL compute the same value.
 */
public final class ErasedEmails {

    /** The same hash in SQL, for a column or expression holding the lowercased address. */
    public static String sql(String column) {
        return "encode(sha256(convert_to(" + column + ", 'UTF8')), 'hex')";
    }

    private ErasedEmails() {
    }

    public static String hash(String email) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(email.trim().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
