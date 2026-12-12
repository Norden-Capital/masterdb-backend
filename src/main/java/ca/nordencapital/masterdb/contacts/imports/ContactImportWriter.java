package ca.nordencapital.masterdb.contacts.imports;

import ca.nordencapital.masterdb.contacts.imports.ImportOptions.Existing;
import ca.nordencapital.masterdb.lists.ListRow;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;

/**
 * Writes staged rows of a contacts import ({@code list_import_rows}, already
 * checked: only clean and released rows are left) into the contact records,
 * set-based so a big file is a few statements per chunk. Runs inside the
 * caller's transaction. Per chunk:
 * <ol>
 * <li>addresses that are already contacts: their empty fields are filled
 * (FILL_EMPTY) or the file's non-empty values replace theirs (OVERWRITE); each
 * change is an EDITED timeline entry ("before → after"), so nothing is lost;</li>
 * <li>new addresses become contacts (CREATED, via CONTACT_IMPORT);</li>
 * <li>every row's contact is linked to the row's brand (first source = the row's
 * source, else the file; contacts already linked keep their first source);</li>
 * <li>rows that give consent (yes, a proof, and a wording for the brand) get a
 * consent record on the brand's latest wording, dated by the file or now (not
 * twice for the same opt-in time);</li>
 * <li>list members with the same address (uploaded for a bounce check before)
 * now point to their contact.</li>
 * </ol>
 */
@Component
public class ContactImportWriter {

    private final JdbcTemplate jdbc;

    public ContactImportWriter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** What one chunk did. */
    public record Written(int created, int updated, int consents) {
        public Written plus(Written o) {
            return new Written(created + o.created, updated + o.updated, consents + o.consents);
        }
    }

    public static final Written NONE = new Written(0, 0, 0);

