package org.redfishignition.core.model;

import com.fasterxml.jackson.databind.JsonNode;
import org.redfishignition.core.poll.PollStatus;
import org.redfishignition.core.poll.ResourceUpdate;
import org.redfishignition.core.raw.RawAccess;
import org.redfishignition.core.transport.RedfishJson;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Turns one polled resource body into tag values with quality: poll status
 * first, then the payload's own {@code Status}, then the extraction itself
 * (DESIGN section 7).
 *
 * <p>One instance per subscription set, because raw tags carry state: a raw
 * tag's type is inferred once from its first good scalar and then held, so a
 * later type change is bad quality, not a silent retype (DESIGN section 5).
 * Curated extraction is stateless. Thread-safe.
 *
 * <p>State mapping for state-sensitive telemetry:
 * <pre>
 * Enabled, StandbySpare                     good (a spare reading 0 is the truth)
 * Degraded                                  uncertain
 * Starting/Updating/InTest/Quiesced/
 *   Deferring/Qualified                     uncertain, transitional
 * Disabled                                  uncertain (published, but off)
 * unknown State string                      uncertain (newer schema, value kept)
 * Absent                                    bad, absent
 * UnavailableOffline, StandbyOffline        bad, offline
 * no Status at all                          good (many resources publish none)
 * </pre>
 * Health never degrades a reading: Warning/Critical health is data on its
 * own tag, and the reading beside it is still the reading.
 */
public final class ValueExtractor {

    private final Map<String, ValueType> rawTypes = new ConcurrentHashMap<>();

    /** Schema enums for the two state words an operator alarms on by string
     *  equality. A value outside them is kept, Uncertain: "ON" wearing Good
     *  is a state no alarm on "On" will ever see, and normalising it would be
     *  inventing the vendor's meaning. Newer-schema values land here too,
     *  exactly as an unknown {@code Status.State} does. */
    private static final Map<String, Set<String>> STATE_ENUMS = Map.of(
            "PowerState", Set.of("On", "Off", "PoweringOn", "PoweringOff", "Paused",
                    "Sleeping", "Hibernating"),
            "BreakerState", Set.of("Normal", "Tripped", "Off"));

    /** Type a raw tag has been pinned to, once inferred. For diagnostics. */
    public Optional<ValueType> inferredRawType(String path) {
        return Optional.ofNullable(rawTypes.get(path));
    }

    public TagValue extract(TagNode node, ResourceUpdate update) {
        return extract(node, update.body(), update.status(), update.acquiredAt(),
                update.eventAt(), update.lastError());
    }

