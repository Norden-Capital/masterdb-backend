package ca.nordencapital.masterdb.dns.namecheap;

/**
 * What every Namecheap call needs, for one account. Lives only in memory,
 * for one call; the key is decrypted just before and never logged
 * ({@link #toString()} hides it).
 *
 * @param clientIp the account's client IP, or the configured default
 * @param sandbox  true = the sandbox endpoint
 */
public record NamecheapCredentials(String apiUser, String username, String apiKey, String clientIp,
        boolean sandbox) {

    @Override
    public String toString() {
        return "NamecheapCredentials[apiUser=" + apiUser + ", username=" + username + ", apiKey=(hidden), clientIp="
                + clientIp + ", sandbox=" + sandbox + "]";
    }
}
