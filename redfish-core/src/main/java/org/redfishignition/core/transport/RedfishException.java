package org.redfishignition.core.transport;

/**
 * Base type for every failure the Redfish client reports. Checked on
 * purpose: talking to an embedded controller fails in ordinary ways
 * (timeouts, 401s, vanished resources) and callers should have to say
 * what they do about it.
 */
public class RedfishException extends Exception {

    private final ErrorClass errorClass;

    public RedfishException(ErrorClass errorClass, String message) {
        super(message);
        this.errorClass = errorClass;
    }

    public RedfishException(ErrorClass errorClass, String message, Throwable cause) {
        super(message, cause);
        this.errorClass = errorClass;
    }

    /** Coarse failure class, for metrics and diagnostics. */
    public ErrorClass errorClass() {
        return errorClass;
    }
}