    public TagValue extract(TagNode node, JsonNode body, PollStatus poll, Instant acquiredAt,
                            Instant eventAt, String lastError) {
        Instant timestamp = acquiredAt != null ? acquiredAt : eventAt;
        switch (poll) {
            case GONE -> {
                return bad(node, Quality.Reason.GONE,
                        "resource answered 404; re-discovery flagged: " + node.sourceUri(),
                        timestamp);
            }
            case STALE -> {
                return bad(node, Quality.Reason.STALE,
                        "poll past grace" + suffix(lastError), timestamp);
            }
            case FAILED -> {
                return bad(node, Quality.Reason.NO_DATA,
                        "never read successfully" + suffix(lastError), timestamp);
            }
            case GOOD, AGING -> {
                // fall through with the body
            }
        }
        if (body == null) {
            return bad(node, Quality.Reason.NO_DATA, "no body" + suffix(lastError), timestamp);
        }
        boolean aging = poll == PollStatus.AGING;

        // The blind-detector rule outranks the reading itself: a detector
        // that cannot see must never produce false. It also outranks the
        // generic state table for this tag: a detector that is absent or
        // offline outright is still, specifically, a blind detector --
        // that is the reason an operator alarms on, so that is the reason
        // the tag carries. The device state stays in the detail.
        if (node.extraction().kind() == Extraction.Kind.LEAK_DETECTED) {
            Quality state = stateQuality(stateOf(body));
            if (state != null && state.isBad()) {
                return bad(node, Quality.Reason.BLIND_DETECTOR,
                        state.detail() + "; detector cannot see", timestamp);
            }
            return leakDetected(node, body, state, aging, timestamp);
        }

        Quality stateQuality = node.stateSensitive() ? stateQuality(stateOf(body)) : null;
        if (stateQuality == null && !node.stateSensitive()
                && node.extraction().kind() != Extraction.Kind.STATIC
                && node.extraction().kind() != Extraction.Kind.RAW_POINTER
                && !(node.extraction().propertyPath().size() > 0 && node.extraction().propertyPath().get(0).equals("Status"))) {
            // Degraded and Disabled only degrade telemetry, but Absent or
            // offline is not a state a curated tag can wear Good: an absent
            // outlet reading PowerState "On" with good quality is a lie an
            // operator acts on. Status itself stays readable (that is how
            // the absence is seen), static discovery facts stand, and Raw/
            // is the explicit escape hatch, left as published.
            Quality absent = stateQuality(stateOf(body));
            if (absent != null && absent.isBad()) {
                stateQuality = absent;
            }
        }
        if (stateQuality != null && stateQuality.isBad()) {
            return new TagValue(node.path(), null, stateQuality, timestamp);
        }
        if (stateQuality == null && node.stateSensitive()
                && "Tripped".equals(RedfishJson.text(body, "BreakerState"))) {
            // A tripped breaker's 0 A is the truth, kept with care; the
            // BreakerState tag itself is not state-sensitive and reads
            // "Tripped" with good quality, which is what alarms on.
            stateQuality = Quality.uncertain(Quality.Reason.BREAKER_TRIPPED,
                    "BreakerState is Tripped");
        }

        Located located = locate(node, body);
        if (located.quality() != null) {
            return new TagValue(node.path(), null, located.quality(), timestamp);
        }
        if (node.extraction().kind() == Extraction.Kind.RAW_POINTER) {
            return raw(node, located.node(), stateQuality, aging, timestamp);
        }
        Object value = convert(node.type(), located.node());
        if (value == null) {
            return bad(node, Quality.Reason.TYPE_MISMATCH,
                    node.extraction().describe() + " is " + describeNode(located.node())
                            + ", tag holds " + node.type(), timestamp);
        }
        if (stateQuality == null) {
            stateQuality = unknownStateWord(node, value);
        }
        return new TagValue(node.path(), value, combine(stateQuality, aging), timestamp);
    }

    /** Uncertain for a curated PowerState/BreakerState outside its schema
     *  enum; null for everything else, Raw/ included (as published there). */
    private static Quality unknownStateWord(TagNode node, Object value) {
        if (!(value instanceof String word)
                || node.extraction().kind() != Extraction.Kind.FIELD
                || node.extraction().propertyPath().size() != 1) {
            return null;
        }
        String field = node.extraction().propertyPath().get(0);
        Set<String> allowed = STATE_ENUMS.get(field);
        if (allowed == null || allowed.contains(word)) {
            return null;
        }
        return Quality.uncertain(Quality.Reason.UNKNOWN_STATE,
                field + " is \"" + word + "\", not in the schema enum " + allowed
                        + "; kept as published, never normalised");
    }

    // ---- quality --------------------------------------------------------------

    /**
     * Quality implied by a {@code Status.State} string, or null when the
     * state is fine (or absent). Public so the module and tests bind to the
     * same table the extractor uses.
     */
    public static Quality stateQuality(String state) {
        if (state == null) {
            return null;
        }
        return switch (state) {
            case "Enabled", "StandbySpare" -> null;
            case "Absent" -> Quality.bad(Quality.Reason.ABSENT, "Status.State is Absent");
            case "UnavailableOffline", "StandbyOffline" ->
                    Quality.bad(Quality.Reason.OFFLINE, "Status.State is " + state);
            case "Degraded" ->
                    Quality.uncertain(Quality.Reason.DEGRADED, "Status.State is Degraded");
            case "Disabled" ->
                    Quality.uncertain(Quality.Reason.DISABLED, "Status.State is Disabled");
            case "Starting", "Updating", "InTest", "Quiesced", "Deferring", "Qualified" ->
                    Quality.uncertain(Quality.Reason.TRANSITIONAL_STATE,
                            "Status.State is " + state);
            default -> Quality.uncertain(Quality.Reason.UNKNOWN_STATE,
                    "unknown Status.State: " + state);
        };
    }

