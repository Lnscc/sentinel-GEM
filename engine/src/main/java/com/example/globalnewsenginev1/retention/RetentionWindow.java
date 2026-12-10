package com.example.globalnewsenginev1.retention;

import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/** Fixed source-data window; processing or updating a row never renews it. */
@Component
public class RetentionWindow {
    public static final Duration PERIOD = Duration.ofDays(7);
    private final Clock clock;

    public RetentionWindow() {
        this(Clock.systemUTC());
    }

    public RetentionWindow(Clock clock) {
        this.clock = clock;
    }

    public Instant now() {
        return clock.instant();
    }

    public Instant cutoff() {
        return now().minus(PERIOD);
    }

    public void requireRange(Instant from, Instant to) {
        requireRange(from, to, now());
    }

    public void requireRange(Instant from, Instant to, Instant now) {
        Instant cutoff = now.minus(PERIOD);
        if ((from != null && (from.isBefore(cutoff) || from.isAfter(now)))
                || (to != null && (to.isBefore(cutoff) || to.isAfter(now)))
                || (from != null && to != null && !from.isBefore(to))) {
            throw new IllegalArgumentException("Available data window: " + cutoff + " <= from < to <= " + now
                    + " (168 hours)");
        }
    }
}
