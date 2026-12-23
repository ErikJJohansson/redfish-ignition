package org.redfishignition.core.model;

import java.util.List;

/**
 * How one tag's scalar is pulled out of its source resource's JSON.
 * A spec, not a lambda, so browse diagnostics can show exactly where a
 * value comes from and tests can assert on it.
 *
 * <ul>
 *   <li>{@link Kind#SENSOR_EXCERPT} — a sensor excerpt property; the tag is
 *       its {@code Reading}. A defensively-accepted flat number also works
 *       (no conformant service sends one, but tolerating it costs nothing).</li>
 *   <li>{@link Kind#FIELD} — a scalar at a property path, e.g.
 *       {@code [Status, Health]} or {@code [PumpSpeedPercent, SpeedRPM]}.</li>
 *   <li>{@link Kind#LEAK_DETECTED} — the one deliberate derivation in the
 *       tree (D-05): boolean from {@code DetectorState}.</li>
 *   <li>{@link Kind#RAW_POINTER} — RFC 6901 JSON Pointer, raw hatch only.</li>
 *   <li>{@link Kind#STATIC} — a fact fixed at discovery (a resource URI,
 *       the discovery outcome). Poll status still applies: a gone resource
 *       does not keep reporting its URI with good quality.</li>
 * </ul>
 */
public record Extraction(Kind kind, List<String> propertyPath, String jsonPointer,
                         String staticValue) {

    public enum Kind {
        SENSOR_EXCERPT, FIELD, LEAK_DETECTED, RAW_POINTER, STATIC
    }

    public Extraction {
        propertyPath = propertyPath == null ? List.of() : List.copyOf(propertyPath);
    }

    /**
     * A sensor excerpt, top-level ({@code PowerWatts}) or nested
     * ({@code PolyPhaseCurrentAmps.Line1} on a Circuit). The path names the
     * excerpt object; the tag is its Reading.
     */
    public static Extraction excerpt(String... propertyPath) {
        return new Extraction(Kind.SENSOR_EXCERPT, List.of(propertyPath), null, null);
    }

    public static Extraction field(String... path) {
        return new Extraction(Kind.FIELD, List.of(path), null, null);
    }

    public static Extraction leakDetected() {
        return new Extraction(Kind.LEAK_DETECTED, List.of("DetectorState"), null, null);
    }

    public static Extraction rawPointer(String pointer) {
        return new Extraction(Kind.RAW_POINTER, List.of(), pointer, null);
    }

    public static Extraction staticText(String value) {
        return new Extraction(Kind.STATIC, List.of(), null, value);
    }

    /** One line for diagnostics, e.g. {@code FlowLitersPerMinute.Reading}. */
    public String describe() {
        return switch (kind) {
            case SENSOR_EXCERPT -> String.join(".", propertyPath) + ".Reading";
            case FIELD -> String.join(".", propertyPath);
            case LEAK_DETECTED -> "DetectorState in {Warning, Critical}";
            case RAW_POINTER -> "#" + jsonPointer;
            case STATIC -> "(discovery)";
        };
    }
}
