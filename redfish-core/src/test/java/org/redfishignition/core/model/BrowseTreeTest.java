package org.redfishignition.core.model;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.redfishignition.core.testutil.Fixtures;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BrowseTreeTest {

    @Test
    void fixtureTreeShapePathsAndUnits() throws Exception {
        try (TestCdu cdu = TestCdu.start()) {
            BrowseTree tree = cdu.tree();

            // 3 device diagnostics + 16 unit + 14 primary + 29 secondary
            // (4 published controls x setpoint/mode/min/max) + 14 pumps
            // + 6 filter + 6 reservoir + 16 leak + 4 environment.
            assertEquals(108, tree.tags().size(), tree.paths().toString());

            TagNode flow = tree.tag("CDU_1/Secondary/Flow").orElseThrow();
            assertEquals(ValueType.DOUBLE, flow.type());
            assertEquals("L/min", flow.units());
            assertFalse(flow.writable());
            assertEquals(TestCdu.SECONDARY, flow.sourceUri());
            assertEquals("FlowLitersPerMinute.Reading", flow.extraction().describe());
            assertEquals(TagNode.RateClass.TELEMETRY, flow.rateClass());

            assertEquals("°C", tree.tag("CDU_1/Secondary/SupplyTemperature").orElseThrow().units());
            assertEquals("K", tree.tag("CDU_1/Secondary/DeltaTemperature").orElseThrow().units());
            assertEquals("kPa", tree.tag("CDU_1/Secondary/DeltaPressure").orElseThrow().units());
            assertEquals("kW", tree.tag("CDU_1/Secondary/HeatRemoved").orElseThrow().units());
            assertEquals("%", tree.tag("CDU_1/Primary/ValvePosition").orElseThrow().units());
            assertEquals("rev/min",
                    tree.tag("CDU_1/Pumps/Pump_1/SpeedRPM").orElseThrow().units());
            assertEquals(ValueType.LONG,
                    tree.tag("CDU_1/Info/CoolingCapacityWatts").orElseThrow().type());
            assertEquals(TagNode.RateClass.SLOW,
                    tree.tag("CDU_1/Info/SerialNumber").orElseThrow().rateClass());
            assertEquals(ValueType.BOOLEAN,
                    tree.tag("CDU_1/LeakDetection/DripTray/LeakDetected").orElseThrow().type());

            // The fixture, whole: every folder an operator expects, by name.
            List<String> paths = tree.paths();
            for (String expected : List.of(
                    "Diagnostics/RedfishVersion",
                    "CDU_1/Status/HealthRollup",
                    "CDU_1/Info/CoolantAdditivePercent",
                    "CDU_1/Primary/Flow",
                    "CDU_1/Secondary/Setpoints/SupplyTemperature",
                    "CDU_1/Secondary/Setpoints/SupplyTemperatureMode",
                    "CDU_1/Secondary/Setpoints/DeltaPressureMax",
                    "CDU_1/Pumps/Pump_2/Status/State",
                    "CDU_1/Filters/Filter_1/DeltaPressure",
                    "CDU_1/Reservoirs/Reservoir_1/LevelPercent",
                    "CDU_1/LeakDetection/Overflow/DetectorState",
                    "CDU_1/Environment/Humidity",
                    "CDU_1/Environment/Power",
                    "CDU_1/Diagnostics/ResourceUri")) {
                assertTrue(paths.contains(expected), "missing " + expected);
            }

            // Not published, not browsed, not invented: no pH, no return-temp
            // control (the fixture publishes four of the five), no dew point.
            assertTrue(tree.tag("CDU_1/Secondary/PH").isEmpty());
            assertTrue(tree.tag("CDU_1/Secondary/Setpoints/ReturnTemperature").isEmpty());
            assertTrue(tree.tag("CDU_1/Environment/DewPoint").isEmpty());
            assertEquals(4, tree.setpoints().size());

            // Read-only default: setpoints exist as tags, none is writable.
            assertTrue(tree.tags().stream().noneMatch(TagNode::writable));

            // Sensors is an explained placeholder, not a crawl and not silence.
            BrowseTree.Folder sensors = tree.folders().stream()
                    .filter(f -> f.path().equals("CDU_1/Sensors")).findFirst().orElseThrow();
            assertTrue(sensors.placeholder());
            assertTrue(sensors.description().contains("20 chassis sensor(s)"),
                    sensors.description());
            assertTrue(tree.directTags("CDU_1/Sensors").isEmpty());
            assertTrue(tree.directFolders("CDU_1").stream()
                    .map(BrowseTree.Folder::name).toList()
                    .containsAll(List.of("Primary", "Secondary", "Pumps", "Filters",
                            "Reservoirs", "LeakDetection", "Environment", "Info",
                            "Diagnostics", "Status", "Sensors")));
        }
    }

    @Test
    void writesEnabledMarksOnlyLiveLoopsWritable() throws Exception {
        try (TestCdu cdu = TestCdu.start()) {
            BrowseTree tree = cdu.tree(ModelConfig.defaults().withWritesEnabled(true));
            // Fixture: supply-temp and delta-P Automatic, flow and delta-T Disabled.
            assertTrue(tree.tag("CDU_1/Secondary/Setpoints/SupplyTemperature")
                    .orElseThrow().writable());
            assertTrue(tree.tag("CDU_1/Secondary/Setpoints/DeltaPressure")
                    .orElseThrow().writable());
            assertFalse(tree.tag("CDU_1/Secondary/Setpoints/Flow").orElseThrow().writable());
            assertFalse(tree.tag("CDU_1/Secondary/Setpoints/DeltaTemperature")
                    .orElseThrow().writable());
            assertEquals(2, tree.tags().stream().filter(TagNode::writable).count());
        }
    }

    @Test
    void absentIsNotBrowsedNullIs() throws Exception {
        try (TestCdu cdu = TestCdu.start(fixture -> {
            ObjectNode secondary = TestCdu.object(fixture, TestCdu.SECONDARY);
            secondary.remove("DeltaTemperatureCelsius"); // no delta tag, no recomputation
            secondary.putNull("HeatRemovedkW");          // published null: browsed, bad quality
        })) {
            BrowseTree tree = cdu.tree();
            assertTrue(tree.tag("CDU_1/Secondary/DeltaTemperature").isEmpty(),
                    "D-05: the driver does not invent a delta from supply and return");
            assertTrue(tree.tag("CDU_1/Secondary/HeatRemoved").isPresent());
        }
    }

    @Test
    void multipleConnectorsGetIdSegmentsAndCollisionsSuffix() throws Exception {
        try (TestCdu cdu = TestCdu.start(fixture -> {
            ObjectNode second = TestCdu.object(fixture, TestCdu.SECONDARY).deepCopy();
            second.put("Id", "2");
            second.put("@odata.id", TestCdu.SECONDARY.substring(0,
                    TestCdu.SECONDARY.length() - 1) + "2");
            fixture.put(TestCdu.CDU + "/SecondaryCoolantConnectors/2", second);
            ArrayNode members = (ArrayNode) TestCdu.object(fixture,
                    TestCdu.CDU + "/SecondaryCoolantConnectors").get("Members");
            members.addObject().put("@odata.id", TestCdu.CDU + "/SecondaryCoolantConnectors/2");
            // Two pump Ids that sanitize to the same segment.
            TestCdu.object(fixture, TestCdu.PUMPS + "/1").put("Id", "A-1");
            TestCdu.object(fixture, TestCdu.PUMPS + "/2").put("Id", "A 1");
        })) {
            BrowseTree tree = cdu.tree();
            assertTrue(tree.tag("CDU_1/Secondary_1/Flow").isPresent(), tree.paths().toString());
            assertTrue(tree.tag("CDU_1/Secondary_2/Flow").isPresent());
            assertTrue(tree.tag("CDU_1/Secondary/Flow").isEmpty(),
                    "the clean name is only for a sole connector (D-07)");
            assertTrue(tree.tag("CDU_1/Primary/Flow").isPresent(), "primary is still sole");
            assertTrue(tree.tag("CDU_1/Pumps/A_1/SpeedPercent").isPresent());
            assertTrue(tree.tag("CDU_1/Pumps/A_1_2/SpeedPercent").isPresent(),
                    "case-insensitive collision gets a deterministic suffix");
        }
    }

    @Test
    void sanitizeAndSegmentRules() {
        assertEquals("row_a_cdu_1", CduModelBuilder.sanitize("row-a cdu/1"));
        assertEquals("", CduModelBuilder.sanitize("///"));
        assertEquals("", CduModelBuilder.sanitize(null));
        assertEquals("Pump_1", CduModelBuilder.segment("Pump", "1", 1));
        assertEquals("DripTray", CduModelBuilder.segment("Detector", "DripTray", 1));
        assertEquals("CDU_3", CduModelBuilder.segment("CDU", null, 3));
        assertEquals("CDU1", CduModelBuilder.segment("CDU", "CDU1", 1));
    }

    @Test
    void noCoolingEquipmentInventsNothing() throws Exception {
        try (TestCdu cdu = TestCdu.start(fixture ->
                TestCdu.object(fixture, "/redfish/v1").remove("ThermalEquipment"))) {
            BrowseTree tree = cdu.tree();
            assertEquals(List.of("Diagnostics/RedfishVersion", "Diagnostics/DiscoveryOutcome",
                    "Diagnostics/ServiceRootUri"), tree.paths());
            assertTrue(tree.setpoints().isEmpty());
        }
    }

    @Test
    void collectionsRegisteredOnlyForGroups() throws Exception {
        try (TestCdu cdu = TestCdu.start()) {
            BrowseTree tree = cdu.tree();
            assertEquals(List.of(TestCdu.PUMPS + "/1", TestCdu.PUMPS + "/2"),
                    tree.collections().get(TestCdu.PUMPS));
            assertTrue(tree.collections().containsKey("/redfish/v1/Chassis/CDU1/LeakDetectors"));
            assertFalse(tree.collections().containsKey(TestCdu.CDU + "/Filters"),
                    "one filter is not a collection worth expanding");
        }
    }

    @Test
    void fixtureIsTheCommittedOne() {
        // Guard against a test quietly depending on a mutated committed tree.
        assertEquals(1472, Fixtures.syntheticCdu().get(TestCdu.SECONDARY)
                .get("FlowLitersPerMinute").get("Reading").asInt());
    }
}
