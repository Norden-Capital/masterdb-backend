package ca.nordencapital.masterdb.contacts.imports;

import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * How a contacts import reads its file (stored in {@code lists.import_options}):
 * which column holds which field (email required), the defaults for empty
 * cells (brand, source, consent proof), and what to do with an address that
 * is already a contact. Also turns one file row into the values the import
 * stages ({@link #row}).
 *
 * @param defaultBrand internal id of the default brand (never sent to the API as is)
 */
public record ImportOptions(boolean hasHeader, Map<Field, Integer> columns, Long defaultBrand, String defaultSource,
        String defaultProof, Existing existing) {

    /** What a column of the file can be imported as. */
    public enum Field { EMAIL, FIRST_NAME, LAST_NAME, PHONE, BRAND, SOURCE, CONSENT, CONSENT_DATE, CONSENT_PROOF }

    /** An address that is already a contact: fill its empty fields only (default), or overwrite them. */
    public enum Existing { FILL_EMPTY, OVERWRITE }

    public static final int NAME_MAX = 100;
    public static final int PHONE_MAX = 40;
    public static final int SOURCE_MAX = 120;
    public static final int PROOF_MAX = 500;
    public static final int BRAND_MAX = 120;

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** Stored form (JSON). */
    record Stored(boolean hasHeader, Map<String, Integer> columns, Long defaultBrand, String defaultSource,
            String defaultProof, String existing) {
    }

    public String json() {
        Map<String, Integer> c = new LinkedHashMap<>();
        columns.forEach((f, i) -> c.put(f.name(), i));
        return JSON.writeValueAsString(new Stored(hasHeader, c, defaultBrand, defaultSource, defaultProof,
                existing.name()));
    }

    public static ImportOptions parse(String json) {
        if (json == null) {
            return null;
        }
        Stored s = JSON.readValue(json, Stored.class);
        Map<Field, Integer> c = new EnumMap<>(Field.class);
        s.columns().forEach((f, i) -> c.put(Field.valueOf(f), i));
        return new ImportOptions(s.hasHeader(), c, s.defaultBrand(), s.defaultSource(), s.defaultProof(),
                Existing.valueOf(s.existing()));
    }

    public int emailColumn() {
        return columns.get(Field.EMAIL);
    }

    // ---- one row -------------------------------------------------------------------

    /**
     * The values of one file row (cells trimmed, cut to the column sizes), with the source and consent-proof
     * defaults applied. {@code consent}: YES, NO, null (empty), BAD (not yes or no) or BAD_DATE (yes, but the date
     * is not a date, or in the future). {@code consentAt}: ISO instant or null. {@code brand}: the brand cell
     * (matched to a brand by name in SQL; null = empty, the default brand applies).
     */
    public Map<String, Object> row(List<String> rec, Instant now) {
        Map<String, Object> v = new LinkedHashMap<>();
        put(v, "first", cut(cell(rec, Field.FIRST_NAME), NAME_MAX));
        put(v, "last", cut(cell(rec, Field.LAST_NAME), NAME_MAX));
        put(v, "phone", cut(cell(rec, Field.PHONE), PHONE_MAX));
        put(v, "brand", cut(cell(rec, Field.BRAND), BRAND_MAX));
        String source = cell(rec, Field.SOURCE);
        put(v, "source", cut(source == null ? defaultSource : source, SOURCE_MAX));
        String proof = cell(rec, Field.CONSENT_PROOF);
        put(v, "proof", cut(proof == null ? defaultProof : proof, PROOF_MAX));
        String raw = cell(rec, Field.CONSENT);
        String consent = consent(raw);
        if (raw != null) {
            put(v, "consentRaw", cut(raw, 60));
        }
        String dateRaw = cell(rec, Field.CONSENT_DATE);
        if ("YES".equals(consent) && dateRaw != null) {
            Instant at = date(dateRaw);
            if (at == null || at.isAfter(now.plusSeconds(86_400))) {
                consent = "BAD_DATE";
                put(v, "consentDateRaw", cut(dateRaw, 60));
            } else {
                put(v, "consentAt", at.toString());
            }
        }
        put(v, "consent", consent);
        return v;
    }

    private String cell(List<String> rec, Field f) {
        Integer i = columns.get(f);
        if (i == null || i >= rec.size()) {
            return null;
        }
        String c = rec.get(i).trim().replace("\0", "");
        return c.isEmpty() ? null : c;
    }

    private static final Pattern YES = Pattern.compile("^(yes|y|true|1|x|oui|o|opt[- ]?in|opted[- ]?in|subscribed"
            + "|granted|given|ok)$");
    private static final Pattern NO = Pattern.compile("^(no|n|false|0|non|opt[- ]?out|opted[- ]?out|unsubscribed"
            + "|refused|denied)$");

    static String consent(String raw) {
        if (raw == null) {
            return null;
        }
        String v = raw.trim().toLowerCase(Locale.ROOT);
        if (YES.matcher(v).matches()) {
            return "YES";
        }
        if (NO.matcher(v).matches()) {
            return "NO";
        }
        return "BAD";
    }

    private static final List<DateTimeFormatter> DAYS = List.of(DateTimeFormatter.ISO_LOCAL_DATE,
            DateTimeFormatter.ofPattern("yyyy/MM/dd"), DateTimeFormatter.ofPattern("yyyy.MM.dd"));

    /** A consent date: ISO date or date-time (UTC when no offset), or yyyy/mm/dd. Day-first/month-first are refused. */
    static Instant date(String raw) {
        String v = raw.trim();
        try {
            return OffsetDateTime.parse(v).toInstant();
        } catch (DateTimeParseException ignored) {
            // next form
        }
        try {
            return Instant.parse(v);
        } catch (DateTimeParseException ignored) {
            // next form
        }
        try {
            return LocalDateTime.parse(v.replace(' ', 'T')).toInstant(ZoneOffset.UTC);
        } catch (DateTimeParseException ignored) {
            // next form
        }
        for (DateTimeFormatter f : DAYS) {
            try {
                return LocalDate.parse(v, f).atStartOfDay(ZoneOffset.UTC).toInstant();
            } catch (DateTimeParseException ignored) {
                // next form
            }
        }
        return null;
    }

    // ---- guess -----------------------------------------------------------------------

    private static final Map<Field, Pattern> HEADERS = new EnumMap<>(Map.of(
            Field.FIRST_NAME, Pattern.compile("^(first|first[-_ ]?name|given[-_ ]?name|fname|pr[eé]nom|firstname)$"),
            Field.LAST_NAME, Pattern.compile("^(last|last[-_ ]?name|surname|family[-_ ]?name|lname|nom|lastname)$"),
            Field.PHONE, Pattern.compile("^(phone|phone[-_ ]?number|mobile|cell|tel|t[eé]l[eé]phone|telephone)$"),
            Field.BRAND, Pattern.compile("^(brand|marque|brand[-_ ]?name)$"),
            Field.SOURCE, Pattern.compile("^(source|lead[-_ ]?source|origin|provenance)$"),
            Field.CONSENT, Pattern.compile("^(opt[-_ ]?in|consent|consent[-_ ]?given|subscribed|newsletter|"
                    + "consentement)$"),
            Field.CONSENT_DATE, Pattern.compile("^(opt[-_ ]?in[-_ ]?date|consent[-_ ]?date|opted[-_ ]?in[-_ ]?at|"
                    + "date[-_ ]?of[-_ ]?consent|subscribed[-_ ]?at)$"),
            Field.CONSENT_PROOF, Pattern.compile("^(proof|consent[-_ ]?proof|opt[-_ ]?in[-_ ]?proof|form|"
                    + "consent[-_ ]?source)$")));

    /** The server's guess of each column's field from the header names (the email column comes from the file). */
    public static Map<Field, Integer> guess(List<String> header, int emailColumn) {
        Map<Field, Integer> out = new EnumMap<>(Field.class);
        out.put(Field.EMAIL, emailColumn);
        for (int i = 0; i < header.size(); i++) {
            if (i == emailColumn) {
                continue;
            }
            String h = header.get(i) == null ? "" : header.get(i).trim().toLowerCase(Locale.ROOT);
            for (Map.Entry<Field, Pattern> e : HEADERS.entrySet()) {
                if (!out.containsKey(e.getKey()) && e.getValue().matcher(h).matches()) {
                    out.put(e.getKey(), i);
                    break;
                }
            }
        }
        return out;
    }

    private static void put(Map<String, Object> v, String k, Object value) {
        if (value != null) {
            v.put(k, value);
        }
    }

    static String cut(String v, int max) {
        return v == null ? null : v.length() <= max ? v : v.substring(0, max);
    }
}
