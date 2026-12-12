package ca.nordencapital.masterdb.auth.preferences;

import ca.nordencapital.masterdb.web.error.BadRequestException;
import ca.nordencapital.masterdb.web.error.FieldViolation;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One user's look (Settings &gt; General). Every field has an allow-list and a
 * default (the first value). Saved values that are unknown or no longer allowed
 * load as the default, so an old row never fails. To allow a new value, add it
 * to its list in {@link #CHOICES}; to add a field, add it there or to
 * {@link #SWITCHES} and to the record.
 */
public record UiPreferences(int version, String theme, String template, String accent, List<String> customAccents,
        String shape, String font, String textSize, String density, boolean reduceMotion, boolean activeMarker,
        boolean menuOpenOnHover, boolean stickyHeaders, boolean showTooltips, boolean showNavCounts) {

    public UiPreferences {
        customAccents = customAccents == null ? List.of() : List.copyOf(customAccents);
    }

    public static final int VERSION = 1;
    public static final int MAX_CUSTOM_ACCENTS = 8;

    static final String ACCENT = "accent";
    static final String CUSTOM_ACCENTS = "customAccents";
    static final String VERSION_KEY = "version";

    /** Allowed values per text field; the first one is the default. Accent is "auto" or a hex colour. */
    static final Map<String, List<String>> CHOICES = choices();

    /** On/off fields with their default. */
    static final Map<String, Boolean> SWITCHES = switches();

    private static final Pattern HEX = Pattern.compile("^#?([0-9a-fA-F]{3}|[0-9a-fA-F]{6})$");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static Map<String, List<String>> choices() {
        Map<String, List<String>> c = new LinkedHashMap<>();
        c.put("theme", List.of("light", "dark", "system"));
        c.put("template", List.of("masterdb", "claude", "supabase", "modern-minimal", "ocean-breeze", "sage-garden"));
        c.put(ACCENT, List.of("auto"));
        c.put("shape", List.of("medium", "soft", "rounded", "smooth", "pill"));
        c.put("font", List.of("plus-jakarta", "geist", "dm-sans", "manrope", "poppins", "outfit", "figtree",
                "space-grotesk"));
        c.put("textSize", List.of("md", "sm", "lg"));
        c.put("density", List.of("comfortable", "compact"));
        return Collections.unmodifiableMap(c);
    }

    private static Map<String, Boolean> switches() {
        Map<String, Boolean> s = new LinkedHashMap<>();
        s.put("reduceMotion", false);
        s.put("activeMarker", false);
        s.put("menuOpenOnHover", false);
        s.put("stickyHeaders", true);
        s.put("showTooltips", true);
        s.put("showNavCounts", true);
        return Collections.unmodifiableMap(s);
    }

    public static UiPreferences defaults() {
        return of(Map.of(), Map.of(), List.of());
    }

    /** The saved JSON merged over the defaults. Never fails: bad values become the default. */
    public static UiPreferences fromStored(String json) {
        Map<String, String> values = new LinkedHashMap<>();
        Map<String, Boolean> flags = new LinkedHashMap<>();
        List<String> custom = new ArrayList<>();
        try {
            JsonNode stored = json == null ? null : JSON.readTree(json);
            if (stored != null && stored.isObject()) {
                for (Map.Entry<String, List<String>> field : CHOICES.entrySet()) {
                    JsonNode v = stored.get(field.getKey());
                    if (v == null || !v.isString()) {
                        continue;
                    }
                    String text = ACCENT.equals(field.getKey()) ? accentValue(v.stringValue()) : v.stringValue();
                    if (text != null && (ACCENT.equals(field.getKey()) || field.getValue().contains(text))) {
                        values.put(field.getKey(), text);
                    }
                }
                for (String key : SWITCHES.keySet()) {
                    JsonNode v = stored.get(key);
                    if (v != null && v.isBoolean()) {
                        flags.put(key, v.booleanValue());
                    }
                }
                JsonNode list = stored.get(CUSTOM_ACCENTS);
                if (list != null && list.isArray()) {
                    for (JsonNode item : list) {
                        String hex = item.isString() ? accentValue(item.stringValue()) : null;
                        if (hex != null && !"auto".equals(hex) && !custom.contains(hex)
                                && custom.size() < MAX_CUSTOM_ACCENTS) {
                            custom.add(hex);
                        }
                    }
                }
            }
        } catch (JacksonException e) {
            values.clear();
            flags.clear();
            custom.clear();
        }
        return of(values, flags, custom);
    }

    /**
     * The full object a user sends. Every field is required with an allowed value and
     * unknown keys are refused; {@code customAccents} may be left out (the saved list stays).
     *
     * @throws BadRequestException VALIDATION_FAILED with one entry per problem field
     */
    public static UiPreferences fromRequest(JsonNode body, UiPreferences current) {
        if (body == null || !body.isObject()) {
            throw BadRequestException.validation("body", "must be a JSON object");
        }
        List<FieldViolation> errors = new ArrayList<>();
        for (String key : body.propertyNames()) {
            if (!CHOICES.containsKey(key) && !SWITCHES.containsKey(key) && !VERSION_KEY.equals(key)
                    && !CUSTOM_ACCENTS.equals(key)) {
                errors.add(new FieldViolation(key, "unknown setting"));
            }
        }
        JsonNode version = body.get(VERSION_KEY);
        if (version == null || !version.isIntegralNumber() || !version.canConvertToInt()
                || version.intValue() != VERSION) {
            errors.add(new FieldViolation(VERSION_KEY, "must be " + VERSION));
        }
        Map<String, String> values = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> field : CHOICES.entrySet()) {
            JsonNode v = body.get(field.getKey());
            String text = v != null && v.isString() ? v.stringValue() : null;
            if (ACCENT.equals(field.getKey())) {
                String accent = accentValue(text);
                if (accent == null) {
                    errors.add(new FieldViolation(ACCENT, "must be \"auto\" or a hex colour like #ff6b45"));
                } else {
                    values.put(ACCENT, accent);
                }
            } else if (text != null && field.getValue().contains(text)) {
                values.put(field.getKey(), text);
            } else {
                errors.add(new FieldViolation(field.getKey(), "must be one of " + String.join(", ", field.getValue())));
            }
        }
        Map<String, Boolean> flags = new LinkedHashMap<>();
        for (String key : SWITCHES.keySet()) {
            JsonNode v = body.get(key);
            if (v != null && v.isBoolean()) {
                flags.put(key, v.booleanValue());
            } else {
                errors.add(new FieldViolation(key, "must be true or false"));
            }
        }
        List<String> custom = customAccents(body.get(CUSTOM_ACCENTS), current, errors);
        if (!errors.isEmpty()) {
            throw BadRequestException.validation(errors);
        }
        return of(values, flags, custom);
    }

    private static List<String> customAccents(JsonNode list, UiPreferences current, List<FieldViolation> errors) {
        if (list == null) {
            return current.customAccents();
        }
        if (!list.isArray()) {
            errors.add(new FieldViolation(CUSTOM_ACCENTS, "must be a list of hex colours"));
            return List.of();
        }
        List<String> custom = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            JsonNode item = list.get(i);
            String hex = item.isString() ? accentValue(item.stringValue()) : null;
            if (hex == null || "auto".equals(hex)) {
                errors.add(new FieldViolation(CUSTOM_ACCENTS + "[" + i + "]", "must be a hex colour like #ff6b45"));
            } else if (!custom.contains(hex)) {
                custom.add(hex);
            }
        }
        if (custom.size() > MAX_CUSTOM_ACCENTS) {
            errors.add(new FieldViolation(CUSTOM_ACCENTS, "at most " + MAX_CUSTOM_ACCENTS + " colours"));
        }
        return custom;
    }

    /** "auto", or a hex colour (3 or 6 digits, "#" optional) as lower-case "#rrggbb"; null when neither. */
    static String accentValue(String raw) {
        if (raw == null) {
            return null;
        }
        String text = raw.strip();
        if ("auto".equals(text)) {
            return "auto";
        }
        Matcher m = HEX.matcher(text);
        if (!m.matches()) {
            return null;
        }
        String d = m.group(1).toLowerCase(Locale.ROOT);
        if (d.length() == 3) {
            d = "" + d.charAt(0) + d.charAt(0) + d.charAt(1) + d.charAt(1) + d.charAt(2) + d.charAt(2);
        }
        return "#" + d;
    }

    /** The JSON stored in {@code users.preferences}. */
    public String toJson() {
        return JSON.writeValueAsString(this);
    }

    private static UiPreferences of(Map<String, String> values, Map<String, Boolean> flags, List<String> custom) {
        return new UiPreferences(VERSION, value(values, "theme"), value(values, "template"), value(values, ACCENT),
                custom, value(values, "shape"), value(values, "font"), value(values, "textSize"),
                value(values, "density"), flag(flags, "reduceMotion"), flag(flags, "activeMarker"),
                flag(flags, "menuOpenOnHover"), flag(flags, "stickyHeaders"), flag(flags, "showTooltips"),
                flag(flags, "showNavCounts"));
    }

    private static String value(Map<String, String> values, String key) {
        return values.getOrDefault(key, CHOICES.get(key).get(0));
    }

    private static boolean flag(Map<String, Boolean> flags, String key) {
        return flags.getOrDefault(key, SWITCHES.get(key));
    }
}
