package org.redfishignition.core.poll;

import java.time.Duration;
import java.util.Objects;
import java.util.function.DoubleSupplier;

/**
 * Retry discipline for a service that answered discovery with no cooling
 * equipment at all (live gate, Dec 2026).
 *
 * <p>The 404 gate ({@link RediscoveryGate}) cannot cover this case: an empty
 * tree polls nothing, so nothing can 404, so the return of the equipment
 * would never be noticed until an operator restarted the device. The same
 * hole exists at first discovery — a controller still booting, or one whose
 * thermal equipment appears after a firmware service starts, answered
 * honestly and was then believed forever.
 *
 * <p>So an empty tree is re-discovered on a bounded backoff: the configured
 * discovery-retry interval (floored, because discovery is dozens of GETs),
 * doubling per consecutive empty or failed attempt, capped, with jitter so
 * a fleet that booted together does not re-discover in lockstep. It never
 * gives up — equipment that returns after a weekend should be found without
 * a restart — and at the cap it costs one discovery per cap interval, which
 * is not a storm against any controller. Auth and TLS-pin failures are the
 * caller's business and must stop the retry: credential loops trip lockouts
 * and a changed certificate needs an operator (D-17).
 *
 * <p>Pure decision logic, like the 404 gate: the caller owns scheduling.
 * "Empty" means no cooling units. A tree with units and warnings is not
 * retried here — partial damage polls, and polling is what 404s.
 */
public final class EmptyTreeRetry {

    public static final Duration MIN_INTERVAL = Duration.ofSeconds(30);
    public static final Duration DEFAULT_CAP = Duration.ofMinutes(15);

    private final Duration base;
    private final Duration cap;
    private final DoubleSupplier jitter;

    private int consecutive;
    private long attempts;

    public EmptyTreeRetry(Duration discoveryRetry) {
        this(discoveryRetry, DEFAULT_CAP, Math::random);
    }

    public EmptyTreeRetry(Duration discoveryRetry, Duration cap, DoubleSupplier jitter) {
        Objects.requireNonNull(discoveryRetry, "discoveryRetry");
        this.cap = Objects.requireNonNull(cap, "cap");
        this.jitter = Objects.requireNonNull(jitter, "jitter");
        this.base = discoveryRetry.compareTo(MIN_INTERVAL) < 0 ? MIN_INTERVAL : discoveryRetry;
        if (cap.compareTo(this.base) < 0) {
            throw new IllegalArgumentException("empty-tree retry cap is below its base interval");
        }
    }

    /**
     * Discovery produced no units, or an empty-tree retry failed in
     * transport. Returns the delay before the next attempt.
     */
    public synchronized Duration noteEmptyOrFailed() {
        double millis = base.toMillis() * Math.pow(2, Math.min(consecutive, 30));
        consecutive++;
        millis += millis * 0.2 * jitter.getAsDouble();
        return Duration.ofMillis((long) Math.min(millis, cap.toMillis()));
    }

    /** An empty-tree retry attempt is actually running. */
    public synchronized void attemptStarted() {
        attempts++;
    }

    /** Equipment is back (or was never gone): forget the backoff. */
    public synchronized void notePopulated() {
        consecutive = 0;
    }

    public synchronized int consecutive() {
        return consecutive;
    }

    public synchronized long attempts() {
        return attempts;
    }
}
