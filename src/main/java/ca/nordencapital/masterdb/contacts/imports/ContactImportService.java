package ca.nordencapital.masterdb.contacts.imports;

import ca.nordencapital.masterdb.activity.ActivityAction;
import ca.nordencapital.masterdb.activity.ActivityLog;
import ca.nordencapital.masterdb.activity.ActivityLog.Party;
import ca.nordencapital.masterdb.auth.session.AuthPrincipal;
import ca.nordencapital.masterdb.brands.BrandService;
import ca.nordencapital.masterdb.brands.BrandService.BrandRow;
import ca.nordencapital.masterdb.contacts.imports.ImportOptions.Existing;
import ca.nordencapital.masterdb.contacts.imports.ImportOptions.Field;
import ca.nordencapital.masterdb.lists.ListRow;
import ca.nordencapital.masterdb.lists.ListRow.Kind;
import ca.nordencapital.masterdb.lists.ListRow.Source;
import ca.nordencapital.masterdb.lists.ListRow.Status;
import ca.nordencapital.masterdb.lists.ListService;
import ca.nordencapital.masterdb.lists.imports.ListImporter;
import ca.nordencapital.masterdb.lists.imports.ListUploadService;
import ca.nordencapital.masterdb.lists.imports.ListUploadService.Preview;
import ca.nordencapital.masterdb.lists.imports.ListUploadService.UploadState;
import ca.nordencapital.masterdb.web.error.BadRequestException;
import ca.nordencapital.masterdb.web.error.ConflictException;
import ca.nordencapital.masterdb.web.paging.PageResponse;
import ca.nordencapital.masterdb.workspace.CurrentWorkspace;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.io.InputStream;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Contacts → Import: upload a file (or a Drive link), map its columns, review
 * the rows the check held, import. The file travels through the lists' upload
 * pipeline (an import is a {@code lists} row of kind IMPORT, see V34); this
 * service adds the mapping, the review and the views.
 *
 * <p>Statuses: UPLOADING / DOWNLOADING → MAPPING (choose the columns) →
 * QUEUED → IMPORTING (read and check every row) → REVIEW (nothing saved yet;
 * back to MAPPING is possible) → "Import" → QUEUED → IMPORTING (checked once
 * more, then written) → READY; or FAILED.
 *
 * <p>Held rows: Do Not Email (BLOCKED) and erased addresses are locked and
 * never imported. Rows without valid consent where the brand requires it
 * (NO_CONSENT) can be imported anyway (without consent: they still don't pass
 * audiences for that brand) or dropped, with a note; before the import a
 * decision only marks the rows, after it a row imported anyway is written at
 * once.
 */
@Service
public class ContactImportService {

    public static final int MAX_SEQS = 1000;
    public static final int NOTE_MAX = 500;

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final JdbcTemplate jdbc;
    private final ListService lists;
    private final ListUploadService uploads;
    private final ListImporter importer;
    private final ContactImportWriter writer;
    private final BrandService brands;
    private final ActivityLog activity;
    private final Clock clock;
    private final TransactionTemplate tx;

    public ContactImportService(JdbcTemplate jdbc, ListService lists, ListUploadService uploads, ListImporter importer,
            ContactImportWriter writer, BrandService brands, ActivityLog activity, Clock clock,
            PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.lists = lists;
        this.uploads = uploads;
        this.importer = importer;
        this.writer = writer;
        this.brands = brands;
        this.activity = activity;
        this.clock = clock;
        this.tx = new TransactionTemplate(transactions);
    }

    public enum Reason { BLOCKED, NO_CONSENT }

    public enum HoldStatus { HELD, RELEASED, DROPPED }

    // ---- views ---------------------------------------------------------------------

    public record BrandRef(UUID publicId, String name) {
    }

    /** Live numbers of a running step: {@code phase} READING (bytes), CHECKING, SAVING (rows). */
    public record Progress(String phase, long done, long total) {
    }

    /** The mapping as chosen: column index per field, the defaults and the choice for existing contacts. */
    public record Mapping(boolean hasHeader, List<String> columns, Map<Field, Integer> fields, BrandRef defaultBrand,
            String defaultSource, String defaultProof, Existing existing) {
    }

    /** Held rows of one reason: still held, imported anyway (released), dropped. */
    public record HoldCount(Reason reason, int held, int released, int dropped) {
    }

