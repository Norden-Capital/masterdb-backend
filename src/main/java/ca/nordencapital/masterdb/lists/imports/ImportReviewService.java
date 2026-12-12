package ca.nordencapital.masterdb.lists.imports;

import ca.nordencapital.masterdb.activity.ActivityAction;
import ca.nordencapital.masterdb.activity.ActivityLog;
import ca.nordencapital.masterdb.activity.ActivityLog.Party;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import ca.nordencapital.masterdb.contacts.ContactLinker;
import ca.nordencapital.masterdb.lists.ListRow;
import ca.nordencapital.masterdb.lists.ListRow.Status;
import ca.nordencapital.masterdb.lists.ListService;
import ca.nordencapital.masterdb.lists.ListService.ListView;
import ca.nordencapital.masterdb.web.error.BadRequestException;
import ca.nordencapital.masterdb.web.error.ConflictException;
import ca.nordencapital.masterdb.web.paging.PageResponse;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The review of a consent-checked import: the rows the check held (blocked
 * for the list's brand, or no valid consent where the brand requires it),
 * releasing or dropping them with a note, and committing the import.
 *
 * <p>Before the commit (list in REVIEW) a decision only marks the rows; the
 * commit imports the clean rows and the released ones. After it (list READY)
 * a released row is added to the list at once, after its last member. A
 * released address that is blocked stays blocked: releasing never lifts a
 * Do Not Email block.
 */
@Service
public class ImportReviewService {

    public static final int MAX_SEQS = 1000;
    public static final int NOTE_MAX = 500;

    private final JdbcTemplate jdbc;
    private final ListService lists;
    private final ListImporter importer;
    private final ContactLinker linker;
    private final ActivityLog activity;
    private final Clock clock;
    private final TransactionTemplate tx;

    public ImportReviewService(JdbcTemplate jdbc, ListService lists, ListImporter importer, ContactLinker linker,
            ActivityLog activity, Clock clock, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.lists = lists;
        this.importer = importer;
        this.linker = linker;
        this.activity = activity;
        this.clock = clock;
        this.tx = new TransactionTemplate(transactions);
    }

    public enum Reason { BLOCKED, NO_CONSENT }

    public enum HoldStatus { HELD, RELEASED, DROPPED }

    /** One held row: its place among the file's valid rows, the address, why, and what was decided. */
    public record HeldRow(int seq, String email, Reason reason, HoldStatus status, Instant heldAt, Instant decidedAt,
            String decidedBy, String note, Integer memberSeq) {
    }

    /** Which held rows a decision is about: a reason, some rows, or both (rows of that reason). */
    public record Selection(Reason reason, List<Integer> seqs, String note) {
    }

    /** How many rows a decision changed, and the list after it. */
    public record Decision(int rows, ListView list) {
    }

    static final RowMapper<HeldRow> HELD = (rs, n) -> new HeldRow(rs.getInt("seq"), rs.getString("email"),
            Reason.valueOf(rs.getString("reason")), HoldStatus.valueOf(rs.getString("status")),
            rs.getTimestamp("held_at").toInstant(), ts(rs.getTimestamp("decided_at")), rs.getString("decided_by"),
            rs.getString("note"), (Integer) rs.getObject("member_seq"));

    // ---- read --------------------------------------------------------------------

    public PageResponse<HeldRow> held(UUID publicId, Reason reason, HoldStatus status, String q, Pageable pageable) {
        ListRow l = lists.find(publicId);
        List<Object> args = new ArrayList<>();
        args.add(l.id());
        StringBuilder where = new StringBuilder(" where list_id = ?");
        if (reason != null) {
            where.append(" and reason = ?");
            args.add(reason.name());
        }
        if (status != null) {
            where.append(" and status = ?");
            args.add(status.name());
        }
        if (q != null && !q.isBlank()) {
            where.append(" and norm like ? escape '\\'");
            args.add(like(q));
        }
        Long total = jdbc.queryForObject("select count(*) from list_held_rows" + where, Long.class, args.toArray());
        args.add(pageable.getPageSize());
        args.add(pageable.getOffset());
        List<HeldRow> items = jdbc.query("select * from list_held_rows" + where + " order by seq limit ? offset ?",
                HELD, args.toArray());
        long count = total == null ? 0 : total;
        int pages = (int) ((count + pageable.getPageSize() - 1) / pageable.getPageSize());
        return new PageResponse<>(items, pageable.getPageNumber(), pageable.getPageSize(), count, pages);
    }

    // ---- commit ------------------------------------------------------------------

    /**
     * The user saw the review and imports the clean rows (and the released
     * ones). The file is read and checked once more in the background (a block
     * added since is still held), then saved; rows still held stay held.
     */
    public ListView commit(AuthPrincipal caller, UUID publicId) {
        ListRow l = lists.find(publicId);
        if (l.status() != Status.REVIEW) {
            throw new ConflictException(l.status() == Status.READY ? "This import is already committed."
                    : "This list is not waiting for review.");
        }
        tx.executeWithoutResult(s -> {
            Timestamp now = Timestamp.from(clock.instant());
            int n = jdbc.update("update lists set status = 'QUEUED', reviewed_at = ?, reviewed_by = ?, import_phase = "
                    + "null, import_done = 0, import_total = 0, updated_at = ? where id = ? and status = 'REVIEW'", now,
                    cut(caller.email(), 254), now, l.id());
            if (n == 0) {
                throw new ConflictException("This list is not waiting for review.");
            }
            int[] counts = counts(l.id());
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("list", l.publicId().toString());
            d.put("clean", l.cleanRows());
            d.put("released", counts[1]);
            d.put("held", counts[0]);
            d.put("dropped", counts[2]);
            activity.record(ActivityAction.LIST_IMPORT_COMMITTED, Party.of(caller), Party.label(l.name()), d);
        });
        importer.wake();
        return lists.view(lists.find(publicId));
    }

    /** {held, released, dropped} rows of a list. */
    private int[] counts(long listId) {
        int[] c = {0, 0, 0};
        jdbc.query("select status, count(*) from list_held_rows where list_id = ? group by status", rs -> {
            c[HoldStatus.valueOf(rs.getString(1)).ordinal()] = rs.getInt(2);
        }, listId);
        return c;
    }

    // ---- decisions ---------------------------------------------------------------

    /** Releases held rows: imported after all (at once on a ready list, else at the commit). */
    public Decision release(AuthPrincipal caller, UUID publicId, Selection sel) {
        return decide(caller, publicId, sel, HoldStatus.RELEASED);
    }

    /** Drops held rows: never imported (the decision and its note are kept). */
    public Decision drop(AuthPrincipal caller, UUID publicId, Selection sel) {
        return decide(caller, publicId, sel, HoldStatus.DROPPED);
    }

    private Decision decide(AuthPrincipal caller, UUID publicId, Selection sel, HoldStatus to) {
        ListRow found = lists.find(publicId);
        String note = sel.note() == null ? "" : sel.note().strip();
        if (note.isEmpty()) {
            throw BadRequestException.validation("note", "say why (it is kept with the decision)");
        }
        if (note.length() > NOTE_MAX) {
            throw BadRequestException.validation("note", "is longer than " + NOTE_MAX + " characters");
        }
        Set<Integer> seqs = sel.seqs() == null ? Set.of() : new LinkedHashSet<>(sel.seqs());
        if (sel.reason() == null && seqs.isEmpty()) {
            throw BadRequestException.validation("seqs", "choose rows or a reason");
        }
        if (seqs.size() > MAX_SEQS) {
            throw BadRequestException.validation("seqs", "at most " + MAX_SEQS + " rows at a time");
        }
        Integer rows = tx.execute(s -> {
            // One decision at a time per list (and never while the importer saves it).
            ListRow l = jdbc.query("select * from lists where id = ? for update", ListRow.MAPPER, found.id())
                    .getFirst();
            if (l.status() != Status.REVIEW && l.status() != Status.READY) {
                throw new ConflictException(l.status().busy() ? "This list is being imported. Try again once it is "
                        + "done." : "This list has no held rows to decide on.");
            }
            List<Object> args = new ArrayList<>();
            StringBuilder where = new StringBuilder("list_id = ? and status = 'HELD'");
            args.add(l.id());
            if (sel.reason() != null) {
                where.append(" and reason = ?");
                args.add(sel.reason().name());
            }
            if (!seqs.isEmpty()) {
                where.append(" and seq = any (?)");
                args.add(seqs.toArray(new Integer[0]));
            }
            Timestamp now = Timestamp.from(clock.instant());
            List<Object> upd = new ArrayList<>(List.of(to.name(), now, cut(caller.email(), 254), note));
            upd.addAll(args);
            List<Integer> changed = jdbc.query(con -> {
                var ps = con.prepareStatement("update list_held_rows set status = ?, decided_at = ?, decided_by = ?, "
                        + "note = ? where " + where + " returning seq");
                for (int i = 0; i < upd.size(); i++) {
                    Object v = upd.get(i);
                    if (v instanceof Integer[] arr) {
                        ps.setArray(i + 1, con.createArrayOf("integer", arr));
                    } else {
                        ps.setObject(i + 1, v);
                    }
                }
                return ps;
            }, (rs, n) -> rs.getInt(1));
            if (changed.isEmpty()) {
                return 0;
            }
            if (to == HoldStatus.RELEASED && l.status() == Status.READY) {
                append(l, changed, now);
            }
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("list", l.publicId().toString());
            if (sel.reason() != null) {
                d.put("reason", sel.reason().name());
            }
            d.put("rows", changed.size());
            d.put("note", cut(note, 300));
            activity.record(to == HoldStatus.RELEASED ? ActivityAction.LIST_ROWS_RELEASED
                    : ActivityAction.LIST_ROWS_DROPPED, Party.of(caller), Party.label(l.name()), d);
            return changed.size();
        });
        return new Decision(rows == null ? 0 : rows, lists.view(lists.find(publicId)));
    }

    /**
     * Adds released rows to a ready list after its last member (file order
     * among them), as the import would have: contacts created when new, the
     * "added to list" entries and the brand link; then the parts and counts.
     */
    private void append(ListRow l, List<Integer> seqs, Timestamp now) {
        Integer[] arr = seqs.toArray(new Integer[0]);
        jdbc.update("delete from list_import_rows where list_id = ?", l.id());
        jdbc.update(con -> {
            var ps = con.prepareStatement("insert into list_import_rows (list_id, seq, email, norm, domain, fields) "
                    + "select list_id, seq, email, norm, domain, fields from list_held_rows where list_id = ? and seq "
                    + "= any (?)");
            ps.setLong(1, l.id());
            ps.setArray(2, con.createArrayOf("integer", arr));
            return ps;
        });
        Integer maxSeq = jdbc.queryForObject("select max(seq) from list_import_rows where list_id = ?", Integer.class,
                l.id());
        int from = seqs.stream().mapToInt(Integer::intValue).min().orElse(1);
        int to = maxSeq == null ? from : maxSeq;
        linker.createFromImport(l.id(), from, to, now);
        int base = l.records();
        int split = l.splitSize();
        String dedupe = l.removeDuplicates() ? " and not exists (select 1 from list_members x join contacts xc on "
                + "xc.id = x.contact_id where x.list_id = s.list_id and xc.email = s.norm) and not exists (select 1 "
                + "from list_import_rows d where d.list_id = s.list_id and d.norm = s.norm and d.seq < s.seq)" : "";
        List<int[]> added = jdbc.query("insert into list_members (list_id, seq, part_no, contact_id, email, fields) "
                + "select ?, (? + s.rn)::int, case when ? > 0 then ((? + s.rn - 1) / ? + 1)::int else 1 end, c.id, "
                + "s.email, s.fields from (select s.*, row_number() over (order by s.seq) as rn from list_import_rows s "
                + "where s.list_id = ?" + dedupe + ") s join contacts c on c.email = s.norm returning seq, part_no",
                (rs, n) -> new int[] {rs.getInt(1), rs.getInt(2)}, l.id(), base, split, base, Math.max(split, 1),
                l.id());
        // Which held row became which member (same order: file order).
        jdbc.update("update list_held_rows h set member_seq = x.member_seq from (select s.seq, ? + row_number() over "
                + "(order by s.seq) as member_seq from list_import_rows s where s.list_id = ?) x where h.list_id = ? and "
                + "h.seq = x.seq and ? = 0", base, l.id(), l.id(), l.removeDuplicates() ? 1 : 0);
        jdbc.update("delete from list_import_rows where list_id = ?", l.id());
        if (added.isEmpty()) {
            return;
        }
        int n = added.size();
        String brandName = l.brandId() == null ? null : jdbc.query("select name from brands where id = ?",
                (rs, i) -> rs.getString(1), l.brandId()).stream().findFirst().orElse(null);
        linker.imported(new ContactLinker.ListRef(l.id(), l.publicId(), l.name(), l.workspaceId(),
                brandName == null ? null : l.brandId(), brandName), base + 1, base + n, now);
        int firstPart = added.stream().mapToInt(a -> a[1]).min().orElse(1);
        jdbc.update("insert into list_parts (list_id, part_no, records, first_seq, last_seq) select ?, part_no, "
                + "count(*), min(seq), max(seq) from list_members where list_id = ? and part_no >= ? group by part_no on "
                + "conflict (list_id, part_no) do update set records = excluded.records, first_seq = excluded.first_seq, "
                + "last_seq = excluded.last_seq", l.id(), l.id(), firstPart);
        jdbc.update("update lists set records = records + ?, parts = (select count(*) from list_parts where list_id = ?), "
                + "updated_at = ? where id = ?", n, l.id(), now, l.id());
    }

    // ---- helpers -------------------------------------------------------------------

    static String like(String q) {
        return "%" + q.trim().toLowerCase(java.util.Locale.ROOT).replace("\\", "\\\\").replace("%", "\\%")
                .replace("_", "\\_") + "%";
    }

    private static String cut(String v, int max) {
        return v == null ? null : v.length() <= max ? v : v.substring(0, max);
    }

    private static Instant ts(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
