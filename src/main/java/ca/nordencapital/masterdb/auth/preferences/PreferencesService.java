package ca.nordencapital.masterdb.auth.preferences;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

import java.sql.Timestamp;
import java.time.Clock;

/**
 * Reads and saves one user's own look. Always keyed by the signed-in user's id:
 * nobody can read or change another user's preferences, and there is no
 * workspace-wide or owner-chosen look. Cosmetic, so not in the activity log.
 */
@Service
public class PreferencesService {

    private final JdbcTemplate jdbc;
    private final Clock clock;

    public PreferencesService(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public UiPreferences of(long userId) {
        return jdbc.query("select preferences::text from users where id = ?", (rs, n) -> rs.getString(1), userId)
                .stream().findFirst().map(UiPreferences::fromStored).orElseGet(UiPreferences::defaults);
    }

    @Transactional
    public UiPreferences save(long userId, JsonNode body) {
        UiPreferences next = UiPreferences.fromRequest(body, of(userId));
        jdbc.update("update users set preferences = ?::jsonb, updated_at = ? where id = ?", next.toJson(),
                Timestamp.from(clock.instant()), userId);
        return next;
    }
}