    /**
     * The check: {@code ready} = rows that will be imported (new contacts + updates of existing ones, rows imported
     * anyway included); {@code dropped} = invalid emails + duplicates in the file + rows with no or an unknown brand;
     * {@code erased} = addresses erased (right to be forgotten), never imported; holds per reason.
     */
    public record Review(long totalLines, int ready, int readyNew, int readyUpdates, long invalid, long duplicates,
            int unknownBrand, long dropped, long erased, List<HoldCount> holds, Instant reviewedAt, String reviewedBy) {
    }

    /** What the import did. */
    public record Result(int created, int updated, int consents, Instant importedAt) {
    }

    public record ImportView(UUID publicId, String fileName, Source source, Status status, String message,
            ListService.Upload upload, Progress progress, Mapping mapping, Review review, Result result,
            String createdBy, Instant createdAt) {
    }

    /** The upload's preview plus the server's guess of each column's field. */
    public record ImportPreview(String delimiter, boolean hasHeader, List<String> columns, List<List<String>> rows,
            List<Integer> emailsPerColumn, Map<Field, Integer> guess) {
    }

    /**
     * One held row: its place in the file, the address and name, the row's brand, why it is held (with a sentence
     * for the user), and what was decided. {@code locked}: never imported (Do Not Email).
     */
    public record HeldRow(int seq, String email, String firstName, String lastName, BrandRef brand, Reason reason,
            String detail, boolean locked, HoldStatus status, Instant heldAt, Instant decidedAt, String decidedBy,
            String note) {
    }

    public record Selection(Reason reason, List<Integer> seqs, String note) {
    }

    public record Decision(int rows, ImportView imported) {
    }

    /** The column choice (indexes are 0-based columns of the file). */
    public record MappingRequest(Boolean hasHeader, Map<Field, Integer> columns, UUID defaultBrandId,
            String defaultSource, String defaultProof, Existing existing) {
    }

    // ---- upload --------------------------------------------------------------------

    public ImportView create(AuthPrincipal caller, Source source, String fileName, Long fileSize, String driveUrl) {
        return view(uploads.createImport(caller, source, fileName, fileSize, driveUrl));
    }

    public UploadState state(UUID id) {
        return uploads.state(find(id));
    }

    public UploadState chunk(AuthPrincipal caller, UUID id, long offset, InputStream body) {
        return uploads.chunk(caller, id, Kind.IMPORT, offset, body);
    }

    public ImportPreview preview(UUID id) {
        ListRow l = find(id);
        Preview p = uploads.preview(l);
        List<String> header = p.hasHeader() && !p.rows().isEmpty() ? p.rows().getFirst() : List.of();
        return new ImportPreview(p.delimiter(), p.hasHeader(), p.columns(), p.rows(), p.emailsPerColumn(),
                ImportOptions.guess(header, p.emailColumn()));
    }

    // ---- map -------------------------------------------------------------------------

    /** The user's mapping: every row is read and checked in the background, then the import waits in REVIEW. */
    public ImportView map(AuthPrincipal caller, UUID id, MappingRequest req) {
        ListRow l = find(id);
        if (l.status() != Status.MAPPING) {
            throw new ConflictException(l.status().busy() ? "This file is being read. Wait until it is checked."
                    : "This import is not waiting for its columns.");
        }
        int width = Math.max(1, l.columns() == null ? 1 : l.columns().size());
        Map<Field, Integer> columns = new EnumMap<>(Field.class);
        Set<Integer> used = new HashSet<>();
        if (req.columns() != null) {
            for (Map.Entry<Field, Integer> e : req.columns().entrySet()) {
                if (e.getKey() == null || e.getValue() == null) {
                    continue;
                }
                int c = e.getValue();
                if (c < 0 || c >= width) {
                    throw BadRequestException.validation("columns." + e.getKey().name(), "must be a column of the "
                            + "file (0 to " + (width - 1) + ")");
                }
                if (!used.add(c)) {
                    throw BadRequestException.validation("columns." + e.getKey().name(), "this column is already "
                            + "imported as another field");
                }
                columns.put(e.getKey(), c);
            }
        }
        if (!columns.containsKey(Field.EMAIL)) {
            throw BadRequestException.validation("columns.EMAIL", "choose the column that holds the email address");
        }
        BrandRow brand = req.defaultBrandId() == null ? null : brands.usable("defaultBrandId", req.defaultBrandId());
        if (brand == null && !columns.containsKey(Field.BRAND)) {
            throw BadRequestException.validation("defaultBrandId", "choose a brand column or a default brand: every "
                    + "contact belongs to a brand");
        }
        String source = text("defaultSource", req.defaultSource(), ImportOptions.SOURCE_MAX);
        String proof = text("defaultProof", req.defaultProof(), ImportOptions.PROOF_MAX);
        boolean header = req.hasHeader() == null ? Boolean.TRUE.equals(l.hasHeader()) : req.hasHeader();
        ImportOptions o = new ImportOptions(header, columns, brand == null ? null : brand.id(), source, proof,
                req.existing() == null ? Existing.FILL_EMPTY : req.existing());
        List<String> names = l.columns() == null ? List.of() : l.columns();
        tx.executeWithoutResult(s -> {
            int n = jdbc.update("update lists set status = 'QUEUED', has_header = ?, email_column = ?, "
                    + "import_options = ?::jsonb, message = null, import_phase = null, import_done = 0, import_total = "
                    + "0, reviewed_at = null, reviewed_by = null, updated_at = ? where id = ? and status = 'MAPPING'",
                    header, o.emailColumn(), o.json(), Timestamp.from(clock.instant()), l.id());
            if (n == 0) {
                throw new ConflictException("This import is not waiting for its columns.");
            }
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("import", l.publicId().toString());
            d.put("emailColumn", o.emailColumn() < names.size() ? names.get(o.emailColumn()) : "Column "
                    + (o.emailColumn() + 1));
            d.put("fields", String.join(", ", columns.keySet().stream().map(Enum::name).toList()));
            if (brand != null) {
                d.put("defaultBrand", brand.name());
            }
            d.put("existing", o.existing().name());
            activity.record(ActivityAction.CONTACT_IMPORT_STARTED, Party.of(caller), Party.label(l.name()), d);
        });
        importer.wake();
        return view(find(id));
    }

