package ca.nordencapital.masterdb.contacts;

import ca.nordencapital.masterdb.donotemail.DoNotEmailService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * What validation writes into the contact records ("validated" entries and
 * freshness once a job completes, then the hard bounces on Do Not Email).
 * Lists add no contacts (Contacts → Import does, see {@code contacts.imports}).
 * Callers run these inside their own transaction (except {@link #validatedLater}).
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
