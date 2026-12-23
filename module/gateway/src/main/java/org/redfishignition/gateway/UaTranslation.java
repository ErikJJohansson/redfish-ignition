package org.redfishignition.gateway;

import org.eclipse.milo.opcua.sdk.core.AccessLevel;
import org.eclipse.milo.opcua.stack.core.OpcUaDataType;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.redfishignition.core.model.Quality;
import org.redfishignition.core.model.SetpointWriter;
import org.redfishignition.core.model.TagNode;
import org.redfishignition.core.model.TagValue;
import org.redfishignition.core.model.ValueType;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;

/**
 * The boundary, in one testable place: core's value/quality/timestamp
 * vocabulary to OPC UA's, and back for write refusals. Core never sees a
 * Milo type (docs/DESIGN.md section 2); this class is why it does not have
 * to.
 *
 * <p>Quality rules that must survive translation:
 * <ul>
 *   <li>Bad stays bad, with no value in the variant — never zero, never
 *       false, never the last good reading wearing bad quality's clothes
 *       or, worse, good quality's.</li>
 *   <li>Uncertain keeps its value: the number is the device's statement,
 *       handled with care (D-14).</li>
 *   <li>Aging-within-grace stays Good with its original acquisition
 *       timestamp; OPC UA has no "good but aging" code worth inventing,
 *       and the timestamp already says how old the reading is.</li>
 *   <li>A blind leak detector is {@code Bad_SensorFailure}, never a
 *       boolean. That is the single most important row in the table.</li>
 * </ul>
 *
 * <p>OPC UA status codes carry no message, so core's named reason and
 * detail cannot ride the value itself. The reason picks the closest
 * standard code below; the words live in the device log and in
 * {@code Diagnostics/Driver/LastError} / {@code LastWriteResult}. A driver
 * that could attach prose to every value would; this protocol cannot.
 */
public final class UaTranslation {

    private UaTranslation() {
    }

    public static StatusCode statusCode(Quality quality) {
        return switch (quality.level()) {
            case GOOD -> new StatusCode(StatusCodes.Good);
            case UNCERTAIN -> new StatusCode(switch (quality.reason()) {
                case DEGRADED -> StatusCodes.Uncertain_SubNormal;
                case TRANSITIONAL_STATE -> StatusCodes.Uncertain_InitialValue;
                case DISABLED -> StatusCodes.Uncertain_ConfigurationError;
                // An unknown State string from a newer schema, and anything
                // core adds later: uncertain, plainly, until it earns a
                // more specific code here.
                default -> StatusCodes.Uncertain;
            });
            case BAD -> new StatusCode(switch (quality.reason()) {
                case NO_VALUE -> StatusCodes.Bad_NoValue;
                case MISSING -> StatusCodes.Bad_NoData;
                case ABSENT -> StatusCodes.Bad_NotConnected;
                case OFFLINE -> StatusCodes.Bad_NoCommunication;
                case BLIND_DETECTOR -> StatusCodes.Bad_SensorFailure;
                case GONE -> StatusCodes.Bad_ObjectDeleted;
                case STALE -> StatusCodes.Bad_Timeout;
                case NO_DATA -> StatusCodes.Bad_WaitingForInitialData;
                case TYPE_MISMATCH -> StatusCodes.Bad_TypeMismatch;
                default -> StatusCodes.Bad;
            });
        };
    }

    /**
     * One core value as an OPC UA data value. Source timestamp is core's
     * acquisition time, never refreshed here; server timestamp is now.
     * Bad quality drops the variant even if core handed one over — belt
     * and braces, because core's contract already says it will not.
     */
    public static DataValue dataValue(TagValue value, Instant serverTime) {
        StatusCode status = statusCode(value.quality());
        Variant variant = value.quality().isBad() || value.value() == null
                ? Variant.NULL_VALUE
                : new Variant(value.value());
        return new DataValue(variant, status,
                new DateTime(value.timestamp()), new DateTime(serverTime));
    }

    public static DataValue dataValue(TagValue value) {
        return dataValue(value, Instant.now());
    }

    /** A bad value with a named code and honest timestamps, for bridge faults. */
    public static DataValue bad(long statusCode, Instant at) {
        return new DataValue(Variant.NULL_VALUE, new StatusCode(statusCode),
                new DateTime(at), new DateTime(at));
    }