    /** From REVIEW back to MAPPING ("Back to matching"): the check and its decisions are forgotten. */
    public ImportView remap(AuthPrincipal caller, UUID id) {
        ListRow l = find(id);
        tx.executeWithoutResult(s -> {
            int n = jdbc.update("update lists set status = 'MAPPING', import_phase = null, held_blocked = 0, "
                    + "held_no_consent = 0, clean_rows = 0, ready_new = 0, ready_updates = 0, unknown_brand = 0, "
                    + "updated_at = ? where id = ? and status = 'REVIEW'", Timestamp.from(clock.instant()), l.id());
            if (n == 0) {
                throw new ConflictException("Only an import waiting for review can go back to its columns.");
            }
            jdbc.update("delete from list_held_rows where list_id = ?", l.id());
        });
        return view(find(id));
    }

    // ---- review ------------------------------------------------------------------------

    public PageResponse<HeldRow> held(UUID id, Reason reason, HoldStatus status, String q, Pageable pageable) {
        ListRow l = find(id);
        List<Object> args = new ArrayList<>();
        args.add(l.id());
        StringBuilder where = new StringBuilder(" where h.list_id = ?");
        if (reason != null) {
            where.append(" and h.reason = ?");
            args.add(reason.name());
        }
        if (status != null) {
            where.append(" and h.status = ?");
            args.add(status.name());
        }
        if (q != null && !q.isBlank()) {
            where.append(" and h.norm like ? escape '\\'");
            args.add(like(q));
        }
        Long total = jdbc.queryForObject("select count(*) from list_held_rows h" + where, Long.class, args.toArray());
        List<Object> page = new ArrayList<>(args);
        page.add(pageable.getPageSize());
        page.add(pageable.getOffset());
        String block = "(select s.reason || '|' || s.scope || '|' || s.source || '|' || to_char(s.created_at at time "
                + "zone 'UTC', 'YYYY-MM-DD') || '|' || coalesce(sb.name, '') from suppressions s left join brands sb on "
                + "sb.id = s.brand_id where s.email = h.norm and s.removed_at is null and (s.scope = 'GLOBAL' or "
                + "(s.workspace_id = " + l.workspaceId() + " and (s.scope = 'WORKSPACE' or s.brand_id = h.brand_id))) "
                + "order by (s.scope = 'GLOBAL') desc, s.created_at limit 1)";
        List<HeldRow> items = jdbc.query("select h.*, b.public_id as brand_public_id, b.name as brand_name, "
                + "b.consent_required, exists (select 1 from consent_wordings w where w.brand_id = h.brand_id) as "
                + "has_wording, " + block + " as block from list_held_rows h left join brands b on b.id = h.brand_id"
                + where + " order by h.seq limit ? offset ?", (rs, n) -> {
                    Map<String, Object> c = values(rs.getString("contact"));
                    Reason r = Reason.valueOf(rs.getString("reason"));
                    String brandName = rs.getString("brand_name");
                    BrandRef brand = brandName == null ? null : new BrandRef(rs.getObject("brand_public_id",
                            UUID.class), brandName);
                    String detail = r == Reason.BLOCKED ? blockDetail(rs.getString("block"))
                            : consentDetail(c, brandName, rs.getBoolean("has_wording"));
                    return new HeldRow(rs.getInt("seq"), rs.getString("email"), (String) c.get("first"),
                            (String) c.get("last"), brand, r, detail, r == Reason.BLOCKED,
                            HoldStatus.valueOf(rs.getString("status")), rs.getTimestamp("held_at").toInstant(),
                            ts(rs.getTimestamp("decided_at")), rs.getString("decided_by"), rs.getString("note"));
                }, page.toArray());
        long count = total == null ? 0 : total;
        int pages = (int) ((count + pageable.getPageSize() - 1) / pageable.getPageSize());
        return new PageResponse<>(items, pageable.getPageNumber(), pageable.getPageSize(), count, pages);
    }

