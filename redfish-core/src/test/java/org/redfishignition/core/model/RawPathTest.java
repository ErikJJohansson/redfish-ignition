package org.redfishignition.core.model;

import org.junit.jupiter.api.Test;
import org.redfishignition.core.poll.PollStatus;
import org.redfishignition.core.testutil.Fixtures;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RawPathTest {

    private static final String ROOT = "/redfish/v1/";

    @Test
    void roundTrips() {
        String path = RawPath.of("/redfish/v1/Chassis/CDU1/Sensors/Inlet", "/Reading");
        assertEquals("Raw/%2Fredfish%2Fv1%2FChassis%2FCDU1%2FSensors%2FInlet#/Reading", path);
        RawPath parsed = RawPath.parse(path, ROOT);
        assertEquals("/redfish/v1/Chassis/CDU1/Sensors/Inlet", parsed.resourceUri());
        assertEquals("/Reading", parsed.jsonPointer());
        assertEquals(path, parsed.tagPath());
        // Service root itself is addressable; array indices and escapes pass.
        assertEquals("/Members/0/@odata.id",
                RawPath.parse(RawPath.of("/redfish/v1", "/Members/0/@odata.id"), ROOT)
                        .jsonPointer());
        assertEquals("/Oem/a~1b~0c",
                RawPath.parse(RawPath.of("/redfish/v1/Chassis/1", "/Oem/a~1b~0c"), ROOT)
                        .jsonPointer());
    }

    @Test
    void refusalsAreNamed() {
        assertRefusal(RawPath.Refusal.NOT_RAW, "CDU_1/Secondary/Flow");
        assertRefusal(RawPath.Refusal.MISSING_POINTER_SEPARATOR, "Raw/%2Fredfish%2Fv1");
        assertRefusal(RawPath.Refusal.BAD_PERCENT_ENCODING, "Raw/%2#/Reading");
        assertRefusal(RawPath.Refusal.BAD_PERCENT_ENCODING, "Raw/%zz#/Reading");
        assertRefusal(RawPath.Refusal.ABSOLUTE_URL,
                RawPath.of("https://192.0.2.11/redfish/v1/Chassis/1", "/Reading"));
        assertRefusal(RawPath.Refusal.NOT_SERVICE_RELATIVE, RawPath.of("redfish/v1", "/x"));
        assertRefusal(RawPath.Refusal.NOT_SERVICE_RELATIVE, RawPath.of("//redfish/v1", "/x"));
        assertRefusal(RawPath.Refusal.ESCAPE,
                RawPath.of("/redfish/v1/Chassis/../SessionService", "/x"));
        assertRefusal(RawPath.Refusal.QUERY_OR_FRAGMENT,
                RawPath.of("/redfish/v1/Chassis/1?$expand=*", "/x"));
        assertRefusal(RawPath.Refusal.OUTSIDE_SERVICE_ROOT, RawPath.of("/etc/passwd", "/x"));
        assertRefusal(RawPath.Refusal.OUTSIDE_SERVICE_ROOT,
                RawPath.of("/redfish/v1evil/Chassis", "/x"));
        assertRefusal(RawPath.Refusal.BAD_JSON_POINTER,
                "Raw/%2Fredfish%2Fv1#Reading");
        assertRefusal(RawPath.Refusal.BAD_JSON_POINTER,
                "Raw/%2Fredfish%2Fv1#/a~2b");
    }

    private static void assertRefusal(RawPath.Refusal expected, String path) {
        RawPath.RawPathException e = assertThrows(RawPath.RawPathException.class,
                () -> RawPath.parse(path, ROOT), path);
        assertEquals(expected, e.refusal(), path);
    }

    @Test
    void scalarTypingIsInferredOnceAndHeld() throws Exception {
        String path = RawPath.of("/redfish/v1/Chassis/CDU1/Sensors/Inlet", "/Reading");
        TagNode node = new TagNode(path, ValueType.UNKNOWN, null, false,
                "/redfish/v1/Chassis/CDU1/Sensors/Inlet",
                Extraction.rawPointer("/Reading"), "raw",
                TagNode.RateClass.TELEMETRY, false);
        ValueExtractor extractor = new ValueExtractor();
        Instant now = Instant.parse("2026-01-01T00:00:00Z");

        TagValue first = extractor.extract(node, Fixtures.mapper().readTree("{\"Reading\":32}"),
                PollStatus.GOOD, now, now, null);
        assertEquals(Double.valueOf(32.0), first.asDouble(), "number is F8, even integral");
        assertEquals(ValueType.DOUBLE, extractor.inferredRawType(path).orElseThrow());

        TagValue changed = extractor.extract(node,
                Fixtures.mapper().readTree("{\"Reading\":\"warm\"}"),
                PollStatus.GOOD, now, now, null);
        assertEquals(Quality.Reason.TYPE_MISMATCH, changed.quality().reason(),
                "a type change is bad quality, not a silent retype");
        assertNull(changed.value());

        TagValue missing = extractor.extract(node, Fixtures.mapper().readTree("{}"),
                PollStatus.GOOD, now, now, null);
        assertEquals(Quality.Reason.MISSING, missing.quality().reason());
        assertNull(missing.value(), "missing is never zero");

        TagValue object = extractor.extract(node,
                Fixtures.mapper().readTree("{\"Reading\":{\"nested\":1}}"),
                PollStatus.GOOD, now, now, null);
        assertEquals(Quality.Reason.TYPE_MISMATCH, object.quality().reason(),
                "raw tags are scalars");
    }
}
