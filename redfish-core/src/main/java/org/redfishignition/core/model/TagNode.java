package org.redfishignition.core.model;

/**
 * One browsable (or explicitly addressed raw) tag: stable path, type,
 * engineering units, source resource and extraction spec.
 *
 * <p>{@code stateSensitive} marks telemetry whose quality follows the
 * resource's {@code Status.State} (an offline connector's flow is bad, not
 * a number). Status, identity and diagnostics tags are not state-sensitive:
 * {@code Status/State} must stay readable precisely when it says
 * {@code Absent}, or the operator cannot see why everything else went bad.
 *
 * <p>{@code writable} is the browse-time truth (writes enabled in config,
 * control present, mode not Disabled at discovery). The write path
 * re-reads the device and is the authority; a mode that changes after
 * discovery is caught there, by name.
 */
public record TagNode(String path, ValueType type, String units, boolean writable,
                      String sourceUri, Extraction extraction, String description,
                      RateClass rateClass, boolean stateSensitive) {

    /**
     * Advisory scan class. Telemetry is the point; identity and ratings are
     * inventory and polling them at scan rate wastes the controller
     * (DESIGN section 4.1). The subscriber's requested period still wins —
     * this is what browse suggests, not a floor the model enforces.
     */
    public enum RateClass {
        TELEMETRY, SLOW
    }

    /** Last path segment, e.g. {@code Flow} for {@code CDU_1/Secondary/Flow}. */
    public String name() {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? path : path.substring(slash + 1);
    }

    /** Parent folder path, or "" for a top-level tag. */
    public String parent() {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? "" : path.substring(0, slash);
    }
}
