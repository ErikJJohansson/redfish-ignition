package org.redfishignition.core.model;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redfishignition.core.model.SetpointWriter.Outcome;
import org.redfishignition.core.model.SetpointWriter.Refusal;
import org.redfishignition.core.model.SetpointWriter.WriteResult;
import org.redfishignition.core.testutil.Fixtures;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SetpointWriterTest {

    private static final String SUPPLY = "CDU_1/Secondary/Setpoints/SupplyTemperature";

    private TestCdu cdu;

    @BeforeEach
    void setUp() throws Exception {
        cdu = TestCdu.start();
        cdu.server.resetCounts();
    }

    @AfterEach
    void tearDown() {
        cdu.close();
    }

    private SetpointWriter writer(boolean writes) {
        return new SetpointWriter(cdu.client,
                cdu.tree(ModelConfig.defaults().withWritesEnabled(writes)));
    }

    private ObjectNode excerpt(String property) {
        return (ObjectNode) cdu.live(TestCdu.SECONDARY).get(property);
    }

    @Test
    void readOnlyDefaultRefusesBeforeAnyRequest() {
        WriteResult result = writer(false).write(SUPPLY, 30);
        assertEquals(Outcome.REFUSED, result.outcome());
        assertEquals(Refusal.WRITES_DISABLED, result.refusal());
        assertEquals(0, cdu.server.totalRequests(), "a read-only device is not even asked");
    }

    @Test
    void connectorPatchWhenNoDataSourceUri() {
        // The fixture (and the simulator, and many stacks) publish no Control
        // resources: the write is a partial excerpt on the connector.
        WriteResult result = writer(true).write(SUPPLY, 30);
        assertEquals(Outcome.ACCEPTED_VERIFIED, result.outcome(), result.detail());
        assertEquals(Double.valueOf(32.0), result.previous());
        assertEquals(Double.valueOf(30.0), result.deviceValue(), "read back, not assumed");
        assertEquals(TestCdu.SECONDARY, result.patchedUri());
        assertEquals(1, cdu.server.count("PATCH", TestCdu.SECONDARY));
        assertEquals(30.0, cdu.server.lastPatch(TestCdu.SECONDARY)
                .get("SupplyTemperatureControlCelsius").get("SetPoint").asDouble());
        assertEquals(1, cdu.server.lastPatch(TestCdu.SECONDARY).size(),
                "partial excerpt: the setpoint and nothing else");
    }

    @Test
    void dataSourceUriPatchesControlAndReadBackStaysHonest() throws Exception {
        String control = "/redfish/v1/Chassis/CDU1/Controls/SupplyTemperature";
        cdu.server.put(control, Fixtures.mapper().readTree(
                "{\"Id\":\"SupplyTemperature\",\"SetPoint\":32,\"ControlMode\":\"Automatic\"}"));
        excerpt("SupplyTemperatureControlCelsius").put("DataSourceUri", control);

        WriteResult result = writer(true).write(SUPPLY, 30);
        assertEquals(control, result.patchedUri());
        assertEquals(1, cdu.server.count("PATCH", control));
        assertEquals(0, cdu.server.count("PATCH", TestCdu.SECONDARY));
        assertEquals(30.0, cdu.server.lastPatch(control).get("SetPoint").asDouble());
        // This stub does not reflect a Control write into the connector
        // excerpt — and a real stack might lag too. The result must say the
        // device still shows 32, not claim the 30 it sent.
        assertEquals(Outcome.ACCEPTED_UNVERIFIED, result.outcome());
        assertEquals(Double.valueOf(32.0), result.deviceValue());
    }

    @Test
    void disabledLoopRefusesByName() {
        WriteResult result = writer(true).write("CDU_1/Secondary/Setpoints/Flow", 1200);
        assertEquals(Refusal.CONTROL_DISABLED, result.refusal());
        assertTrue(result.detail().contains("never enables a loop"), result.detail());
        assertEquals(0, cdu.server.count("PATCH", TestCdu.SECONDARY));
    }

    @Test
    void outOfRangeRefusesRatherThanClamps() {
        WriteResult high = writer(true).write(SUPPLY, 45);
        assertEquals(Refusal.OUT_OF_RANGE, high.refusal());
        assertTrue(high.detail().contains("[20.0, 40.0]"), high.detail());
        assertEquals(Refusal.OUT_OF_RANGE, writer(true).write(SUPPLY, 10).refusal());
        assertEquals(0, cdu.server.count("PATCH", TestCdu.SECONDARY),
                "nothing was sent, clamped or otherwise");
    }

    @Test
    void noPublishedRangeMeansNoInventedRange() {
        excerpt("SupplyTemperatureControlCelsius").remove("AllowableMin");
        excerpt("SupplyTemperatureControlCelsius").remove("AllowableMax");
        assertEquals(Outcome.ACCEPTED_VERIFIED, writer(true).write(SUPPLY, 45).outcome(),
                "the device is the guard when it publishes no range");
    }

    @Test
    void typedRefusals() {
        SetpointWriter writer = writer(true);
        assertEquals(Refusal.NOT_A_SETPOINT,
                writer.write("CDU_1/Secondary/Flow", 1).refusal());
        assertEquals(Refusal.UNKNOWN_TAG,
                writer.write(RawPath.of(TestCdu.SECONDARY, "/FlowLitersPerMinute/Reading"), 1)
                        .refusal(), "raw is read-only, always");
        assertEquals(Refusal.NON_FINITE_VALUE, writer.write(SUPPLY, Double.NaN).refusal());
        assertEquals(Refusal.NON_FINITE_VALUE,
                writer.write(SUPPLY, Double.POSITIVE_INFINITY).refusal());

        excerpt("SupplyTemperatureControlCelsius").put("ControlMode", "Telepathic");
        assertEquals(Refusal.UNKNOWN_CONTROL_MODE, writer.write(SUPPLY, 30).refusal());

        cdu.live(TestCdu.SECONDARY).remove("SupplyTemperatureControlCelsius");
        WriteResult absent = writer.write(SUPPLY, 30);
        assertEquals(Refusal.CONTROL_ABSENT, absent.refusal());
        assertNull(absent.patchedUri());
    }

    @Test
    void deviceErrorCarriesItsWords() {
        cdu.server.failWith(TestCdu.SECONDARY, 400);
        WriteResult result = writer(true).write(SUPPLY, 30);
        assertEquals(Refusal.DEVICE_REFUSED, result.refusal());
        assertTrue(result.detail().contains("400"), result.detail());
    }
}
