package org.redfishignition.core.poll;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * When a 404 may turn into a re-discovery (DESIGN sections 3 and 7).
 *
 * <p>Re-discovery stays explicit in the sense the design means — it is
 * never a silent background crawl — but "a 404 on a known resource" was
 * always listed as a trigger, and flagging it for a human to restart the
 * device is a poor answer to a firmware update that moved a pump. This
 * gate is the discipline that makes acting on it safe against a small
 * embedded controller:
 *
 * <ul>
 *   <li><b>Debounce.</b> A relocation usually 404s several resources in
 *       the same tick; they become one discovery, a couple of seconds
 *       later, not one per resource.</li>
 *   <li><b>One at a time.</b> 404s arriving while a discovery is
 *       scheduled or running are absorbed. If the resource is still
 *       gone after the new plan polls it, it will say so again.</li>
 *   <li><b>Cooldown.</b> A stack that keeps publishing a link it then
 *       404s gets at most one discovery per cooldown, never a discovery
 *       loop. Discovery is dozens of GETs; a minute is the floor.</li>
 * </ul>
 *
 * <p>Pure decision logic with injected time, so the rules are tested
 * without a gateway, a scheduler, or a device. The caller owns the
 * actual scheduling and the discovery itself.
 */
public final class RediscoveryGate {

    public static final Duration DEFAULT_DEBOUNCE = Duration.ofSeconds(2);
    public static final Duration DEFAULT_COOLDOWN = Duration.ofSeconds(60);

    private final Duration debounce;
    private final Duration cooldown;

    private boolean scheduled;
    private boolean inFlight;
    private Instant lastAttemptStarted;
    private long attempts;

    public RediscoveryGate() {
        this(DEFAULT_DEBOUNCE, DEFAULT_COOLDOWN);
    }

    public RediscoveryGate(Duration debounce, Duration cooldown) {
        this.debounce = Objects.requireNonNull(debounce, "debounce");
        this.cooldown = Objects.requireNonNull(cooldown, "cooldown");
        if (debounce.isNegative() || cooldown.isNegative()) {
            throw new IllegalArgumentException("debounce and cooldown must not be negative");
        }
    }

    /**
     * A known resource answered 404. Returns the delay after which the
     * caller should run {@link #beginAttempt(Instant)}, or empty when a
     * discovery is already scheduled or running and this 404 is absorbed.
     */
    public synchronized Optional<Duration> noteGone(Instant now) {
        Objects.requireNonNull(now, "now");
        if (scheduled || inFlight) {
            return Optional.empty();
        }
        Duration delay = debounce;
        if (lastAttemptStarted != null) {
            Instant earliest = lastAttemptStarted.plus(cooldown);
            if (earliest.isAfter(now.plus(debounce))) {
                delay = Duration.between(now, earliest);
            }
        }
        scheduled = true;
        return Optional.of(delay);
    }

    /**
     * The scheduled moment arrived. False when an attempt is already
     * running or the schedule was cancelled; the caller then does nothing.
     */
    public synchronized boolean beginAttempt(Instant now) {
        Objects.requireNonNull(now, "now");
        if (inFlight || !scheduled) {
            return false;
        }
        scheduled = false;
        inFlight = true;
        lastAttemptStarted = now;
        attempts++;
        return true;
    }

    /** The attempt ended, however it ended. Cooldown runs from its start. */
    public synchronized void attemptFinished() {
        inFlight = false;
    }

    /** Device stopping or reconfigured: forget any pending schedule. */
    public synchronized void cancelScheduled() {
        scheduled = false;
    }

    public synchronized boolean scheduled() {
        return scheduled;
    }

    public synchronized boolean inFlight() {
        return inFlight;
    }

    public synchronized long attempts() {
        return attempts;
    }

    public synchronized Optional<Instant> lastAttemptStarted() {
        return Optional.ofNullable(lastAttemptStarted);
    }
}
