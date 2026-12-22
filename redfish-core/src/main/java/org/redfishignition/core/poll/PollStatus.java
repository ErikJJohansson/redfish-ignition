package org.redfishignition.core.poll;

/**
 * Quality-ish status of a polled resource. The model/module layer binds
 * these to platform quality codes; core keeps its own honest enum
 * (DESIGN section 7).
 */
public enum PollStatus {
    /** Fresh reading from a successful poll (or a 304 confirming it current). */
    GOOD,
    /** A poll failed or is overdue, but the last value is within grace. Original timestamp. */
    AGING,
    /** Past grace. The last body is included for diagnostics, not for display as data. */
    STALE,
    /** Never polled successfully. */
    FAILED,
    /** The resource answered 404: it was there at discovery, it is not now. Flag re-discovery. */
    GONE
}
