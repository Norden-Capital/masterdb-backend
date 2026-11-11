package ca.nordencapital.masterdb.dns.domain;

import ca.nordencapital.masterdb.activity.ActivityAction;
import ca.nordencapital.masterdb.activity.ActivityLog;
import ca.nordencapital.masterdb.activity.ActivityLog.Party;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import ca.nordencapital.masterdb.dns.namecheap.NamecheapAccountService;
import ca.nordencapital.masterdb.dns.namecheap.NamecheapAccountService.AccountRef;
import ca.nordencapital.masterdb.dns.namecheap.NamecheapClient;
import ca.nordencapital.masterdb.dns.namecheap.NamecheapClient.AccountDomain;
import ca.nordencapital.masterdb.web.error.ApiException;
import ca.nordencapital.masterdb.web.error.BadRequestException;
import ca.nordencapital.masterdb.web.error.ErrorCode;
import ca.nordencapital.masterdb.web.error.ConflictException;
import ca.nordencapital.masterdb.web.error.NotFoundException;
import ca.nordencapital.masterdb.web.paging.PageResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Domains (DNS job 2): add by hand, import from Namecheap, list, delete. */
@Service
public class DomainService {

    public static final int IMPORT_MAX = 500;
    private static final Logger log = LoggerFactory.getLogger(DomainService.class);

    /** API sort field → SQL. Nulls (manual domains, never checked) always last. */
    static final Map<String, String> SORT_COLUMNS = Map.of(
            "name", "name",
            "source", "source",
            "expiresAt", "nc_expires",
            "createdAt", "created_at",
            "healthStatus", "health_rank");

    private final JdbcTemplate jdbc;
    private final NamecheapAccountService account;
    private final NamecheapClient namecheap;
    private final ActivityLog activity;
    private final Clock clock;
    private final TransactionTemplate tx;

    public DomainService(JdbcTemplate jdbc, NamecheapAccountService account, NamecheapClient namecheap,
            ActivityLog activity, Clock clock, PlatformTransactionManager transactions) {
        this.tx = new TransactionTemplate(transactions);
        this.jdbc = jdbc;
        this.account = account;
        this.namecheap = namecheap;
        this.activity = activity;
        this.clock = clock;
    }

    public enum Source { MANUAL, NAMECHEAP }

    public enum Expiry {
        /** Namecheap says expired, or the date has passed. */
        EXPIRED,
        /** Expires within 30 days. */
        DAYS_30,
        /** Expires within 90 days. */
        DAYS_90,
        /** No expiry known (manual domains). */
        UNKNOWN
    }

    public enum HealthFilter { OK, PROBLEM, ERROR, UNCHECKED }

    public record DomainItem(UUID publicId, String name, Source source, LocalDate registeredAt,
            LocalDate expiresAt, Boolean expired, Boolean autoRenew, Boolean locked, Boolean usesNamecheapDns,
            Instant namecheapSyncedAt, String healthStatus, Instant healthCheckedAt, Instant createdAt,
            Instant updatedAt, AccountLink namecheapAccount) {
    }

    /** The Namecheap account a domain's records go through; absent = not linked (can't be written). */
    public record AccountLink(UUID publicId, String label) {
    }

    /** Internal: with the database ids ({@code accountId} null = not linked). */
    public record Domain(long id, DomainItem item, Long accountId) {
    }

    /** @param account only domains linked to this Namecheap account */
    public record Filter(String q, Source source, Expiry expiry, HealthFilter health, UUID account) {
        public Filter(String q, Source source, Expiry expiry, HealthFilter health) {
            this(q, source, expiry, health, null);
        }
    }

    /** One domain of the Namecheap account, for the import modal. */
    public record AccountDomainView(String name, LocalDate expiresAt, boolean expired, boolean autoRenew,
            boolean locked, boolean usesNamecheapDns, boolean alreadyAdded) {
    }

    public record ImportResult(List<String> added, List<String> updated, List<String> skipped) {
    }

    static final String SELECT = "select d.*, case d.health_status when 'PROBLEM' then 0 when 'ERROR' then 1 "
            + "when 'OK' then 2 else 3 end as health_rank, na.public_id as nc_account_public_id, "
            + "na.label as nc_account_label from domains d left join namecheap_accounts na "
            + "on na.id = d.namecheap_account_id";

