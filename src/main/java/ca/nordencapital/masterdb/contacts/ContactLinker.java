package ca.nordencapital.masterdb.contacts;

import ca.nordencapital.masterdb.activity.ActivityLog.Party;
import ca.nordencapital.masterdb.donotemail.DoNotEmailService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * What lists and validation write into the contact records, set-based so a
 * million-row import stays fast: new contacts (with their CREATED entry),
 * "added to list" entries, brand links with their first source, and
 * "validated" entries once a job completes. Callers run these inside their
 * own transaction (except {@link #validatedLater}).
 */
@Component
public class ContactLinker implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(ContactLinker.class);

    private final JdbcTemplate jdbc;
    private final DoNotEmailService doNotEmail;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "contact-timeline");
        t.setDaemon(true);
        return t;
    });

    public ContactLinker(JdbcTemplate jdbc, DoNotEmailService doNotEmail) {
        this.jdbc = jdbc;
        this.doNotEmail = doNotEmail;
    }

    /** The list a batch of members belongs to. {@code brandId} null = the list has no brand. */
    public record ListRef(long id, UUID publicId, String name, long workspaceId, Long brandId, String brandName) {
    }

    /**
     * Staging rows {@code fromSeq..toSeq} of an import become contacts (one per
     * address, existing ones reused); each new one gets a CREATED entry.
     */
    public int createFromImport(long listId, int fromSeq, int toSeq, Timestamp now) {
        return jdbc.update("with ins as (insert into contacts (email, domain, created_at, updated_at) select norm, "
                + "domain, ?, ? from list_import_rows where list_id = ? and seq between ? and ? on conflict (email) do "
                + "nothing returning id) insert into contact_events (contact_id, type, details, occurred_at) select id, "
                + "'CREATED', '{\"via\":\"LIST_IMPORT\"}'::jsonb, ? from ins", now, now, listId, fromSeq, toSeq, now);
    }

    /**
     * Members {@code fromSeq..toSeq} of the list were just imported: an
     * "added to list" entry each (once per contact and list), and, when the
     * list has a brand, the brand link.
     *
     * <p>The "once" check never depends on the planner's statistics: while the
     * list has no entry yet (a first import) there is nothing to check, and
     * otherwise the list's existing entries are read once into a hashed set.
     * (A per-row anti-join planned on stale statistics scanned the whole
     * timeline table for every member: quadratic on a first big import.)
     */
    public void imported(ListRef l, int fromSeq, int toSeq, Timestamp now) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("list", l.publicId().toString());
        d.put("listName", l.name());
        boolean any = Boolean.TRUE.equals(jdbc.queryForObject("select exists (select 1 from contact_events where "
                + "ref_id = ? and type = 'ADDED_TO_LIST')", Boolean.class, l.publicId()));
        String sql = "insert into contact_events (contact_id, workspace_id, brand_id, type, details, ref_id, "
                + "occurred_at) select d.contact_id, ?, ?::bigint, 'ADDED_TO_LIST', ?::jsonb, ?, ? from (select distinct "
                + "contact_id from list_members where list_id = ? and seq between ? and ?) d";
        if (any) {
            jdbc.update(sql + " where d.contact_id not in (select e.contact_id from contact_events e where e.ref_id = ? "
                    + "and e.type = 'ADDED_TO_LIST')", l.workspaceId(), l.brandId(), json(d), l.publicId(), now, l.id(),
                    fromSeq, toSeq, l.publicId());
        } else {
            jdbc.update(sql, l.workspaceId(), l.brandId(), json(d), l.publicId(), now, l.id(), fromSeq, toSeq);
        }
        if (l.brandId() != null) {
            link(l, fromSeq, toSeq, now, null);
        }
    }

    /**
     * Links the list's members (all of them when the range is null) to the
     * list's brand; contacts already linked keep their first source. Returns
     * how many were newly linked.
     */
    public int link(ListRef l, Integer fromSeq, Integer toSeq, Timestamp now, Party actor) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("brandName", l.brandName());
        d.put("source", "LIST_IMPORT");
        d.put("list", l.publicId().toString());
        d.put("listName", l.name());
        String range = fromSeq == null ? "" : " and seq between " + fromSeq + " and " + toSeq;
        return jdbc.update("with linked as (insert into contact_brands (contact_id, brand_id, workspace_id, "
                + "source_type, source_label, source_ref, first_seen_at) select d.contact_id, ?, ?, 'LIST_IMPORT', ?, ?, "
                + "? from (select distinct contact_id from list_members where list_id = ?" + range + ") d on conflict "
                + "do nothing returning contact_id) insert into contact_events (contact_id, workspace_id, brand_id, "
                + "type, details, ref_id, actor_public_id, actor_label, occurred_at) select contact_id, ?, ?, "
                + "'BRAND_LINKED', ?::jsonb, ?, ?::uuid, ?::varchar, ? from linked", l.brandId(), l.workspaceId(), cut(l.name(), 255),
                l.publicId(), now, l.id(), l.workspaceId(), l.brandId(), json(d), l.publicId(),
                actor == null ? null : actor.publicId(), actor == null ? null : cut(actor.label(), 254), now);
    }

    /**
     * After a validation job completed, in the background: a "validated" entry
     * per checked contact, then the hard-invalid addresses go on Do Not Email
     * ({@link DoNotEmailService#fromValidationJob}).
     */
    public void validatedLater(long jobId) {
        worker.submit(() -> {
            try {
                validated(jobId);
            } catch (RuntimeException e) {
                log.warn("validation job {}: contact timeline not updated: {}", jobId, e.toString());
            }
        });
    }

    /**
     * Writes the job's results into the timelines (replacing an earlier run of
     * the same job, after a retry). Addresses that are not contacts (a pasted
     * job) are skipped. Then the job's hard-invalid addresses are blocked
     * globally (once: a retry adds nothing). Returns the timeline entries written.
     */
    public int validated(long jobId) {
        List<UUID> job = jdbc.queryForList("select public_id from validation_jobs where id = ?", UUID.class, jobId);
        if (job.isEmpty()) {
            return 0;
        }
        jdbc.update("delete from contact_events where ref_id = ? and type = 'VALIDATED'", job.getFirst());
        int written = jdbc.update("insert into contact_events (contact_id, workspace_id, type, details, ref_id, occurred_at) "
                + "select c.id, j.workspace_id, 'VALIDATED', jsonb_build_object('category', e.category, 'job', "
                + "j.public_id::text, 'jobName', j.name), j.public_id, coalesce(e.checked_at, now()) from "
                + "validation_job_emails e join validation_jobs j on j.id = e.job_id left join list_members m on m.id = "
                + "e.member_id join contacts c on c.id = coalesce(m.contact_id, (select x.id from contacts x where "
                + "x.email = lower(e.email))) where e.job_id = ? and e.category is not null", jobId);
        freshen(jobId);
        try {
            doNotEmail.fromValidationJob(jobId);
        } catch (RuntimeException e) {
            log.warn("validation job {}: hard bounces not blocked: {}", jobId, e.toString());
        }
        return written;
    }

    /**
     * The job's conclusive results become the contacts' latest validation
     * (validated_at, validation_category), unless a contact already has a
     * newer one. UNKNOWN is not a result: it leaves the one before.
     */
    public int freshen(long jobId) {
        return jdbc.update("update contacts c set validated_at = x.checked_at, validation_category = x.category from "
                + "(select distinct on (lower(e.email)) lower(e.email) as email, coalesce(e.checked_at, now()) as "
                + "checked_at, e.category from validation_job_emails e where e.job_id = ? and e.category is not null "
                + "and e.category <> 'UNKNOWN' order by lower(e.email), e.checked_at desc nulls last, e.id desc) x where "
                + "c.email = x.email and (c.validated_at is null or c.validated_at <= x.checked_at)", jobId);
    }

    @Override
    public void destroy() {
        worker.shutdown();
        try {
            worker.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static String json(Map<String, ?> d) {
        return ca.nordencapital.masterdb.lists.ListRow.json(d);
    }

    static String cut(String v, int max) {
        return v == null ? null : v.length() <= max ? v : v.substring(0, max);
    }
}