    private static String stateOf(JsonNode body) {
        JsonNode status = body.get("Status");
        return status != null && status.isObject() ? RedfishJson.text(status, "State") : null;
    }

    private static Quality combine(Quality stateQuality, boolean aging) {
        if (stateQuality != null) {
            // Uncertain already says "handle with care"; aging goes in the detail.
            return aging
                    ? Quality.uncertain(stateQuality.reason(),
                            stateQuality.detail() + "; poll overdue, last value")
                    : stateQuality;
        }
        return aging ? Quality.aging("poll overdue but within grace; last value")
                : Quality.good();
    }

    private TagValue leakDetected(TagNode node, JsonNode body, Quality stateQuality,
                                  boolean aging, Instant timestamp) {
        JsonNode state = body.get("DetectorState");
        if (state == null) {
            return bad(node, Quality.Reason.MISSING, "DetectorState is gone", timestamp);
        }
        if (state.isNull() || !state.isTextual()) {
            return bad(node, Quality.Reason.BLIND_DETECTOR,
                    "DetectorState is " + describeNode(state), timestamp);
        }
        return switch (state.asText()) {
            case "OK" -> new TagValue(node.path(), false, combine(stateQuality, aging), timestamp);
            case "Warning", "Critical" ->
                    new TagValue(node.path(), true, combine(stateQuality, aging), timestamp);
            // Absent, Unavailable, and anything a newer schema invents: a
            // detector this driver cannot interpret is blind, never dry.
            default -> bad(node, Quality.Reason.BLIND_DETECTOR,
                    "DetectorState is " + state.asText(), timestamp);
        };
    }

    // ---- locating the scalar ----------------------------------------------------

    /** Either the located JSON node, or the bad quality explaining its absence. */
    private record Located(JsonNode node, Quality quality) {
        static Located of(JsonNode node) {
            return new Located(node, null);
        }

        static Located bad(Quality quality) {
            return new Located(null, quality);
        }
    }

    private Located locate(TagNode node, JsonNode body) {
        Extraction extraction = node.extraction();
        return switch (extraction.kind()) {
            case STATIC -> Located.of(textNode(extraction.staticValue()));
            case SENSOR_EXCERPT -> excerpt(node, body);
            case FIELD -> field(node, body);
            case RAW_POINTER -> {
                Optional<JsonNode> found = RawAccess.extract(body, extraction.jsonPointer());
                if (found.isEmpty()) {
                    yield Located.bad(Quality.bad(Quality.Reason.MISSING,
                            "pointer " + extraction.jsonPointer() + " not in payload"));
                }
                yield found.get().isNull()
                        ? Located.bad(Quality.bad(Quality.Reason.NO_VALUE,
                                "pointer " + extraction.jsonPointer() + " is null"))
                        : Located.of(found.get());
            }
            case LEAK_DETECTED -> throw new IllegalStateException("handled before locate()");
        };
    }

    private Located excerpt(TagNode node, JsonNode body) {
        String property = String.join(".", node.extraction().propertyPath());
        JsonNode excerpt = body;
        for (String segment : node.extraction().propertyPath()) {
            if (excerpt == null || !excerpt.isObject() || !excerpt.has(segment)) {
                return Located.bad(Quality.bad(Quality.Reason.MISSING,
                        property + " was present at discovery, is not now"));
            }
            excerpt = excerpt.get(segment);
        }
        if (excerpt.isNull()) {
            return Located.bad(Quality.bad(Quality.Reason.NO_VALUE, property + " is null"));
        }
        if (excerpt.isNumber()) {
            return Located.of(excerpt); // flat number, tolerated defensively
        }
        if (!excerpt.isObject()) {
            return Located.bad(Quality.bad(Quality.Reason.TYPE_MISMATCH,
                    property + " is " + describeNode(excerpt) + ", not a sensor excerpt"));
        }
        JsonNode reading = excerpt.get("Reading");
        if (reading == null || reading.isNull()) {
            return Located.bad(Quality.bad(Quality.Reason.NO_VALUE,
                    property + " excerpt has no Reading"));
        }
        return Located.of(reading);
    }

