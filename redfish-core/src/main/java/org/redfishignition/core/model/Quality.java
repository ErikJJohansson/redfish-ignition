package org.redfishignition.core.model;

/**
 * Honest quality for one value (DESIGN section 7): a level, a named
 * reason, and a human-readable detail for diagnostics. "The value is X"
 * and the several ways of not knowing are different answers, and an
 * operator screen deserves to tell them apart.
 *
 * <p>Rules that matter most:
 * <ul>
 *   <li>{@code Status.Health} Warning/Critical does <b>not</b> degrade
 *       quality — health is data, carried by its own tags, and the reading
 *       beside it is still the reading.</li>
 *   <li>A blind leak detector (Absent/Unavailable) is {@link Reason#BLIND_DETECTOR}
 *       bad, never {@code false} with good quality.</li>
 *   <li>A standby-spare pump is good: 0&nbsp;% speed is the truth about a
 *       spare, not a fault.</li>
 *   <li>Poll overdue but within grace is good with {@link Reason#AGING}
 *       and the original acquisition timestamp (DESIGN section 7 table);
 *       past grace it is {@link Reason#STALE} bad with no value.</li>
 * </ul>
 */
public record Quality(Level level, Reason reason, String detail) {

    public enum Level {
        GOOD, UNCERTAIN, BAD
    }

    public enum Reason {
        NONE,
        /** Last value, poll overdue but within grace. Original timestamp. */
        AGING,
        /** {@code Status.State} Degraded: value present, equipment unhappy. */
        DEGRADED,
        /** Starting/Updating/InTest/Quiesced/Deferring/Qualified. */
        TRANSITIONAL_STATE,
        /** {@code Status.State} Disabled: value published, equipment off. */
        DISABLED,
        /** A State string this driver does not know (newer schema). */
        UNKNOWN_STATE,
        /** Property or reading published as JSON null, or excerpt without a reading. */
        NO_VALUE,
        /** Property that was present at discovery is not in the payload now. */
        MISSING,
        /** {@code Status.State} Absent. */
        ABSENT,
        /** {@code UnavailableOffline} / {@code StandbyOffline}. */
        OFFLINE,
        /** Leak detector Absent/Unavailable/unknown: blind, never "dry". */
        BLIND_DETECTOR,
        /** Resource answered 404; it was there at discovery. Flag re-discovery. */
        GONE,
        /** Poll past grace / in backoff. */
        STALE,
        /** Never read successfully. */
        NO_DATA,
        /** Value present but not the type the tag holds (raw type change included). */
        TYPE_MISMATCH,
        /**
         * {@code BreakerState} is {@code Tripped}: the readings beside it are
         * the device's statement (typically an honest 0 A) and are kept, but
         * a tripped circuit is not normal data. {@code Off} — breaker or
         * outlet — is an operator state, not a fault, and stays good.
         */
        BREAKER_TRIPPED
    }

    public static Quality good() {
        return new Quality(Level.GOOD, Reason.NONE, null);
    }

    public static Quality aging(String detail) {
        return new Quality(Level.GOOD, Reason.AGING, detail);
    }

    public static Quality uncertain(Reason reason, String detail) {
        return new Quality(Level.UNCERTAIN, reason, detail);
    }

    public static Quality bad(Reason reason, String detail) {
        return new Quality(Level.BAD, reason, detail);
    }

    public boolean isGood() {
        return level == Level.GOOD;
    }

    public boolean isBad() {
        return level == Level.BAD;
    }
}
