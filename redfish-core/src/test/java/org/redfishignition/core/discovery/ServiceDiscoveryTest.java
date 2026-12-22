package org.redfishignition.core.discovery;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.redfishignition.core.discovery.DiscoveredService.DiscoveredUnit;
import org.redfishignition.core.discovery.DiscoveredService.EquipmentKind;
import org.redfishignition.core.discovery.DiscoveredService.Outcome;
import org.redfishignition.core.testutil.Fixtures;
import org.redfishignition.core.testutil.StubRedfishServer;
import org.redfishignition.core.testutil.TestClients;
import org.redfishignition.core.transport.RedfishClient;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServiceDiscoveryTest {

    private static final String CDU = "/redfish/v1/ThermalEquipment/CDUs/1";

    private StubRedfishServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.close();
        }
    }

    private DiscoveredService discover(Map<String, JsonNode> tree) throws Exception {
        server = new StubRedfishServer(tree).start();
        try (RedfishClient client = TestClients.client(server)) {
            return new ServiceDiscovery(client).discover();
        }
    }

    @Test
    void syntheticCduDiscoveredByLinks() throws Exception {
        DiscoveredService service = discover(Fixtures.syntheticCdu());

        assertEquals(Outcome.COOLING_EQUIPMENT, service.outcome());
        assertEquals("1.20.0", service.redfishVersion());
        assertTrue(service.protocolFeatures().expandNoLinks());
        assertEquals(4, service.protocolFeatures().expandMaxLevels());
        assertEquals("$expand=.", service.protocolFeatures().collectionExpandQuery());
        assertTrue(service.warnings().isEmpty(), service.warnings().toString());

        assertEquals(1, service.units().size());
        DiscoveredUnit unit = service.units().get(0);
        assertEquals(EquipmentKind.CDU, unit.kind());
        assertEquals(CDU, unit.unit().uri());
        assertEquals("CoolingUnit", unit.unit().schemaName());
        assertEquals("v1_6_0", unit.unit().schemaVersion());
        assertEquals(1, unit.primaryConnectors().size());
        assertEquals(1, unit.secondaryConnectors().size());
        assertEquals(2, unit.pumps().size());
        assertEquals(1, unit.filters().size());
        assertEquals(1, unit.reservoirs().size());
        assertTrue(unit.leakDetection().isPresent());
        assertTrue(unit.environmentMetrics().isPresent());
        // Groups and the chassis collection name the same two detectors;
        // the union deduplicates by URI.
        assertEquals(2, unit.leakDetectors().size());
        assertEquals(java.util.List.of("/redfish/v1/Chassis/CDU1"), unit.chassisUris());

        assertEquals(1, service.chassis().size());
        assertEquals(20, service.chassis().get(0).sensors().size());
        assertEquals(2, service.chassis().get(0).leakDetectors().size());
        assertTrue(service.chassis().get(0).environmentMetrics().isPresent());
        assertEquals(1, service.managers().size());
        assertTrue(service.coolingLoops().isEmpty());
    }

    @Test
    void pre2024LeakDetectorLayout() throws Exception {
        Map<String, JsonNode> tree = new LinkedHashMap<>(Fixtures.syntheticCdu());
        String oldCollection = CDU + "/LeakDetection/LeakDetectors";

        // Move the detectors under LeakDetection, drop the chassis link
        // and the groups array (fixtures/OLD-LAYOUT-NOTES.md).
        ArrayNode members = Fixtures.mapper().createArrayNode();
        for (String name : new String[]{"DripTray", "Overflow"}) {
            ObjectNode detector = (ObjectNode) tree.remove(
                    "/redfish/v1/Chassis/CDU1/LeakDetectors/" + name).deepCopy();
            detector.put("@odata.id", oldCollection + "/" + name);
            tree.put(oldCollection + "/" + name, detector);
            members.addObject().put("@odata.id", oldCollection + "/" + name);
        }
        tree.remove("/redfish/v1/Chassis/CDU1/LeakDetectors");
        ObjectNode collection = Fixtures.mapper().createObjectNode();
        collection.put("@odata.type", "#LeakDetectorCollection.LeakDetectorCollection");
        collection.set("Members", members);
        collection.put("Members@odata.count", 2);
        collection.put("@odata.id", oldCollection);
        tree.put(oldCollection, collection);

        ObjectNode chassis = (ObjectNode) tree.get("/redfish/v1/Chassis/CDU1").deepCopy();
        chassis.remove("LeakDetectors");
        tree.put("/redfish/v1/Chassis/CDU1", chassis);

        ObjectNode leak = (ObjectNode) tree.get(CDU + "/LeakDetection").deepCopy();
        leak.remove("LeakDetectorGroups");
        leak.putObject("LeakDetectors").put("@odata.id", oldCollection);
        tree.put(CDU + "/LeakDetection", leak);

        DiscoveredService service = discover(tree);
        assertEquals(1, service.units().size());
        assertEquals(2, service.units().get(0).leakDetectors().size());
        assertTrue(service.units().get(0).leakDetectors().stream()
                .allMatch(d -> d.uri().startsWith(oldCollection)));
        assertTrue(service.chassis().get(0).leakDetectors().isEmpty());
    }

    @Test
    void chassisOnlyServiceIsTypedNoCoolingEquipment() throws Exception {
        Map<String, JsonNode> tree = new LinkedHashMap<>(Fixtures.syntheticCdu());
        ObjectNode root = (ObjectNode) tree.get("/redfish/v1").deepCopy();
        root.remove("ThermalEquipment");
        tree.put("/redfish/v1", root);
        tree.keySet().removeIf(uri -> uri.contains("/ThermalEquipment"));

        DiscoveredService service = discover(tree);
        assertEquals(Outcome.NO_COOLING_EQUIPMENT, service.outcome());
        assertFalse(service.hasCoolingEquipment());
        assertTrue(service.outcomeDetail().contains("no ThermalEquipment"));
        assertTrue(service.units().isEmpty(), "no invented CDU");
        // What the service does publish is still reported.
        assertEquals(1, service.chassis().size());
        assertEquals(20, service.chassis().get(0).sensors().size());
        assertEquals(1, service.managers().size());
    }

    @Test
    void vanishedSensorIsAWarningNotAFailedDiscovery() throws Exception {
        Map<String, JsonNode> tree = new LinkedHashMap<>(Fixtures.syntheticCdu());
        tree.remove("/redfish/v1/Chassis/CDU1/Sensors/AmbientTemp");

        DiscoveredService service = discover(tree);
        assertEquals(Outcome.COOLING_EQUIPMENT, service.outcome());
        assertEquals(19, service.chassis().get(0).sensors().size());
        assertEquals(1, service.warnings().size());
        assertTrue(service.warnings().get(0).contains("AmbientTemp"));
    }

    @Test
    void collectionPagingFollowed() throws Exception {
        Map<String, JsonNode> tree = new LinkedHashMap<>();
        var mapper = Fixtures.mapper();
        ObjectNode root = mapper.createObjectNode();
        root.put("@odata.type", "#ServiceRoot.v1_22_0.ServiceRoot");
        root.put("RedfishVersion", "1.20.0");
        root.putObject("Chassis").put("@odata.id", "/redfish/v1/Chassis");
        root.put("@odata.id", "/redfish/v1");
        tree.put("/redfish/v1", root);

        ObjectNode page1 = mapper.createObjectNode();
        page1.putArray("Members").addObject().put("@odata.id", "/redfish/v1/Chassis/A");
        page1.put("Members@odata.count", 2);
        page1.put("Members@odata.nextLink", "/redfish/v1/Chassis?skip=1");
        tree.put("/redfish/v1/Chassis", page1);
        ObjectNode page2 = mapper.createObjectNode();
        page2.putArray("Members").addObject().put("@odata.id", "/redfish/v1/Chassis/B");
        page2.put("Members@odata.count", 2);
        tree.put("/redfish/v1/Chassis?skip=1", page2);
        for (String id : new String[]{"A", "B"}) {
            ObjectNode chassis = mapper.createObjectNode();
            chassis.put("@odata.type", "#Chassis.v1_29_0.Chassis");
            chassis.put("Id", id);
            chassis.put("@odata.id", "/redfish/v1/Chassis/" + id);
            tree.put("/redfish/v1/Chassis/" + id, chassis);
        }

        server = new StubRedfishServer(tree).start();
        server.requireAuth(false);
        try (RedfishClient client = new RedfishClient(TestClients.config(server)
                .authMode(org.redfishignition.core.transport.AuthMode.NONE).build())) {
            DiscoveredService service = new ServiceDiscovery(client).discover();
            assertEquals(2, service.chassis().size());
            assertEquals(Outcome.NO_COOLING_EQUIPMENT, service.outcome());
        }
    }
}
