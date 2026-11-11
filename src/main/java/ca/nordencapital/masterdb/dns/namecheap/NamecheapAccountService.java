package ca.nordencapital.masterdb.dns.namecheap;

import ca.nordencapital.masterdb.activity.ActivityAction;
import ca.nordencapital.masterdb.activity.ActivityLog;
import ca.nordencapital.masterdb.activity.ActivityLog.Party;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import ca.nordencapital.masterdb.crypto.SecretCipher;
import ca.nordencapital.masterdb.web.error.ApiException;
import ca.nordencapital.masterdb.web.error.BadRequestException;
import ca.nordencapital.masterdb.web.error.ConflictException;
import ca.nordencapital.masterdb.web.error.ErrorCode;
import ca.nordencapital.masterdb.web.error.FieldViolation;
import ca.nordencapital.masterdb.web.error.NotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Namecheap accounts (several, since 2026-11-10; V21). Each API key is
 * encrypted with {@link SecretCipher} and is <b>write-only</b>: it can be set,
 * replaced or removed with its account, never read back through the API. It
 * is decrypted only by {@link #credentials(long)} for a Namecheap call.
 *
 * <p>The first account (lowest id) also answers the old single-account calls
 * ({@code legacy*}), so the website keeps working until it shows the table.
 */
@Service
public class NamecheapAccountService {

    /** key_context 1: the V8 account, encrypted with the shared context before V21. */
    static final String LEGACY_KEY_CONTEXT = "namecheap:api-key";
    static final Pattern USER = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    static final Pattern KEY = Pattern.compile("[A-Za-z0-9]{16,128}");
    static final String DEFAULT_LABEL = "Namecheap";
    private static final Logger log = LoggerFactory.getLogger(NamecheapAccountService.class);

    private final JdbcTemplate jdbc;
    private final SecretCipher cipher;
    private final NamecheapClient client;
    private final ActivityLog activity;
    private final Clock clock;

    public NamecheapAccountService(JdbcTemplate jdbc, SecretCipher cipher, NamecheapClient client,
            ActivityLog activity, Clock clock) {
        this.jdbc = jdbc;
        this.cipher = cipher;
        this.client = client;
        this.activity = activity;
        this.clock = clock;
    }

    /**
     * One account for the table. Never the key, not even part of it.
     *
     * @param clientIp       the IP actually sent (the account's own, or the default)
     * @param customClientIp true when the account sets its own
     * @param domainCount    domains read and written through this account
     */
    public record AccountItem(UUID publicId, String label, String apiUser, String username, boolean apiKeySet,
            String clientIp, boolean customClientIp, String environment, Instant createdAt, Instant updatedAt,
            LastTest lastTest, long domainCount) {
    }

    /** Add or change; {@code apiKey} blank = keep (required when adding); blank client IP = the default. */
    public record AccountInput(String label, String apiUser, String username, String apiKey, String clientIp,
            String environment) {
        @Override
        public String toString() {
            return "AccountInput[label=" + label + ", apiUser=" + apiUser + ", apiKey=(hidden)]";
        }
    }

    /** The old single-account answer (GET /dns/namecheap/account), for the first account. */
    public record AccountView(boolean configured, String apiUser, String username, boolean apiKeySet,
            String clientIp, Instant createdAt, Instant updatedAt, LastTest lastTest) {
    }

    public record LastTest(Instant at, boolean ok, String message) {
    }

    /** Result of "Test connection": a result, not an error, so the page can show either. */
    public record TestResult(boolean ok, String code, String message, Integer domainCount) {
    }

    /** Internal handle: database id, public id, label. */
    public record AccountRef(long id, UUID publicId, String label) {
        public Party party() {
            return new Party(publicId, label);
        }
    }

    private record Row(long id, UUID publicId, String label, String apiUser, String username, String keyEnc,
            int keyContext, String clientIp, String environment, Instant createdAt, Instant updatedAt,
            Instant lastTestAt, Boolean lastTestOk, String lastTestMessage, long domainCount) {
        AccountRef ref() {
            return new AccountRef(id, publicId, label);
        }
    }

    private static final String SELECT = "select a.*, (select count(*) from domains d where d.namecheap_account_id "
            + "= a.id) as domain_count from namecheap_accounts a";

    private static final RowMapper<Row> ROW = (rs, i) -> new Row(rs.getLong("id"),
            rs.getObject("public_id", UUID.class), rs.getString("label"), rs.getString("api_user"),
            rs.getString("username"), rs.getString("api_key_enc"), rs.getInt("key_context"),
            rs.getString("client_ip"), rs.getString("environment"), rs.getTimestamp("created_at").toInstant(),
            rs.getTimestamp("updated_at").toInstant(),
            rs.getTimestamp("last_test_at") == null ? null : rs.getTimestamp("last_test_at").toInstant(),
            (Boolean) rs.getObject("last_test_ok"), rs.getString("last_test_message"), rs.getLong("domain_count"));

    // ---- accounts ------------------------------------------------------------------

    @Transactional(readOnly = true)
    public List<AccountItem> list() {
        return jdbc.query(SELECT + " order by lower(a.label)", ROW).stream().map(this::item).toList();
    }

    @Transactional(readOnly = true)
    public AccountItem get(UUID publicId) {
        return item(row(publicId));
    }

    @Transactional
    public AccountItem create(AuthPrincipal caller, AccountInput input) {
        Valid v = validate(input, true);
        UUID publicId = UUID.randomUUID();
        Timestamp now = Timestamp.from(clock.instant());
        try {
            jdbc.update("insert into namecheap_accounts (public_id, label, api_user, username, api_key_enc, "
                            + "key_context, client_ip, environment, created_at, updated_at) values (?,?,?,?,?,2,?,?,?,?)",
                    publicId, v.label, v.apiUser, v.username, encrypt(v.apiKey, publicId), v.clientIp, v.environment,
                    now, now);
        } catch (DuplicateKeyException e) {
            throw duplicate(e, v);
        }
        Row saved = row(publicId);
        recordSaved(caller, saved, true, true);
        return item(saved);
    }

    @Transactional
    public AccountItem update(AuthPrincipal caller, UUID publicId, AccountInput input) {
        Row existing = row(publicId);
        Valid v = validate(input, false);
        boolean keyReplaced = !v.apiKey.isEmpty();
        Timestamp now = Timestamp.from(clock.instant());
        try {
            if (keyReplaced) {
                // A new key is bound to this account; the last test meant the old one.
                jdbc.update("update namecheap_accounts set label = ?, api_user = ?, username = ?, client_ip = ?, "
                                + "environment = ?, api_key_enc = ?, key_context = 2, updated_at = ?, last_test_at = null, "
                                + "last_test_ok = null, last_test_message = null where id = ?", v.label, v.apiUser,
                        v.username, v.clientIp, v.environment, encrypt(v.apiKey, existing.publicId()), now,
                        existing.id());
            } else {
                jdbc.update("update namecheap_accounts set label = ?, api_user = ?, username = ?, client_ip = ?, "
                                + "environment = ?, updated_at = ? where id = ?", v.label, v.apiUser, v.username,
                        v.clientIp, v.environment, now, existing.id());
            }
        } catch (DuplicateKeyException e) {
            throw duplicate(e, v);
        }
        Row saved = row(publicId);
        recordSaved(caller, saved, false, keyReplaced);
        return item(saved);
    }

    /** 409 NAMECHEAP_ACCOUNT_IN_USE while domains use it: move or unlink them first. */
    @Transactional
    public void delete(AuthPrincipal caller, UUID publicId) {
        Row r = row(publicId);
        if (r.domainCount() > 0) {
            throw new InUse(r.domainCount());
        }
        jdbc.update("delete from namecheap_accounts where id = ?", r.id());
        activity.record(ActivityAction.NAMECHEAP_ACCOUNT_REMOVED, Party.of(caller), r.ref().party(),
                Map.of("label", r.label()));
        log.info("namecheap account {} removed by {}", r.publicId(), caller.userPublicId());
    }

    /** Calls namecheap.domains.getList (first page) with this account and remembers the outcome. */
    public TestResult test(AuthPrincipal caller, UUID publicId) {
        Row r = row(publicId);
        TestResult result;
        try {
            NamecheapClient.DomainList list = client.firstPage(credentials(r));
            result = new TestResult(true, null, "Connected. Namecheap lists " + list.totalItems() + " domain"
                    + (list.totalItems() == 1 ? "" : "s") + " on this account.", list.totalItems());
        } catch (NamecheapException e) {
            result = new TestResult(false, e.getCode().name(), e.getMessage(), null);
        }
        String message = result.message().length() > 300 ? result.message().substring(0, 300) : result.message();
        jdbc.update("update namecheap_accounts set last_test_at = ?, last_test_ok = ?, last_test_message = ? "
                + "where id = ?", Timestamp.from(clock.instant()), result.ok(), message, r.id());
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("ok", result.ok());
        if (result.code() != null) {
            details.put("code", result.code());
        }
        activity.record(ActivityAction.NAMECHEAP_CONNECTION_TESTED, Party.of(caller), r.ref().party(), details);
        return result;
    }

    /** For a Namecheap call through this account. */
    @Transactional(readOnly = true)
    public NamecheapCredentials credentials(long accountId) {
        List<Row> rows = jdbc.query(SELECT + " where a.id = ?", ROW, accountId);
        if (rows.isEmpty()) {
            throw new NotFoundException("This Namecheap account no longer exists.");
        }
        return credentials(rows.getFirst());
    }

    @Transactional(readOnly = true)
    public AccountRef ref(UUID publicId) {
        return row(publicId).ref();
    }

    /**
     * The account an import or a domain link uses: the one asked for, or the
     * only one when there is exactly one. 409 NAMECHEAP_NOT_CONFIGURED without
     * any, 400 on {@code accountId} when there are several and none was chosen.
     */
    @Transactional(readOnly = true)
    public AccountRef choose(UUID publicId) {
        if (publicId != null) {
            return ref(publicId);
        }
        List<Row> all = jdbc.query(SELECT + " order by a.id", ROW);
        if (all.isEmpty()) {
            throw NamecheapException.notConfigured();
        }
        if (all.size() > 1) {
            throw BadRequestException.validation("accountId", "choose which Namecheap account");
        }
        return all.getFirst().ref();
    }

    // ---- the old single-account calls: the first account -------------------------------

    @Transactional(readOnly = true)
    public AccountView legacyView() {
        Row r = first();
        if (r == null) {
            return new AccountView(false, null, null, false, client.clientIp(), null, null, null);
        }
        AccountItem i = item(r);
        return new AccountView(true, i.apiUser(), i.username(), true, i.clientIp(), i.createdAt(), i.updatedAt(),
                i.lastTest());
    }

    /** Adds the first account (label "Namecheap") or changes it, keeping its label, client IP and environment. */
    @Transactional
    public AccountView legacySave(AuthPrincipal caller, String apiUser, String username, String apiKey) {
        Row r = first();
        if (r == null) {
            create(caller, new AccountInput(DEFAULT_LABEL, apiUser, username, apiKey, null, null));
        } else {
            update(caller, r.publicId(), new AccountInput(r.label(), apiUser, username, apiKey, r.clientIp(),
                    r.environment()));
        }
        return legacyView();
    }

    @Transactional
    public void legacyRemove(AuthPrincipal caller) {
        Row r = first();
        if (r == null) {
            throw new NotFoundException("No Namecheap account is saved.");
        }
        delete(caller, r.publicId());
    }

    public TestResult legacyTest(AuthPrincipal caller) {
        Row r = first();
        if (r == null) {
            throw NamecheapException.notConfigured();
        }
        return test(caller, r.publicId());
    }

    // ---- helpers -------------------------------------------------------------------

    private record Valid(String label, String apiUser, String username, String apiKey, String clientIp,
            String environment) {
    }

    private Valid validate(AccountInput in, boolean adding) {
        String label = in.label() == null ? "" : in.label().trim();
        String user = in.apiUser() == null ? "" : in.apiUser().trim();
        String name = in.username() == null || in.username().isBlank() ? user : in.username().trim();
        String key = in.apiKey() == null ? "" : in.apiKey().trim();
        String ip = in.clientIp() == null || in.clientIp().isBlank() ? null : in.clientIp().trim();
        String env = in.environment() == null || in.environment().isBlank() ? "production"
                : in.environment().trim().toLowerCase(Locale.ROOT);
        List<FieldViolation> errors = new ArrayList<>();
        if (label.isEmpty() || label.length() > 80) {
            errors.add(new FieldViolation("label", "must be 1 to 80 characters"));
        }
        if (!USER.matcher(user).matches()) {
            errors.add(new FieldViolation("apiUser", "must be 1 to 64 letters, digits, dots, dashes or underscores"));
        }
        if (!USER.matcher(name).matches()) {
            errors.add(new FieldViolation("username", "must be 1 to 64 letters, digits, dots, dashes or underscores"));
        }
        if (key.isEmpty() && adding) {
            errors.add(new FieldViolation("apiKey", "is required"));
        } else if (!key.isEmpty() && !KEY.matcher(key).matches()) {
            // Never echo the value.
            errors.add(new FieldViolation("apiKey", "must be 16 to 128 letters and digits (copy it from Namecheap)"));
        }
        if (ip != null && !NamecheapProperties.isIpv4(ip)) {
            errors.add(new FieldViolation("clientIp", "must be an IPv4 address, or empty for the server's IP"));
        }
        if (!env.equals("production") && !env.equals("sandbox")) {
            errors.add(new FieldViolation("environment", "must be production or sandbox"));
        }
        if (!errors.isEmpty()) {
            throw BadRequestException.validation(errors);
        }
        return new Valid(label, user, name, key, ip, env);
    }

    private static ConflictException duplicate(DuplicateKeyException e, Valid v) {
        String text = String.valueOf(e.getMostSpecificCause().getMessage());
        return text.contains("uq_namecheap_accounts_label")
                ? new ConflictException("An account labelled \"" + v.label + "\" already exists.")
                : new ConflictException("API user " + v.apiUser + " is already saved for " + v.environment + ".");
    }

    private void recordSaved(AuthPrincipal caller, Row r, boolean added, boolean keyReplaced) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("label", r.label());
        details.put("apiUser", r.apiUser());
        details.put("username", r.username());
        details.put("environment", r.environment());
        details.put("clientIp", r.clientIp() == null ? "" : r.clientIp());
        details.put("added", added);
        details.put("keyReplaced", keyReplaced);
        activity.record(ActivityAction.NAMECHEAP_ACCOUNT_SAVED, Party.of(caller), r.ref().party(), details);
        log.info("namecheap account {} {} (key {}) by {}", r.publicId(), added ? "added" : "changed",
                keyReplaced ? "set" : "kept", caller.userPublicId());
    }

    private NamecheapCredentials credentials(Row r) {
        String context = r.keyContext() == 1 ? LEGACY_KEY_CONTEXT : context(r.publicId());
        String key = new String(cipher.decrypt(r.keyEnc(), context), StandardCharsets.UTF_8);
        return new NamecheapCredentials(r.apiUser(), r.username(), key,
                r.clientIp() == null ? client.clientIp() : r.clientIp(), "sandbox".equals(r.environment()));
    }

    private String encrypt(String key, UUID publicId) {
        return cipher.encrypt(key.getBytes(StandardCharsets.UTF_8), context(publicId));
    }

    static String context(UUID publicId) {
        return LEGACY_KEY_CONTEXT + ":" + publicId;
    }

    private AccountItem item(Row r) {
        LastTest last = r.lastTestAt() == null ? null
                : new LastTest(r.lastTestAt(), Boolean.TRUE.equals(r.lastTestOk()), r.lastTestMessage());
        return new AccountItem(r.publicId(), r.label(), r.apiUser(), r.username(), true,
                r.clientIp() == null ? client.clientIp() : r.clientIp(), r.clientIp() != null, r.environment(),
                r.createdAt(), r.updatedAt(), last, r.domainCount());
    }

    private Row row(UUID publicId) {
        List<Row> rows = jdbc.query(SELECT + " where a.public_id = ?", ROW, publicId);
        if (rows.isEmpty()) {
            throw new NotFoundException("This Namecheap account does not exist.");
        }
        return rows.getFirst();
    }

    private Row first() {
        List<Row> rows = jdbc.query(SELECT + " order by a.id limit 1", ROW);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    /** 409 NAMECHEAP_ACCOUNT_IN_USE. */
    static class InUse extends ApiException {
        InUse(long domains) {
            super(HttpStatus.CONFLICT, ErrorCode.NAMECHEAP_ACCOUNT_IN_USE, domains + " domain"
                    + (domains == 1 ? " uses" : "s use") + " this account. Move them to another account or unlink "
                    + "them on their domain page first.", null);
        }
    }
}
