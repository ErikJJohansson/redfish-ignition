package org.redfishignition.simulator;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Objects;

/**
 * A clock that only moves when a test tells it to. Inject one through
 * {@link SimulatorConfig.Builder#clock(Clock)} and time-dependent behaviour
 * (physics, session expiry) becomes deterministic with no wall-clock sleeps.
 */
public final class ManualClock extends Clock {

    private Instant now;
    private final ZoneId zone;

    public ManualClock() {
        this(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
    }

    public ManualClock(Instant start) {
        this(start, ZoneOffset.UTC);
    }

    private ManualClock(Instant start, ZoneId zone) {
        this.now = Objects.requireNonNull(start, "start");
        this.zone = Objects.requireNonNull(zone, "zone");
    }

    /** Move time forward. Negative durations are refused; physics does not run backwards. */
    public synchronized void advance(Duration duration) {
        Objects.requireNonNull(duration, "duration");
        if (duration.isNegative()) {
            throw new IllegalArgumentException("cannot move the simulator clock backwards");
        }
        now = now.plus(duration);
    }

    @Override
    public synchronized Instant instant() {
        return now;
    }

    @Override
    public ZoneId getZone() {
        return zone;
    }

    @Override
    public Clock withZone(ZoneId newZone) {
        // A zoned view that shares nothing would drift from this clock, and
        // nothing in the simulator cares about zones. Return this.
        return this;
    }
}