    static final RowMapper<Domain> ROW = (rs, n) -> new Domain(rs.getLong("id"), new DomainItem(
            rs.getObject("public_id", UUID.class), rs.getString("name"), Source.valueOf(rs.getString("source")),
            date(rs.getDate("nc_created")), date(rs.getDate("nc_expires")), (Boolean) rs.getObject("nc_expired"),
            (Boolean) rs.getObject("nc_auto_renew"), (Boolean) rs.getObject("nc_locked"),
            (Boolean) rs.getObject("nc_uses_namecheap_dns"), instant(rs.getTimestamp("nc_synced_at")),
            rs.getString("health_status"), instant(rs.getTimestamp("health_checked_at")),
            instant(rs.getTimestamp("created_at")), instant(rs.getTimestamp("updated_at")),
            rs.getObject("nc_account_public_id") == null ? null
                    : new AccountLink(rs.getObject("nc_account_public_id", UUID.class), rs.getString("nc_account_label"))),
            (Long) rs.getObject("namecheap_account_id"));

    @Transactional(readOnly = true)
    public PageResponse<DomainItem> list(Filter filter, Pageable pageable) {
        List<Object> args = new ArrayList<>();
        String where = where(filter, args);
        Long total = jdbc.queryForObject("select count(*) from domains d" + where, Long.class, args.toArray());
        StringBuilder order = new StringBuilder(" order by ");
        for (Sort.Order o : pageable.getSort()) {
            order.append(SORT_COLUMNS.get(o.getProperty())).append(o.isAscending() ? " asc" : " desc")
                    .append(" nulls last, ");
        }
        order.append("name asc");
        args.add(pageable.getPageSize());
        args.add(pageable.getOffset());
        List<DomainItem> items = jdbc.query("select * from (" + SELECT + ") d" + where + order + " limit ? offset ?",
                ROW, args.toArray()).stream().map(Domain::item).toList();
        long count = total == null ? 0 : total;
        int pages = (int) ((count + pageable.getPageSize() - 1) / pageable.getPageSize());
        return new PageResponse<>(items, pageable.getPageNumber(), pageable.getPageSize(), count, pages);
    }

