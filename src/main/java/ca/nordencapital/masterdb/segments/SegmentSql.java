package ca.nordencapital.masterdb.segments;

import ca.nordencapital.masterdb.consent.ConsentSql;
import ca.nordencapital.masterdb.validation.Freshness;
import ca.nordencapital.masterdb.web.error.BadRequestException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Turns a {@link SegmentDefinition} into one set-based query,
 * {@code select c.id from contacts c where …}: every condition is an AND of
 * EXISTS / NOT EXISTS / IN over indexed join keys, which Postgres turns into
 * semi- and anti-joins (hash joins on big sets), never a loop per contact.
 * Public ids are resolved to internal ids of the workspace first and written
 * into the SQL as numbers; everything else is a parameter.
 */
@Component
public class SegmentSql {

    private final JdbcTemplate jdbc;
    private final Freshness freshness;
    private final Clock clock;

    public SegmentSql(JdbcTemplate jdbc, Freshness freshness, Clock clock) {
        this.jdbc = jdbc;
        this.freshness = freshness;
        this.clock = clock;
    }

    /** The query and its parameters, in order. */
    public record Built(String sql, List<Object> args) {
    }

    /**
     * {@code strict}: an id that isn't in the workspace is a 400 (saving, previewing). Not strict (an old version,
     * an export): a deleted tag or list simply matches nobody ("has any of"), or is ignored ("has none of").
     */
    public Built build(SegmentDefinition d, long workspace, boolean strict) {
        List<String> where = new ArrayList<>();
        List<Object> args = new ArrayList<>();
        List<Long> brandIds = resolve("brands", "select id from brands where workspace_id = " + workspace
                + " and public_id = ?", d.brands(), strict);
        if (!d.brands().isEmpty() && brandIds.isEmpty()) {
            return new Built("select c.id from contacts c where false", List.of());
        }
        // Linked to the workspace (or to one of the chosen brands), first source if asked.
        StringBuilder link = new StringBuilder("exists (select 1 from contact_brands cb where cb.contact_id = c.id and "
                + "cb.workspace_id = " + workspace);
        if (!brandIds.isEmpty()) {
            link.append(" and cb.brand_id in (").append(csv(brandIds)).append(")");
        }
        if (d.firstSource() != null) {
            link.append(" and cb.source_type = ?");
            args.add(d.firstSource());
        }
        where.add(link.append(")").toString());

        if (!d.tags().isEmpty()) {
            List<Long> ids = resolve("tags", "select id from tags where workspace_id = " + workspace
                    + " and public_id = ?", d.tags(), strict);
            where.add(ids.isEmpty() ? "false" : "exists (select 1 from contact_tags ct where ct.contact_id = c.id and "
                    + "ct.tag_id in (" + csv(ids) + "))");
        }
        if (!d.withoutTags().isEmpty()) {
            List<Long> ids = resolve("withoutTags", "select id from tags where workspace_id = " + workspace
                    + " and public_id = ?", d.withoutTags(), strict);
            if (!ids.isEmpty()) {
                where.add("not exists (select 1 from contact_tags nt where nt.contact_id = c.id and nt.tag_id in ("
                        + csv(ids) + "))");
            }
        }
        if (!d.lists().isEmpty()) {
            List<Long> ids = resolve("lists", "select id from lists where workspace_id = " + workspace
                    + " and kind = 'CHECK' and public_id = ?", d.lists(), strict);
            where.add(ids.isEmpty() ? "false" : "exists (select 1 from list_members lm where lm.contact_id = c.id and "
                    + "lm.list_id in (" + csv(ids) + "))");
        }
        if (!d.domains().isEmpty()) {
            where.add("c.domain in (" + d.domains().stream().map(x -> "?").collect(Collectors.joining(",")) + ")");
            args.addAll(d.domains());
        }
        if (!d.freshness().isEmpty()) {
            List<String> any = new ArrayList<>();
            Timestamp cutoff = freshness.cutoffTs();
            for (String f : d.freshness()) {
                switch (f) {
                    case "FRESH" -> {
                        any.add("c.validated_at >= ?");
                        args.add(cutoff);
                    }
                    case "STALE" -> {
                        any.add("c.validated_at < ?");
                        args.add(cutoff);
                    }
                    default -> any.add("c.validated_at is null");
                }
            }
            where.add("(" + String.join(" or ", any) + ")");
        }
        if (!d.validation().isEmpty()) {
            List<String> cats = d.validation().stream().filter(v -> !v.equals("NONE")).toList();
            List<String> any = new ArrayList<>();
            if (!cats.isEmpty()) {
                any.add("c.validation_category in (" + cats.stream().map(x -> "?").collect(Collectors.joining(","))
                        + ")");
                args.addAll(cats);
            }
            if (d.validation().contains("NONE")) {
                any.add("c.validation_category is null");
            }
            where.add("(" + String.join(" or ", any) + ")");
        }
        // Consent and Do Not Email are judged for the chosen brands, or every brand of the workspace.
        List<Long> scope = brandIds.isEmpty() ? jdbc.queryForList("select id from brands where workspace_id = ?",
                Long.class, workspace) : brandIds;
        String scopeCsv = scope.isEmpty() ? "-1" : csv(scope);
        if (d.consent() != null) {
            String valid = ConsentSql.validContactIds(workspace, scopeCsv);
            where.add(d.consent().equals("VALID") ? "c.id in (" + valid + ")"
                    : "not exists (select 1 from (" + valid + ") nv where nv.contact_id = c.id)");
            args.add(Timestamp.from(clock.instant()));
        }
        if (d.doNotEmail() != null) {
            String blocked = "exists (select 1 from suppressions bs where bs.email = c.email and " + blockedFor("bs",
                    workspace, scopeCsv) + ")";
            where.add(d.doNotEmail().equals("BLOCKED") ? blocked : "not " + blocked);
        }
        return new Built("select c.id from contacts c where " + String.join(" and ", where), args);
    }

    /**
     * For the rest of the current transaction: no nested-loop joins. Counts and exports over a whole workspace
     * join big sets; right after a bulk insert the planner's statistics are stale (autovacuum's ANALYZE comes a
     * minute later) and its row estimates can be off by 10,000x, which makes it pick a loop per contact (measured:
     * 618 s instead of under a second for 100,000 contacts). With hash and merge joins only, the time stays linear
     * whatever the statistics say. Needs a transaction (SET LOCAL).
     */
    public static void setBased(JdbcTemplate jdbc) {
        jdbc.execute("set local enable_nestloop = off");
    }

    /** Condition on suppression alias {@code s}: active, and global, this business, or one of these brands. */
    public static String blockedFor(String s, long workspace, String brandCsv) {
        return s + ".removed_at is null and (" + s + ".scope = 'GLOBAL' or (" + s + ".workspace_id = " + workspace
                + " and (" + s + ".scope = 'WORKSPACE' or " + s + ".brand_id in (" + brandCsv + "))))";
    }

    private List<Long> resolve(String field, String sql, List<UUID> ids, boolean strict) {
        List<Long> out = new ArrayList<>();
        for (UUID id : ids) {
            List<Long> found = jdbc.queryForList(sql, Long.class, id);
            if (found.isEmpty()) {
                if (strict) {
                    throw BadRequestException.validation(field, id + " is not in this workspace");
                }
            } else {
                out.add(found.getFirst());
            }
        }
        return out;
    }

    static String csv(List<Long> ids) {
        return ids.stream().map(String::valueOf).collect(Collectors.joining(","));
    }
}
