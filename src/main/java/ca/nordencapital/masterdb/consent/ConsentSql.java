package ca.nordencapital.masterdb.consent;

/**
 * "Has valid consent for this brand" as set-based SQL, the same rule as
 * {@link ConsentService#ofContact}: the latest opt-in of the contact for the
 * brand, not withdrawn by an unsubscribe (brand or business, active or
 * removed) made at or after it, and not an implied consent that has expired.
 * Used by imports (rows without it are held) and later by segments and the
 * audience builder. Ids are internal longs written into the SQL as numbers
 * (never user input).
 */
public final class ConsentSql {

    private ConsentSql() {
    }

    /**
     * Condition: the lowercased address in {@code emailExpr} belongs to a
     * contact with valid consent for the brand. One {@code ?} parameter: the
     * time to judge expiry at (a timestamp).
     */
    public static String valid(String emailExpr, long workspaceId, long brandId) {
        return valid(emailExpr, workspaceId, String.valueOf(brandId));
    }

    /**
     * {@link #valid(String, long, long)} with the brand as an SQL expression (a column of the row being checked,
     * as in a contacts import where each row has its own brand). Never user input.
     */
    public static String valid(String emailExpr, long workspaceId, String brandId) {
        return "exists (select 1 from contacts vc cross join lateral (select cr.opted_in_at, cr.expires_at from "
                + "consent_records cr where cr.contact_id = vc.id and cr.brand_id = " + brandId + " order by "
                + "cr.opted_in_at desc, cr.id desc limit 1) lc where vc.email = " + emailExpr + " and (lc.expires_at "
                + "is null or lc.expires_at > ?) and not exists (select 1 from suppressions us where us.email = "
                + "vc.email and us.reason = 'UNSUBSCRIBE' and ((us.scope = 'BRAND' and us.brand_id = " + brandId
                + ") or (us.scope = 'WORKSPACE' and us.workspace_id = " + workspaceId + ")) and us.created_at >= "
                + "lc.opted_in_at))";
    }

    /**
     * The same rule as a set: {@code select contact_id …} of the contacts with
     * valid consent for at least one of {@code brandIds} (comma-separated
     * internal ids, all of this workspace). Joins only (latest opt-in per
     * contact and brand, newest unsubscribe per address), so the planner can
     * hash it over hundreds of thousands of rows instead of probing per contact.
     * One {@code ?} parameter: the time to judge expiry at.
     */
    public static String validContactIds(long workspaceId, String brandIds) {
        return "select distinct lc.contact_id from (select distinct on (cr.contact_id, cr.brand_id) cr.contact_id, "
                + "cr.brand_id, cr.opted_in_at, cr.expires_at from consent_records cr where cr.brand_id in (" + brandIds
                + ") order by cr.contact_id, cr.brand_id, cr.opted_in_at desc, cr.id desc) lc join contacts vc on vc.id "
                + "= lc.contact_id left join (select us.email, us.brand_id, max(us.created_at) as at from suppressions us "
                + "where us.reason = 'UNSUBSCRIBE' and us.scope = 'BRAND' and us.workspace_id = " + workspaceId
                + " group by us.email, us.brand_id) ub on ub.email = vc.email and ub.brand_id = lc.brand_id left join "
                + "(select uw.email, max(uw.created_at) as at from suppressions uw where uw.reason = 'UNSUBSCRIBE' and "
                + "uw.scope = 'WORKSPACE' and uw.workspace_id = " + workspaceId + " group by uw.email) uw on uw.email = "
                + "vc.email where (lc.expires_at is null or lc.expires_at > ?) and (ub.at is null or ub.at < "
                + "lc.opted_in_at) and (uw.at is null or uw.at < lc.opted_in_at)";
    }
}