    private String where(Filter f, List<Object> args) {
        List<String> parts = new ArrayList<>();
        if (f.q() != null && !f.q().isBlank()) {
            parts.add("d.name like ? escape '\\'");
            args.add("%" + f.q().trim().toLowerCase().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
                    + "%");
        }
        if (f.source() != null) {
            parts.add("d.source = ?");
            args.add(f.source().name());
        }
        if (f.expiry() != null) {
            LocalDate today = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC);
            switch (f.expiry()) {
                case EXPIRED -> {
                    parts.add("(d.nc_expired or d.nc_expires < ?)");
                    args.add(Date.valueOf(today));
                }
                case DAYS_30, DAYS_90 -> {
                    parts.add("d.nc_expires >= ? and d.nc_expires <= ? and not coalesce(d.nc_expired, false)");
                    args.add(Date.valueOf(today));
                    args.add(Date.valueOf(today.plusDays(f.expiry() == Expiry.DAYS_30 ? 30 : 90)));
                }
                case UNKNOWN -> parts.add("d.nc_expires is null");
            }
        }
        if (f.account() != null) {
            parts.add("d.namecheap_account_id = (select id from namecheap_accounts where public_id = ?)");
            args.add(f.account());
        }
        if (f.health() != null) {
            if (f.health() == HealthFilter.UNCHECKED) {
                parts.add("d.health_status is null");
            } else {
                parts.add("d.health_status = ?");
                args.add(f.health().name());
            }
        }
        return parts.isEmpty() ? "" : " where " + String.join(" and ", parts);
    }

    @Transactional(readOnly = true)
    public Domain find(UUID publicId) {
        List<Domain> found = jdbc.query("select * from (" + SELECT + ") d where d.public_id = ?", ROW, publicId);
        if (found.isEmpty()) {
            throw new NotFoundException("This domain is not in MasterDB.");
        }
        return found.getFirst();
    }

    @Transactional(readOnly = true)
    public List<Domain> all() {
        return jdbc.query(SELECT + " order by d.name", ROW);
    }

    @Transactional
    public DomainItem addManual(AuthPrincipal caller, String input) {
        String name = DomainNames.normalize(input);
        if (name == null) {
            throw BadRequestException.validation("name", "must be a domain name like example.com (no http://, no path)");
        }
        Timestamp now = Timestamp.from(clock.instant());
        try {
            jdbc.update("insert into domains (name, source, created_at, updated_at) values (?, 'MANUAL', ?, ?)",
                    name, now, now);
        } catch (DuplicateKeyException e) {
            throw new ConflictException(name + " is already in MasterDB.");
        }
        Domain d = byName(name);
        activity.record(ActivityAction.DOMAIN_ADDED, Party.of(caller), party(d), Map.of("source", "MANUAL"));
        log.info("domain added by hand: {} by {}", name, caller.userPublicId());
        return d.item();
    }

    /**
     * Every domain on one Namecheap account (the only one when {@code accountId} is null and there is
     * exactly one), each marked when it is already in MasterDB.
     */
    public List<AccountDomainView> namecheapDomains(UUID accountId) {
        AccountRef acc = account.choose(accountId);
        List<AccountDomain> remote = namecheap.allDomains(account.credentials(acc.id()));
        Set<String> present = new HashSet<>(jdbc.queryForList("select name from domains", String.class));
        return remote.stream().map(d -> new AccountDomainView(d.name(), d.expires(), d.expired(), d.autoRenew(),
                d.locked(), d.usesNamecheapDns(), present.contains(d.name()))).toList();
    }

    /**
     * Imports only the selected names. The list is fetched again, so only
     * names really on the account are accepted (400 otherwise). New names are
     * added as NAMECHEAP; names already present get fresh Namecheap metadata
     * and are linked to this account, and a MANUAL one becomes NAMECHEAP (it is
     * on the account, so its records can now be managed).
     */
    public ImportResult importSelected(AuthPrincipal caller, UUID accountId, List<String> names) {
        if (names == null || names.isEmpty()) {
            throw BadRequestException.validation("names", "select at least one domain");
        }
        if (names.size() > IMPORT_MAX) {
            throw BadRequestException.validation("names", "at most " + IMPORT_MAX + " at a time");
        }
        Set<String> wanted = new LinkedHashSet<>();
        for (String n : names) {
            String v = DomainNames.normalize(n);
            if (v == null) {
                throw BadRequestException.validation("names", "contains something that is not a domain name");
            }
            wanted.add(v);
        }
        AccountRef acc = account.choose(accountId);
        Map<String, AccountDomain> remote = new LinkedHashMap<>();
        namecheap.allDomains(account.credentials(acc.id())).forEach(d -> remote.put(d.name(), d));
        List<String> missing = wanted.stream().filter(n -> !remote.containsKey(n)).toList();
        if (!missing.isEmpty()) {
            throw BadRequestException.validation("names", "not on the Namecheap account " + acc.label() + ": "
                    + String.join(", ", missing.subList(0, Math.min(5, missing.size()))));
        }
        // The Namecheap call above runs outside any transaction; only the writes are in one.
        return tx.execute(status -> save(caller, acc, wanted, remote));
    }

    /**
     * Links a domain to a Namecheap account (its records are then read and
     * written through it), moves it to another one, or unlinks it
     * ({@code accountId} null: it can't be written until linked again).
     * Linking checks that the domain is on that account and refreshes its
     * Namecheap data; the source (how it was added) stays as it is.
     */
    public DomainItem setAccount(AuthPrincipal caller, UUID domainId, UUID accountId) {
        Domain d = find(domainId);
        String from = d.item().namecheapAccount() == null ? "" : d.item().namecheapAccount().label();
        if (accountId == null) {
            return tx.execute(status -> {
                jdbc.update("update domains set namecheap_account_id = null, updated_at = ? where id = ?",
                        Timestamp.from(clock.instant()), d.id());
                activity.record(ActivityAction.DOMAIN_ACCOUNT_CHANGED, Party.of(caller), party(d),
                        Map.of("from", from, "to", ""));
                log.info("domain {} unlinked from its namecheap account by {}", d.item().name(),
                        caller.userPublicId());
                return find(domainId).item();
            });
        }
        AccountRef acc = account.ref(accountId);
        AccountDomain remote = namecheap.allDomains(account.credentials(acc.id())).stream()
                .filter(r -> r.name().equals(d.item().name())).findFirst()
                .orElseThrow(() -> BadRequestException.validation("accountId",
                        d.item().name() + " is not on the Namecheap account " + acc.label()));
        return tx.execute(status -> {
            Timestamp now = Timestamp.from(clock.instant());
            jdbc.update("update domains set namecheap_account_id = ?, nc_created = ?, nc_expires = ?, "
                            + "nc_expired = ?, nc_locked = ?, nc_auto_renew = ?, nc_uses_namecheap_dns = ?, "
                            + "nc_synced_at = ?, updated_at = ? where id = ?", acc.id(), sqlDate(remote.created()),
                    sqlDate(remote.expires()), remote.expired(), remote.locked(), remote.autoRenew(),
                    remote.usesNamecheapDns(), now, now, d.id());
            activity.record(ActivityAction.DOMAIN_ACCOUNT_CHANGED, Party.of(caller), party(d),
                    Map.of("from", from, "to", acc.label()));
            log.info("domain {} linked to namecheap account {} by {}", d.item().name(), acc.publicId(),
                    caller.userPublicId());
            return find(domainId).item();
        });
    }

    private ImportResult save(AuthPrincipal caller, AccountRef acc, Set<String> wanted,
            Map<String, AccountDomain> remote) {
        Timestamp now = Timestamp.from(clock.instant());
        List<String> added = new ArrayList<>();
        List<String> updated = new ArrayList<>();
        for (String name : wanted) {
            AccountDomain d = remote.get(name);
            int changed = jdbc.update("update domains set source = 'NAMECHEAP', namecheap_account_id = ?, "
                            + "nc_created = ?, nc_expires = ?, nc_expired = ?, nc_locked = ?, nc_auto_renew = ?, "
                            + "nc_uses_namecheap_dns = ?, nc_synced_at = ?, updated_at = ? where name = ?",
                    acc.id(), sqlDate(d.created()), sqlDate(d.expires()), d.expired(), d.locked(), d.autoRenew(),
                    d.usesNamecheapDns(), now, now, name);
            if (changed == 0) {
                jdbc.update("insert into domains (name, source, namecheap_account_id, nc_created, nc_expires, "
                                + "nc_expired, nc_locked, nc_auto_renew, nc_uses_namecheap_dns, nc_synced_at, "
                                + "created_at, updated_at) values (?, 'NAMECHEAP', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                        name, acc.id(), sqlDate(d.created()), sqlDate(d.expires()), d.expired(), d.locked(),
                        d.autoRenew(), d.usesNamecheapDns(), now, now, now);
                added.add(name);
            } else {
                updated.add(name);
            }
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("added", added.subList(0, Math.min(40, added.size())));
        details.put("addedCount", added.size());
        details.put("updatedCount", updated.size());
        details.put("account", acc.label());
        activity.record(ActivityAction.DOMAINS_IMPORTED, Party.of(caller), acc.party(), details);
        log.info("domains imported from namecheap: {} added, {} refreshed, by {}", added.size(), updated.size(),
                caller.userPublicId());
        return new ImportResult(added, updated, List.of());
    }

    @Transactional
    public void delete(AuthPrincipal caller, UUID publicId) {
        Domain d = find(publicId);
        // Old app's rule: a domain used by a server or an MTA can't be removed (no silent unlinking).
        List<String> users = jdbc.queryForList("select distinct s.name from servers s where s.domain_id = ? "
                + "or (s.mta_installed_at is not null and s.mta_domain = ?) union select s.name from mta_installs m "
                + "join servers s on s.id = m.server_id where m.domain_id = ? and m.status in ('QUEUED', 'RUNNING') "
                + "order by 1", String.class, d.id(), d.item().name(), d.id());
        if (!users.isEmpty()) {
            throw new InUse(users);
        }
        jdbc.update("delete from domains where id = ?", d.id());
        activity.record(ActivityAction.DOMAIN_DELETED, Party.of(caller), party(d),
                Map.of("source", d.item().source().name()));
        log.info("domain deleted: {} by {}", d.item().name(), caller.userPublicId());
    }

    /**
     * 409 DOMAIN_IN_USE: a server is linked to the domain, has its MTA installed for it, or is installing
     * one; {@code servers} lists their names.
     */
    static class InUse extends ApiException {
        private final List<String> servers;

        InUse(List<String> servers) {
            super(HttpStatus.CONFLICT, ErrorCode.DOMAIN_IN_USE, "Used by server" + (servers.size() == 1 ? " " : "s ")
                    + String.join(", ", servers) + ". Unlink " + (servers.size() == 1 ? "it" : "them")
                    + " first (server page: domain and MTA).", null);
            this.servers = List.copyOf(servers);
        }

        @Override
        public Map<String, Object> getProperties() {
            return Map.of("servers", servers);
        }
    }

    private Domain byName(String name) {
        return jdbc.query("select * from (" + SELECT + ") d where d.name = ?", ROW, name).getFirst();
    }

    public static Party party(Domain d) {
        return new Party(d.item().publicId(), d.item().name());
    }

    private static Date sqlDate(LocalDate d) {
        return d == null ? null : Date.valueOf(d);
    }

    private static LocalDate date(java.sql.Date d) {
        return d == null ? null : d.toLocalDate();
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