    /**
     * Core scalar type to OPC UA data type. Raw tags whose type has not
     * been inferred yet browse as BaseDataType (Variant): the first good
     * value fixes the type in core, and the node is retyped then. Pretending
     * to know a raw tag is a double before the device says so would be the
     * kind of guess this driver exists to avoid.
     */
    public static NodeId dataType(ValueType type) {
        return switch (type) {
            case DOUBLE -> OpcUaDataType.Double.getNodeId();
            case LONG -> OpcUaDataType.Int64.getNodeId();
            case BOOLEAN -> OpcUaDataType.Boolean.getNodeId();
            case STRING -> OpcUaDataType.String.getNodeId();
            case UNKNOWN -> new NodeId(0, 24); // BaseDataType
        };
    }

    /** The core type a Java value implies, for retyping a raw node once. */
    public static Optional<ValueType> typeOf(Object value) {
        if (value instanceof Double || value instanceof Float) {
            return Optional.of(ValueType.DOUBLE);
        }
        if (value instanceof Long || value instanceof Integer) {
            return Optional.of(ValueType.LONG);
        }
        if (value instanceof Boolean) {
            return Optional.of(ValueType.BOOLEAN);
        }
        if (value instanceof String) {
            return Optional.of(ValueType.STRING);
        }
        return Optional.empty();
    }

    /**
     * A subscription's sampling interval, as a poll period. Ignition tag
     * groups hand the driver positive milliseconds; OPC UA also allows
     * -1 ("server default") and 0 ("as fast as possible"), neither of
     * which means anything polite to an embedded controller, so both take
     * the device's scan floor. The poll engine clamps to the floor again
     * regardless — this mapping just refuses to ask for nonsense first.
     */
    public static Duration period(double samplingIntervalMs, Duration scanFloor) {
        Duration requested = requestedPeriod(samplingIntervalMs, scanFloor);
        return requested.compareTo(scanFloor) < 0 ? scanFloor : requested;
    }

    /**
     * What the tag group actually asked for, unclamped (nonsense values
     * still take the floor). The poll plan gets this, not the clamped
     * period, so it can name which tags the scan floor clamped and by how
     * much; the engine does the clamping itself either way.
     */
    public static Duration requestedPeriod(double samplingIntervalMs, Duration scanFloor) {
        if (Double.isNaN(samplingIntervalMs) || samplingIntervalMs <= 0) {
            return scanFloor;
        }
        return Duration.ofMillis(Math.max(1, Math.round(samplingIntervalMs)));
    }

    /**
     * A setpoint write outcome as an OPC UA status. Accepted (verified or
     * not — the read-back words are in diagnostics) is Good; every refusal
     * is a distinct bad code where the standard has one, so a screen can
     * tell "out of range" from "writes are off" from "the CDU said no"
     * before anyone opens a log.
     */
    public static StatusCode writeStatus(SetpointWriter.WriteResult result) {
        if (result.accepted()) {
            return new StatusCode(StatusCodes.Good);
        }
        return new StatusCode(switch (result.refusal()) {
            case WRITES_DISABLED, NOT_A_SETPOINT -> StatusCodes.Bad_NotWritable;
            case UNKNOWN_TAG -> StatusCodes.Bad_NodeIdUnknown;
            case NON_FINITE_VALUE, OUT_OF_RANGE -> StatusCodes.Bad_OutOfRange;
            case CONTROL_ABSENT -> StatusCodes.Bad_NotSupported;
            case CONTROL_DISABLED, UNKNOWN_CONTROL_MODE -> StatusCodes.Bad_StateNotActive;
            case DEVICE_REFUSED -> StatusCodes.Bad_DeviceFailure;
            case TRANSPORT_FAILURE -> StatusCodes.Bad_NoCommunication;
            case NONE -> StatusCodes.Bad;
        });
    }

    /** Browse-time access: only allowlisted setpoints on a writes-enabled device write. */
    public static Set<AccessLevel> accessLevel(boolean writable) {
        return writable ? AccessLevel.READ_WRITE : AccessLevel.READ_ONLY;
    }

    /** Node description: core's words, plus units and rate class where they exist. */
    public static String describe(TagNode node) {
        StringBuilder text = new StringBuilder();
        if (node.description() != null && !node.description().isBlank()) {
            text.append(node.description());
        }
        if (node.units() != null && !node.units().isBlank()) {
            if (!text.isEmpty()) {
                text.append(" ");
            }
            // Units are the schema's SI units, stated, never converted
            // (DESIGN section 4.2). A UNECE-coded EngineeringUnits
            // property needs a code table this driver has not verified;
            // words it can stand behind beat codes it cannot.
            text.append("[").append(node.units()).append("]");
        }
        if (node.rateClass() == TagNode.RateClass.SLOW) {
            if (!text.isEmpty()) {
                text.append(" ");
            }
            text.append("(inventory: a slow tag group suits it)");
        }
        return text.toString();
    }
}
