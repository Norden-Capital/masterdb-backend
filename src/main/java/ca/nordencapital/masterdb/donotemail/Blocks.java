package ca.nordencapital.masterdb.donotemail;

/**
 * SQL pieces for "is this address blocked here?" over {@code suppressions}
 * (V27), shared by contacts, lists and (later) segments and the audience
 * builder. Ids are internal longs, written into the SQL as numbers (never
 * user input).
 */
public final class Blocks {

    private Blocks() {
    }

    /**
     * Condition on suppression alias {@code s}: active and applying to a
     * brand. {@code brandId} null = no brand known (a list without a brand):
     * only global and whole-business blocks apply.
     */
    public static String appliesTo(String s, long workspaceId, Long brandId) {
        String brand = brandId == null ? "" : " or " + s + ".brand_id = " + brandId;
        return s + ".removed_at is null and (" + s + ".scope = 'GLOBAL' or (" + s + ".workspace_id = " + workspaceId
                + " and (" + s + ".scope = 'WORKSPACE'" + brand + ")))";
    }

    /**
     * {@link #appliesTo} with the brand as an SQL expression (a column of each row, possibly NULL: then only global
     * and business blocks apply). Never user input.
     */
    public static String appliesToBrandExpr(String s, long workspaceId, String brandExpr) {
        return s + ".removed_at is null and (" + s + ".scope = 'GLOBAL' or (" + s + ".workspace_id = " + workspaceId
                + " and (" + s + ".scope = 'WORKSPACE' or " + s + ".brand_id = " + brandExpr + ")))";
    }

    /** Condition on alias {@code s}: active and seen from a workspace (global, or any of its own blocks). */
    public static String visibleIn(String s, long workspaceId) {
        return s + ".removed_at is null and (" + s + ".scope = 'GLOBAL' or " + s + ".workspace_id = " + workspaceId
                + ")";
    }

    /**
     * Condition: the lowercased address in {@code emailExpr} has an active
     * block for this brand ({@code brandId} null: global and business only).
     */
    public static String blocked(String emailExpr, long workspaceId, Long brandId) {
        return "exists (select 1 from suppressions bs where bs.email = " + emailExpr + " and "
                + appliesTo("bs", workspaceId, brandId) + ")";
    }
}