    private Located field(TagNode node, JsonNode body) {
        JsonNode current = body;
        for (String segment : node.extraction().propertyPath()) {
            if (current == null || !current.isObject() || !current.has(segment)) {
                return Located.bad(Quality.bad(Quality.Reason.MISSING,
                        node.extraction().describe() + " was present at discovery, is not now"));
            }
            current = current.get(segment);
        }
        if (current.isNull()) {
            return Located.bad(Quality.bad(Quality.Reason.NO_VALUE,
                    node.extraction().describe() + " is null"));
        }
        return Located.of(current);
    }

    // ---- typing -------------------------------------------------------------------

    private TagValue raw(TagNode node, JsonNode scalar, Quality stateQuality, boolean aging,
                         Instant timestamp) {
        ValueType seen = scalarType(scalar);
        if (seen == null) {
            return bad(node, Quality.Reason.TYPE_MISMATCH,
                    "raw pointer holds " + describeNode(scalar) + "; raw tags are scalars",
                    timestamp);
        }
        ValueType held = rawTypes.putIfAbsent(node.path(), seen);
        if (held != null && held != seen) {
            return bad(node, Quality.Reason.TYPE_MISMATCH,
                    "raw tag holds " + held + ", payload now sends " + seen, timestamp);
        }
        return new TagValue(node.path(), convert(seen, scalar),
                combine(stateQuality, aging), timestamp);
    }

    private static ValueType scalarType(JsonNode node) {
        if (node.isNumber()) {
            return ValueType.DOUBLE; // DESIGN section 5: number is F8, held
        }
        if (node.isBoolean()) {
            return ValueType.BOOLEAN;
        }
        if (node.isTextual()) {
            return ValueType.STRING;
        }
        return null;
    }

    /** Convert or return null. No string-to-number heroics: types are contracts. */
    private static Object convert(ValueType type, JsonNode node) {
        return switch (type) {
            // 1e999 parses to Infinity; an infinite flow is a defect, not a reading.
            case DOUBLE -> node.isNumber() && Double.isFinite(node.asDouble())
                    ? node.asDouble() : null;
            case LONG -> toLong(node);
            case BOOLEAN -> node.isBoolean() ? node.asBoolean() : null;
            case STRING -> node.isTextual() ? node.asText() : null;
            case UNKNOWN -> null;
        };
    }

    private static Long toLong(JsonNode node) {
        if (node.isIntegralNumber()) {
            return node.asLong();
        }
        // 1500000.0 is an integer a stack serialized loosely; 1500000.5 is not.
        if (node.isNumber() && Double.isFinite(node.asDouble())
                && node.asDouble() == Math.rint(node.asDouble())
                && Math.abs(node.asDouble()) < 9.223372036854776E18) {
            return (long) node.asDouble();
        }
        return null;
    }

    private static JsonNode textNode(String value) {
        return com.fasterxml.jackson.databind.node.TextNode.valueOf(value == null ? "" : value);
    }

    private static String describeNode(JsonNode node) {
        if (node == null) {
            return "absent";
        }
        if (node.isNull()) {
            return "null";
        }
        if (node.isObject()) {
            return "an object";
        }
        if (node.isArray()) {
            return "an array";
        }
        if (node.isNumber()) {
            return "a number";
        }
        if (node.isBoolean()) {
            return "a boolean";
        }
        return "a string";
    }

    private static String suffix(String lastError) {
        return lastError == null || lastError.isBlank() ? "" : ": " + lastError;
    }

    private static TagValue bad(TagNode node, Quality.Reason reason, String detail,
                                Instant timestamp) {
        return new TagValue(node.path(), null, Quality.bad(reason, detail), timestamp);
    }
}
