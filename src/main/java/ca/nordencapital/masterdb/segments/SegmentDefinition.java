package ca.nordencapital.masterdb.segments;

import ca.nordencapital.masterdb.web.error.BadRequestException;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * A segment's filter (stored as JSON in {@code segment_versions.definition}).
 * Every field is optional; the fields are combined with AND, the values of
 * one field with OR ("any of"). A segment only ever sees contacts linked to a
 * brand of its workspace.
 *
 * <ul>
 * <li>{@code brands}: linked to any of these brands (public ids). Also the brands that {@code consent} and
 *     {@code doNotEmail} are judged for (none = every brand of the workspace).</li>
 * <li>{@code tags}: carries any of these tags; {@code withoutTags}: carries none of them.</li>
 * <li>{@code lists}: in any of these lists.</li>
 * <li>{@code firstSource}: CONTACT_IMPORT, LIST_IMPORT (lists before V34) or MANUAL (how one of those brands first got the contact).</li>
 * <li>{@code domains}: the address's domain is one of these.</li>
 * <li>{@code freshness}: any of FRESH, STALE, NEVER.</li>
 * <li>{@code validation}: the last conclusive result is any of VALID, CATCH_ALL, BOUNCE, SOFT_BOUNCE, REJECT, or
 *     NONE (no result yet).</li>
 * <li>{@code consent}: VALID (valid consent for at least one of the brands) or NOT_VALID.</li>
 * <li>{@code doNotEmail}: BLOCKED (an active block for one of the brands, the business or global) or
 *     NOT_BLOCKED.</li>
 * </ul>
 */
public record SegmentDefinition(List<UUID> brands, List<UUID> tags, List<UUID> withoutTags, List<UUID> lists,
        String firstSource, List<String> domains, List<String> freshness, List<String> validation, String consent,
        String doNotEmail) {

    static final int MAX_VALUES = 50;
    static final Set<String> SOURCES = Set.of("CONTACT_IMPORT", "LIST_IMPORT", "MANUAL");
    static final Set<String> FRESHNESS = Set.of("FRESH", "STALE", "NEVER");
    static final Set<String> VALIDATION = Set.of("VALID", "CATCH_ALL", "BOUNCE", "SOFT_BOUNCE", "REJECT", "NONE");
    static final Set<String> CONSENT = Set.of("VALID", "NOT_VALID");
    static final Set<String> DNE = Set.of("BLOCKED", "NOT_BLOCKED");

    /** Trimmed, upper-cased, de-duplicated, checked (400 on anything unknown). Null lists become empty. */
    public SegmentDefinition normalized() {
        return new SegmentDefinition(ids("brands", brands), ids("tags", tags), ids("withoutTags", withoutTags),
                ids("lists", lists), one("firstSource", firstSource, SOURCES), domains(domains),
                many("freshness", freshness, FRESHNESS), many("validation", validation, VALIDATION),
                one("consent", consent, CONSENT), one("doNotEmail", doNotEmail, DNE));
    }

    /** Nothing set: every contact of the workspace. */
    public boolean isEmpty() {
        return brands.isEmpty() && tags.isEmpty() && withoutTags.isEmpty() && lists.isEmpty() && firstSource == null
                && domains.isEmpty() && freshness.isEmpty() && validation.isEmpty() && consent == null
                && doNotEmail == null;
    }

    private static List<UUID> ids(String field, List<UUID> in) {
        if (in == null) {
            return List.of();
        }
        LinkedHashSet<UUID> out = new LinkedHashSet<>();
        for (UUID id : in) {
            if (id == null) {
                throw BadRequestException.validation(field, "has an empty value");
            }
            out.add(id);
        }
        if (out.size() > MAX_VALUES) {
            throw BadRequestException.validation(field, "at most " + MAX_VALUES + " values");
        }
        return List.copyOf(out);
    }

    private static List<String> many(String field, List<String> in, Set<String> allowed) {
        if (in == null) {
            return List.of();
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String v : in) {
            out.add(one(field, v, allowed));
        }
        out.remove(null);
        return List.copyOf(out);
    }

    private static String one(String field, String v, Set<String> allowed) {
        if (v == null || v.isBlank()) {
            return null;
        }
        String u = v.trim().toUpperCase(Locale.ROOT);
        if (!allowed.contains(u)) {
            throw BadRequestException.validation(field, "must be one of " + String.join(", ", allowed.stream()
                    .sorted().toList()));
        }
        return u;
    }

    private static List<String> domains(List<String> in) {
        if (in == null) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String d : in) {
            String v = d == null ? "" : d.trim().toLowerCase(Locale.ROOT);
            if (v.startsWith("@")) {
                v = v.substring(1);
            }
            if (v.isEmpty()) {
                continue;
            }
            if (v.length() > 253 || !v.matches("[a-z0-9.-]+\\.[a-z0-9-]+")) {
                throw BadRequestException.validation("domains", "\"" + d + "\" is not a domain");
            }
            if (!out.contains(v)) {
                out.add(v);
            }
        }
        if (out.size() > MAX_VALUES) {
            throw BadRequestException.validation("domains", "at most " + MAX_VALUES + " values");
        }
        return List.copyOf(out);
    }
}
