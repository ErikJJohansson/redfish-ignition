package org.redfishignition.core.transport;

/** How the client authenticates to a service. */
public enum AuthMode {
    /**
     * Session auth (DSP0266) when the service publishes a sessions
     * collection; HTTP Basic only as a fallback when sessions are
     * absent. This is the default.
     */
    SESSION,
    /** HTTP Basic on every request, explicitly configured. */
    BASIC,
    /** No credentials. Some lab stacks allow anonymous reads. */
    NONE
}