    /** Staged rows {@code fromSeq..toSeq} of the import. {@code actor}: who pressed "Import" (a label). */
    public Written save(ListRow l, ImportOptions o, int fromSeq, int toSeq, String actor, Timestamp now) {
        long id = l.id();
        String ref = l.publicId().toString();
        String rows = "select r.* from list_import_rows r where r.list_id = " + id + " and r.seq between " + fromSeq
                + " and " + toSeq;

        // 1. Existing contacts: fill or overwrite, with the change on the timeline.
        String set = o.existing() == Existing.OVERWRITE
                ? "first_name = coalesce(x.f1, c.first_name), last_name = coalesce(x.l1, c.last_name), phone = "
                        + "coalesce(x.p1, c.phone)"
                : "first_name = coalesce(c.first_name, x.f1), last_name = coalesce(c.last_name, x.l1), phone = "
                        + "coalesce(c.phone, x.p1)";
        String changes = o.existing() == Existing.OVERWRITE
                ? "(x.f1 is not null and x.f1 is distinct from c.first_name) or (x.l1 is not null and x.l1 is distinct "
                        + "from c.last_name) or (x.p1 is not null and x.p1 is distinct from c.phone)"
                : "(c.first_name is null and x.f1 is not null) or (c.last_name is null and x.l1 is not null) or "
                        + "(c.phone is null and x.p1 is not null)";
        String detail = o.existing() == Existing.OVERWRITE
                ? "jsonb_strip_nulls(jsonb_build_object('firstName', case when f1 is not null and f1 is distinct from "
                        + "f0 then coalesce(f0, '—') || ' → ' || f1 end, 'lastName', case when l1 is not null and l1 is "
                        + "distinct from l0 then coalesce(l0, '—') || ' → ' || l1 end, 'phone', case when p1 is not null "
                        + "and p1 is distinct from p0 then coalesce(p0, '—') || ' → ' || p1 end))"
                : "jsonb_strip_nulls(jsonb_build_object('firstName', case when f0 is null and f1 is not null then '— → '"
                        + " || f1 end, 'lastName', case when l0 is null and l1 is not null then '— → ' || l1 end, "
                        + "'phone', case when p0 is null and p1 is not null then '— → ' || p1 end))";
        Integer updated = jdbc.queryForObject("with x as (select c.id, c.first_name as f0, c.last_name as l0, c.phone "
                + "as p0, nullif(r.contact->>'first', '') as f1, nullif(r.contact->>'last', '') as l1, "
                + "nullif(r.contact->>'phone', '') as p1 from (" + rows + ") r join contacts c on c.email = r.norm), "
                + "upd as (update contacts c set " + set + ", updated_at = ? from x where c.id = x.id and (" + changes
                + ") returning c.id, x.f0, x.l0, x.p0, x.f1, x.l1, x.p1), ev as (insert into contact_events "
                + "(contact_id, type, details, ref_id, actor_label, occurred_at) select id, 'EDITED', " + detail
                + ", ?::uuid, ?, ? from upd returning 1) select count(*) from upd", Integer.class, now, ref, actor, now);

        // 2. New contacts.
        Integer created = jdbc.queryForObject("with ins as (insert into contacts (email, domain, first_name, last_name, "
                + "phone, created_at, updated_at) select r.norm, r.domain, nullif(r.contact->>'first', ''), "
                + "nullif(r.contact->>'last', ''), nullif(r.contact->>'phone', ''), ?, ? from (" + rows + ") r "
                + "order by r.seq on conflict (email) do nothing returning id), ev as (insert into contact_events "
                + "(contact_id, type, details, ref_id, actor_label, occurred_at) select id, 'CREATED', "
                + "jsonb_build_object('via', 'CONTACT_IMPORT', 'import', ?::text, 'importName', ?::text), ?::uuid, ?, ? "
                + "from ins returning 1) select count(*) from ins", Integer.class, now, now, ref, l.name(), ref, actor,
                now);

        // 3. Brand links.
        jdbc.update("with linked as (insert into contact_brands (contact_id, brand_id, workspace_id, source_type, "
                + "source_label, source_ref, first_seen_at) select c.id, r.brand_id, ?, 'CONTACT_IMPORT', "
                + "left(coalesce(nullif(r.contact->>'source', ''), ?), 255), ?::uuid, ? from (" + rows + ") r join "
                + "contacts c on c.email = r.norm where r.brand_id is not null on conflict do nothing returning "
                + "contact_id, brand_id, source_label) insert into contact_events (contact_id, workspace_id, brand_id, "
                + "type, details, ref_id, actor_label, occurred_at) select k.contact_id, ?, k.brand_id, 'BRAND_LINKED', "
                + "jsonb_build_object('brandName', b.name, 'source', 'CONTACT_IMPORT', 'sourceLabel', k.source_label, "
                + "'import', ?::text, 'importName', ?::text), ?::uuid, ?, ? from linked k join brands b on b.id = "
                + "k.brand_id", l.workspaceId(), l.name(), ref, now, l.workspaceId(), ref, l.name(), ref, actor, now);

        // 4. Consent given in the file.
        Integer consents = jdbc.queryForObject("with w as (select distinct on (brand_id) id, brand_id, version, title, "
                + "consent_type, implied_months from consent_wordings where workspace_id = ? order by brand_id, version "
                + "desc), src as (select c.id as contact_id, r.brand_id, w.id as wording_id, w.version, w.title, "
                + "w.consent_type, w.implied_months, left(coalesce(nullif(r.contact->>'source', ''), 'Contacts import'), "
                + "120) as source, left(r.contact->>'proof', 500) as form, coalesce((r.contact->>'consentAt')"
                + "::timestamptz, ?) as at from (" + rows + ") r join contacts c on c.email = r.norm join w on "
                + "w.brand_id = r.brand_id where r.contact->>'consent' = 'YES' and coalesce(r.contact->>'proof', '') "
                + "<> ''), ins as (insert into consent_records (contact_id, brand_id, workspace_id, wording_id, "
                + "consent_type, source, form, opted_in_at, expires_at, note, recorded_at, actor_label) select "
                + "s.contact_id, s.brand_id, ?, s.wording_id, s.consent_type, s.source, s.form, s.at, case when "
                + "s.consent_type = 'IMPLIED' then s.at + make_interval(months => s.implied_months) end, ?, ?, ? from "
                + "src s where not exists (select 1 from consent_records x where x.contact_id = s.contact_id and "
                + "x.brand_id = s.brand_id and x.opted_in_at = s.at) returning contact_id, brand_id, wording_id, "
                + "consent_type, source, form, opted_in_at, expires_at), ev as (insert into contact_events (contact_id, "
                + "workspace_id, brand_id, type, details, ref_id, actor_label, occurred_at) select i.contact_id, ?, "
                + "i.brand_id, 'CONSENT_GIVEN', jsonb_strip_nulls(jsonb_build_object('brandName', b.name, 'version', "
                + "w.version, 'title', w.title, 'consentType', i.consent_type, 'source', i.source, 'form', i.form, "
                + "'optedInAt', " + iso("i.opted_in_at") + ", 'expiresAt', " + iso("i.expires_at") + ", 'import', "
                + "?::text)), ?::uuid, ?, i.opted_in_at from ins i join brands b on b.id = i.brand_id join "
                + "consent_wordings w on w.id = i.wording_id returning 1) select count(*) from ins", Integer.class,
                l.workspaceId(), now, l.workspaceId(), "Imported from " + ImportOptions.cut(l.name(), 400), now, actor,
                l.workspaceId(), ref, ref, actor);

        // 5. List members with these addresses are contacts now.
        jdbc.update("update list_members m set contact_id = c.id from (" + rows + ") r join contacts c on c.email = "
                + "r.norm where lower(m.email) = r.norm and m.contact_id is null");
        return new Written(n(created), n(updated), n(consents));
    }

    private static String iso(String col) {
        return "to_char(" + col + " at time zone 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"')";
    }

    private static int n(Integer v) {
        return v == null ? 0 : v;
    }
}
