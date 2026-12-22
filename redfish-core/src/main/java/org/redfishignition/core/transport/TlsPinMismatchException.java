package org.redfishignition.core.transport;

/**
 * The leaf certificate does not match the pinned fingerprint. This is a
 * hard failure by design: certificate rotation is a real event, but it
 * requires an operator to explicitly re-pin. Silent acceptance would
 * make the pin worthless.
 */
public class TlsPinMismatchException extends RedfishException {

    private final String expectedFingerprint;
    private final String observedFingerprint;

    public TlsPinMismatchException(String expectedFingerprint, String observedFingerprint) {
        super(ErrorClass.TLS,
                "TLS certificate fingerprint mismatch: pinned " + expectedFingerprint
                        + " but the service presented " + observedFingerprint
                        + ". If the certificate was legitimately rotated, re-pin explicitly.");
        this.expectedFingerprint = expectedFingerprint;
        this.observedFingerprint = observedFingerprint;
    }

    public String expectedFingerprint() {
        return expectedFingerprint;
    }

    public String observedFingerprint() {
        return observedFingerprint;
    }
}
