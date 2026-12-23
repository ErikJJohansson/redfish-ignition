package org.redfishignition.gateway;

import org.eclipse.milo.opcua.sdk.core.AccessLevel;
import org.eclipse.milo.opcua.stack.core.OpcUaDataType;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.junit.jupiter.api.Test;
import org.redfishignition.core.model.Extraction;
import org.redfishignition.core.model.Quality;
import org.redfishignition.core.model.SetpointWriter;
import org.redfishignition.core.model.TagNode;
import org.redfishignition.core.model.TagValue;
import org.redfishignition.core.model.ValueType;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UaTranslationTest {

    private static final Instant AT = Instant.parse("2026-12-21T00:00:00Z");

    @Test
    void badStaysBadWithNoValue() {
        // Even if a value sneaks in, bad quality drops it: never zero,
        // never false, never the last reading in disguise.
        TagValue bad = new TagValue("CDU_1/Secondary/Flow", 42.0,
                Quality.bad(Quality.Reason.STALE, "past grace"), AT);
        DataValue data = UaTranslation.dataValue(bad, AT.plusSeconds(5));
        assertTrue(data.getStatusCode().isBad());
        assertEquals(StatusCodes.Bad_Timeout, data.getStatusCode().getValue());
        assertNull(data.getValue().getValue());
        assertEquals(AT, data.getSourceTime().getJavaInstant());
    }

    @Test
    void blindDetectorIsSensorFailureNeverFalse() {
        TagValue blind = new TagValue("CDU_1/LeakDetection/D1/LeakDetected", null,
                Quality.bad(Quality.Reason.BLIND_DETECTOR, "Absent"), AT);
        DataValue data = UaTranslation.dataValue(blind, AT);
        assertEquals(StatusCodes.Bad_SensorFailure, data.getStatusCode().getValue());
        assertNull(data.getValue().getValue());
    }

    @Test
    void uncertainKeepsItsValueAndAgingStaysGood() {
        DataValue degraded = UaTranslation.dataValue(new TagValue("p", 3.5,
                Quality.uncertain(Quality.Reason.DEGRADED, "Degraded"), AT), AT);
        assertTrue(degraded.getStatusCode().isUncertain());
        assertEquals(3.5, degraded.getValue().getValue());

        DataValue aging = UaTranslation.dataValue(new TagValue("p", 3.5,
                Quality.aging("overdue, within grace"), AT), AT.plusSeconds(30));
        assertTrue(aging.getStatusCode().isGood());
        // Original acquisition time: the timestamp says how old it is.
        assertEquals(AT, aging.getSourceTime().getJavaInstant());
    }

    @Test
    void everyCoreReasonKeepsItsLevel() {
        for (Quality.Reason reason : Quality.Reason.values()) {
            assertTrue(UaTranslation.statusCode(Quality.bad(reason, "x")).isBad(), reason.name());
            assertTrue(UaTranslation.statusCode(Quality.uncertain(reason, "x")).isUncertain(),
                    reason.name());
        }
        assertEquals(StatusCodes.Bad_NoValue,
                UaTranslation.statusCode(Quality.bad(Quality.Reason.NO_VALUE, "null")).getValue());
        assertEquals(StatusCodes.Bad_ObjectDeleted,
                UaTranslation.statusCode(Quality.bad(Quality.Reason.GONE, "404")).getValue());
        assertEquals(StatusCodes.Bad_TypeMismatch,
                UaTranslation.statusCode(Quality.bad(Quality.Reason.TYPE_MISMATCH, "x")).getValue());
        assertEquals(StatusCodes.Bad_WaitingForInitialData,
                UaTranslation.statusCode(Quality.bad(Quality.Reason.NO_DATA, "x")).getValue());
    }

    @Test
    void samplingIntervalsClampToTheFloor() {
        Duration floor = Duration.ofSeconds(1);
        assertEquals(floor, UaTranslation.period(100, floor));      // faster than floor
        assertEquals(floor, UaTranslation.period(0, floor));        // "as fast as possible"
        assertEquals(floor, UaTranslation.period(-1, floor));       // "server default"
        assertEquals(floor, UaTranslation.period(Double.NaN, floor));
        assertEquals(Duration.ofSeconds(5), UaTranslation.period(5000, floor));
    }

    @Test
    void writeRefusalsAreDistinctCodes() {
        assertEquals(StatusCodes.Bad_NotWritable, write(SetpointWriter.Refusal.WRITES_DISABLED));
        assertEquals(StatusCodes.Bad_OutOfRange, write(SetpointWriter.Refusal.OUT_OF_RANGE));
        assertEquals(StatusCodes.Bad_StateNotActive, write(SetpointWriter.Refusal.CONTROL_DISABLED));
        assertEquals(StatusCodes.Bad_DeviceFailure, write(SetpointWriter.Refusal.DEVICE_REFUSED));
        assertEquals(StatusCodes.Bad_NoCommunication, write(SetpointWriter.Refusal.TRANSPORT_FAILURE));
        SetpointWriter.WriteResult ok = new SetpointWriter.WriteResult(
                SetpointWriter.Outcome.ACCEPTED_VERIFIED, SetpointWriter.Refusal.NONE,
                "p", 32.0, 30.0, 32.0, "/redfish/v1/x", null);
        assertTrue(UaTranslation.writeStatus(ok).isGood());
    }

    private static long write(SetpointWriter.Refusal refusal) {
        return UaTranslation.writeStatus(new SetpointWriter.WriteResult(
                SetpointWriter.Outcome.REFUSED, refusal, "p", 1.0, null, null, null, "why"))
                .getValue();
    }

    @Test
    void browseNodeMappingTypesUnitsAndAccess() {
        TagNode flow = new TagNode("CDU_1/Secondary/Flow", ValueType.DOUBLE, "L/min", false,
                "/redfish/v1/x", Extraction.excerpt("FlowLitersPerMinute"),
                "Secondary flow", TagNode.RateClass.TELEMETRY, true);
        assertEquals(OpcUaDataType.Double.getNodeId(), UaTranslation.dataType(flow.type()));
        assertEquals("Secondary flow [L/min]", UaTranslation.describe(flow));
        assertEquals(AccessLevel.READ_ONLY, UaTranslation.accessLevel(flow.writable()));
        assertEquals("Flow", NodePaths.name(flow.path()));
        assertEquals("CDU_1/Secondary", NodePaths.parent(flow.path()));

        TagNode setpoint = new TagNode("CDU_1/Secondary/Setpoints/SupplyTemperature",
                ValueType.DOUBLE, "°C", true, "/redfish/v1/x",
                Extraction.field("SupplyTemperatureControlCelsius", "SetPoint"),
                "Supply temperature setpoint", TagNode.RateClass.TELEMETRY, false);
        assertTrue(UaTranslation.accessLevel(setpoint.writable())
                .contains(AccessLevel.CurrentWrite));

        TagNode firmware = new TagNode("CDU_1/Info/FirmwareVersion", ValueType.STRING, null,
                false, "/redfish/v1/x", Extraction.field("FirmwareVersion"),
                "Firmware version", TagNode.RateClass.SLOW, false);
        assertEquals(OpcUaDataType.String.getNodeId(), UaTranslation.dataType(firmware.type()));
        assertTrue(UaTranslation.describe(firmware).contains("slow tag group"));

        assertEquals(OpcUaDataType.Int64.getNodeId(), UaTranslation.dataType(ValueType.LONG));
        assertEquals(OpcUaDataType.Boolean.getNodeId(), UaTranslation.dataType(ValueType.BOOLEAN));
        // A raw tag before its first good value is a Variant, not a guess.
        assertFalse(UaTranslation.dataType(ValueType.UNKNOWN)
                .equals(OpcUaDataType.Double.getNodeId()));
    }
}
