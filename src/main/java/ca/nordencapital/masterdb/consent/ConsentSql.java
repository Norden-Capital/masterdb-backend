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
        return "exists (select 1 from contacts vc cross join lateral (select cr.opted_in_at, cr.expires_at from "
                + "consent_records cr where cr.contact_id = vc.id and cr.brand_id = " + brandId + " order by "
                + "cr.opted_in_at desc, cr.id desc limit 1) lc where vc.email = " + emailExpr + " and (lc.expires_at "
                + "is null or lc.expires_at > ?) and not exists (select 1 from suppressions us where us.email = "
                + "vc.email and us.reason = 'UNSUBSCRIBE' and ((us.scope = 'BRAND' and us.brand_id = " + brandId
                + ") or (us.scope = 'WORKSPACE' and us.workspace_id = " + workspaceId + ")) and us.created_at >= "
                + "lc.opted_in_at))";
    }
}
