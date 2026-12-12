package ca.nordencapital.masterdb.validation;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

/**
 * How old a validation result may be: a result stays good for
 * {@code app.validation.fresh-months} (6) months, then the address is STALE
 * and the nightly re-check may check it again. Never validated = NEVER.
 * Based on {@code contacts.validated_at} (V29).
 */
@Component
public class Freshness {

    public enum State { FRESH, STALE, NEVER }

    private final Clock clock;
    private final int months;

    public Freshness(Clock clock, @Value("${app.validation.fresh-months:6}") int months) {
        this.clock = clock;
        this.months = months;
    }

    public int months() {
        return months;
    }

    /** Results checked before this are stale. */
    public Instant cutoff() {
        return clock.instant().atOffset(ZoneOffset.UTC).minusMonths(months).toInstant();
    }

    public Timestamp cutoffTs() {
        return Timestamp.from(cutoff());
    }

    public State of(Instant validatedAt) {
        if (validatedAt == null) {
            return State.NEVER;
        }
        return validatedAt.isBefore(cutoff()) ? State.STALE : State.FRESH;
    }
}
