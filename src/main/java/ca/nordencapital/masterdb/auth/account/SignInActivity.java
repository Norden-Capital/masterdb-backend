package ca.nordencapital.masterdb.auth.account;

import ca.nordencapital.masterdb.web.error.BadRequestException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * One user's sign-ins per day (Settings &gt; Account heatmap), read from the
 * activity log: LOGIN_SUCCEEDED and LOGIN_FAILED rows whose target is the user
 * (wrong password, wrong code, tries while locked). Days are in America/Toronto.
 */
@Service
public class SignInActivity {

    public static final ZoneId ZONE = ZoneId.of("America/Toronto");
    static final int MAX_DAYS = 366;

    private final JdbcTemplate jdbc;
    private final Clock clock;

    public SignInActivity(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public record Day(String date, int ok, int failed) {
    }

    public record Totals(int daysWithSignIn, int signIns, int failed) {
    }

    public record Last(Instant at, String userAgent, String ip) {
    }

    public record Response(String from, String to, List<Day> days, Totals totals, Last last, Instant joinedAt) {
    }

    /**
     * @param from first day, YYYY-MM-DD (default: January 1st of this year)
     * @param to last day, included (default: December 31st of {@code from}'s year)
     */
    @Transactional(readOnly = true)
    public Response of(long userId, UUID userPublicId, String from, String to) {
        LocalDate today = LocalDate.ofInstant(clock.instant(), ZONE);
        LocalDate first = parse("from", from, today.withDayOfYear(1));
        LocalDate last = parse("to", to, first.withMonth(12).withDayOfMonth(31));
        if (last.isBefore(first)) {
            throw BadRequestException.validation("to", "must not be before from");
        }
        if (ChronoUnit.DAYS.between(first, last) + 1 > MAX_DAYS) {
            throw BadRequestException.validation("to", "at most " + MAX_DAYS + " days");
        }
        Instant start = first.atStartOfDay(ZONE).toInstant();
        Instant end = last.plusDays(1).atStartOfDay(ZONE).toInstant();

        Map<LocalDate, int[]> byDay = new TreeMap<>();
        jdbc.query("select occurred_at, action from activity_log where target_public_id = ? "
                        + "and action in ('LOGIN_SUCCEEDED', 'LOGIN_FAILED') and occurred_at >= ? and occurred_at < ?",
                rs -> {
                    LocalDate day = rs.getTimestamp(1).toInstant().atZone(ZONE).toLocalDate();
                    byDay.computeIfAbsent(day, d -> new int[2])["LOGIN_SUCCEEDED".equals(rs.getString(2)) ? 0 : 1]++;
                }, userPublicId, Timestamp.from(start), Timestamp.from(end));

        List<Day> days = new ArrayList<>();
        int withSignIn = 0;
        int ok = 0;
        int failed = 0;
        for (Map.Entry<LocalDate, int[]> e : byDay.entrySet()) {
            int[] c = e.getValue();
            days.add(new Day(e.getKey().toString(), c[0], c[1]));
            withSignIn += c[0] > 0 ? 1 : 0;
            ok += c[0];
            failed += c[1];
        }
        Last lastSignIn = jdbc.query("select occurred_at, user_agent, ip from activity_log where target_public_id = ? "
                        + "and action = 'LOGIN_SUCCEEDED' order by occurred_at desc limit 1",
                (rs, n) -> new Last(rs.getTimestamp(1).toInstant(), rs.getString(2), rs.getString(3)), userPublicId)
                .stream().findFirst().orElse(null);
        Instant joined = jdbc.queryForObject("select created_at from users where id = ?", Timestamp.class, userId)
                .toInstant();
        return new Response(first.toString(), last.toString(), days, new Totals(withSignIn, ok, failed), lastSignIn,
                joined);
    }

    private static LocalDate parse(String field, String value, LocalDate fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return LocalDate.parse(value.strip());
        } catch (DateTimeParseException e) {
            throw BadRequestException.validation(field, "must be a day like 2026-01-01");
        }
    }
}