    /** "Bounced (list check, 2026-11-30)", "Unsubscribed from Brand, 2026-10-02", "Blocked by hand, …". */
    static String blockDetail(String block) {
        if (block == null) {
            return "On Do Not Email";
        }
        String[] p = block.split("\\|", -1);
        String reason = p[0];
        String scope = p[1];
        String source = p[2];
        String day = p[3];
        String brand = p.length > 4 ? p[4] : "";
        String where = switch (scope) {
            case "BRAND" -> " for " + brand;
            case "WORKSPACE" -> " for this business";
            default -> "";
        };
        return switch (reason) {
            case "HARD_BOUNCE" -> "Bounced (" + switch (source) {
                case "VALIDATION" -> "list check";
                case "FEED" -> "bounce feed";
                default -> "added by hand";
            } + ", " + day + ")";
            case "COMPLAINT" -> "Spam complaint, " + day;
            case "SPAM_TRAP" -> "Spam trap, " + day;
            case "UNSUBSCRIBE" -> "Unsubscribed" + where + ", " + day;
            default -> "Blocked by hand" + where + ", " + day;
        };
    }

    static String consentDetail(Map<String, Object> c, String brand, boolean hasWording) {
        String consent = (String) c.get("consent");
        String b = brand == null ? "this brand" : brand;
        if (consent == null) {
            return "Opt-in is empty";
        }
        return switch (consent) {
            case "NO" -> "Opt-in is “" + c.getOrDefault("consentRaw", "no") + "” for " + b;
            case "BAD" -> "Opt-in “" + c.get("consentRaw") + "” is not yes or no";
            case "BAD_DATE" -> "Opt-in date “" + c.get("consentDateRaw") + "” is not a date";
            default -> c.get("proof") == null ? "Opt-in is yes but there is no consent proof"
                    : hasWording ? "No valid consent for " + b : b + " has no consent wording to record it on";
        };
    }

    /** "Import N contacts": the rows are checked once more and written in the background. */
    public ImportView commit(AuthPrincipal caller, UUID id) {
        ListRow l = find(id);
        if (l.status() != Status.REVIEW) {
            throw new ConflictException(l.status() == Status.READY ? "This file is already imported."
                    : "This import is not waiting for review.");
        }
        tx.executeWithoutResult(s -> {
            Timestamp now = Timestamp.from(clock.instant());
            int n = jdbc.update("update lists set status = 'QUEUED', reviewed_at = ?, reviewed_by = ?, import_phase = "
                    + "null, import_done = 0, import_total = 0, updated_at = ? where id = ? and status = 'REVIEW'", now,
                    cut(caller.email(), 254), now, l.id());
            if (n == 0) {
                throw new ConflictException("This import is not waiting for review.");
            }
            int[] c = counts(l.id());
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("import", l.publicId().toString());
            d.put("ready", l.readyNew() + l.readyUpdates() + c[1]);
            d.put("importedAnyway", c[1]);
            d.put("held", c[0]);
            d.put("dropped", c[2]);
            activity.record(ActivityAction.CONTACT_IMPORT_COMMITTED, Party.of(caller), Party.label(l.name()), d);
        });
        importer.wake();
        return view(find(id));
    }

    /** Imports rows without consent anyway (at once when the file is already imported, else at the import). */
    public Decision release(AuthPrincipal caller, UUID id, Selection sel) {
        if (sel.reason() == Reason.BLOCKED) {
            throw BadRequestException.validation("reason", "Do Not Email rows are never imported");
        }
        return decide(caller, id, sel, HoldStatus.RELEASED);
    }

    /** Drops held rows: never imported (the decision and its note are kept). */
    public Decision drop(AuthPrincipal caller, UUID id, Selection sel) {
        return decide(caller, id, sel, HoldStatus.DROPPED);
    }

    private Decision decide(AuthPrincipal caller, UUID id, Selection sel, HoldStatus to) {
        ListRow found = find(id);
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
            // One decision at a time per import (and never while the importer writes it).
            ListRow l = jdbc.query("select * from lists where id = ? for update", ListRow.MAPPER, found.id())
                    .getFirst();
            if (l.status() != Status.REVIEW && l.status() != Status.READY) {
                throw new ConflictException(l.status().busy() ? "This file is being imported. Try again once it is "
                        + "done." : "This import has no held rows to decide on.");
            }
            List<Object> args = new ArrayList<>();
            StringBuilder where = new StringBuilder("list_id = ? and status = 'HELD'");
            args.add(l.id());
            if (to == HoldStatus.RELEASED) {
                where.append(" and reason = 'NO_CONSENT'");
            }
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
                append(l, changed, cut(caller.email(), 254), now);
            }
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("import", l.publicId().toString());
            if (sel.reason() != null) {
                d.put("reason", sel.reason().name());
            }
            d.put("rows", changed.size());
            d.put("note", cut(note, 300));
            activity.record(to == HoldStatus.RELEASED ? ActivityAction.CONTACT_IMPORT_ROWS_RELEASED
                    : ActivityAction.CONTACT_IMPORT_ROWS_DROPPED, Party.of(caller), Party.label(l.name()), d);
            return changed.size();
        });
        return new Decision(rows == null ? 0 : rows, view(find(id)));
    }

    /** Rows imported anyway after the import: written now, as the import would have (without consent). */
    private void append(ListRow l, List<Integer> seqs, String actor, Timestamp now) {
        Integer[] arr = seqs.toArray(new Integer[0]);
        jdbc.update("delete from list_import_rows where list_id = ?", l.id());
        jdbc.update(con -> {
            var ps = con.prepareStatement("insert into list_import_rows (list_id, seq, email, norm, domain, fields, "
                    + "brand_id, contact) select list_id, seq, email, norm, domain, fields, brand_id, contact from "
                    + "list_held_rows where list_id = ? and seq = any (?)");
            ps.setLong(1, l.id());
            ps.setArray(2, con.createArrayOf("integer", arr));
            return ps;
        });
        ImportOptions o = ImportOptions.parse(l.importOptions());
        int from = seqs.stream().mapToInt(Integer::intValue).min().orElse(1);
        int to = seqs.stream().mapToInt(Integer::intValue).max().orElse(from);
        ContactImportWriter.Written w = writer.save(l, o, from, to, actor, now);
        jdbc.update("delete from list_import_rows where list_id = ?", l.id());
        jdbc.update("update lists set records = records + ?, contacts_created = contacts_created + ?, contacts_updated "
                + "= contacts_updated + ?, consents_recorded = consents_recorded + ?, updated_at = ? where id = ?",
                w.created() + w.updated(), w.created(), w.updated(), w.consents(), now, l.id());
    }

    /** {held, released, dropped} rows of an import. */
    private int[] counts(long listId) {
        int[] c = {0, 0, 0};
        jdbc.query("select status, count(*) from list_held_rows where list_id = ? group by status", rs -> {
            c[HoldStatus.valueOf(rs.getString(1)).ordinal()] = rs.getInt(2);
        }, listId);
        return c;
    }

    // ---- list, view, cancel ----------------------------------------------------------------

    /** The current workspace's imports, newest first (the import page's history). */
    public PageResponse<ImportView> page(Pageable pageable) {
        long ws = CurrentWorkspace.id();
        Long total = jdbc.queryForObject("select count(*) from lists where workspace_id = ? and kind = 'IMPORT'",
                Long.class, ws);
        List<ImportView> items = jdbc.query("select * from lists where workspace_id = ? and kind = 'IMPORT' order by "
                + "created_at desc, id desc limit ? offset ?", ListRow.MAPPER, ws, pageable.getPageSize(),
                pageable.getOffset()).stream().map(this::view).toList();
        long count = total == null ? 0 : total;
        int pages = (int) ((count + pageable.getPageSize() - 1) / pageable.getPageSize());
        return new PageResponse<>(items, pageable.getPageNumber(), pageable.getPageSize(), count, pages);
    }

    public ImportView get(UUID id) {
        return view(find(id));
    }

    /**
     * Cancels an import that is not written yet (or removes a failed one from the history). Contacts are never
     * removed: an import that was written (or is being written) stays.
     */
    public void cancel(AuthPrincipal caller, UUID id) {
        ListRow l = find(id);
        if (l.status() == Status.READY || (l.reviewedAt() != null && l.status().busy())) {
            throw new ConflictException("This file is imported (or being imported): its contacts stay, and so does "
                    + "the import.");
        }
        lists.delete(caller, l, ActivityAction.CONTACT_IMPORT_CANCELLED);
    }

    ImportView view(ListRow l) {
        Progress progress = l.status() == Status.IMPORTING || l.status() == Status.QUEUED
                ? new Progress(l.importPhase() == null ? "QUEUED" : l.importPhase(), l.importDone(), l.importTotal())
                : null;
        ImportOptions o = ImportOptions.parse(l.importOptions());
        Mapping mapping = o == null ? null : new Mapping(o.hasHeader(), l.columns(), o.columns(),
                brand(o.defaultBrand()), o.defaultSource(), o.defaultProof(), o.existing());
        Review review = null;
        if (l.status() == Status.REVIEW || (l.status() == Status.READY || l.status() == Status.QUEUED
                || l.status() == Status.IMPORTING) && l.reviewedAt() != null) {
            Map<Reason, int[]> by = new LinkedHashMap<>();
            by.put(Reason.BLOCKED, new int[3]);
            by.put(Reason.NO_CONSENT, new int[3]);
            int[] released = {0, 0};
            jdbc.query("select h.reason, h.status, count(*), count(c.id) from list_held_rows h left join contacts c on "
                    + "c.email = h.norm where h.list_id = ? group by h.reason, h.status", rs -> {
                        HoldStatus st = HoldStatus.valueOf(rs.getString(2));
                        by.get(Reason.valueOf(rs.getString(1)))[st.ordinal()] = rs.getInt(3);
                        if (st == HoldStatus.RELEASED) {
                            released[0] += rs.getInt(3) - rs.getInt(4);
                            released[1] += rs.getInt(4);
                        }
                    }, l.id());
            List<HoldCount> holds = new ArrayList<>();
            by.forEach((r, c) -> holds.add(new HoldCount(r, c[0], c[1], c[2])));
            // Rows imported anyway are not among the clean rows of the check: add them (until the import is written).
            boolean written = l.status() == Status.READY;
            int readyNew = l.readyNew() + (written ? 0 : released[0]);
            int readyUpdates = l.readyUpdates() + (written ? 0 : released[1]);
            long dropped = l.invalid() + l.duplicates() + l.unknownBrand();
            review = new Review(l.totalLines(), readyNew + readyUpdates, readyNew, readyUpdates, l.invalid(),
                    l.duplicates(), l.unknownBrand(), dropped, l.erased(), holds, l.reviewedAt(), l.reviewedBy());
        }
        Result result = l.status() == Status.READY ? new Result(l.contactsCreated(), l.contactsUpdated(),
                l.consentsRecorded(), l.importedAt()) : null;
        return new ImportView(l.publicId(), l.name(), l.source(), l.status(), l.message(),
                new ListService.Upload(l.fileSize(), l.received()), progress, mapping, review, result, l.actorLabel(),
                l.createdAt());
    }

    private BrandRef brand(Long id) {
        if (id == null) {
            return null;
        }
        BrandRow b = brands.byId(id);
        return b == null ? null : new BrandRef(b.publicId(), b.name());
    }

    // ---- helpers -----------------------------------------------------------------------

    private ListRow find(UUID id) {
        return lists.find(id, Kind.IMPORT);
    }

    private static Map<String, Object> values(String json) {
        return json == null ? Map.of() : JSON.readValue(json, new TypeReference<LinkedHashMap<String, Object>>() { });
    }

    private static String text(String field, String value, int max) {
        String v = value == null ? "" : value.trim();
        if (v.length() > max) {
            throw BadRequestException.validation(field, "is longer than " + max + " characters");
        }
        return v.isEmpty() ? null : v;
    }

    static String like(String q) {
        return "%" + q.trim().toLowerCase(Locale.ROOT).replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
                + "%";
    }

    private static String cut(String v, int max) {
        return v == null ? null : v.length() <= max ? v : v.substring(0, max);
    }

    private static Instant ts(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
