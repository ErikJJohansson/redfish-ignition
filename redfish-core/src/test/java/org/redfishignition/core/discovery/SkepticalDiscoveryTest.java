package org.redfishignition.core.discovery;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.redfishignition.core.testutil.Fixtures;
import org.redfishignition.core.testutil.StubRedfishServer;
import org.redfishignition.core.testutil.TestClients;
import org.redfishignition.core.transport.RedfishClient;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SkepticalDiscoveryTest {

    private StubRedfishServer server;

    @AfterEach
    void stop() { if (server != null) server.close(); }

    @Test
    void rediscoverySeesAThermalLinkThatAppearedLater() throws Exception {
        Map<String, JsonNode> tree = new LinkedHashMap<>(Fixtures.syntheticCdu());
        JsonNode fullRoot = tree.get("/redfish/v1").deepCopy();
        ObjectNode bare = (ObjectNode) tree.get("/redfish/v1").deepCopy();
        bare.remove("ThermalEquipment");
        tree.put("/redfish/v1", bare);
        server = new StubRedfishServer(tree).start();
        try (RedfishClient client = TestClients.client(server)) {
            assertTrue(new ServiceDiscovery(client).discover().units().isEmpty());
            server.put("/redfish/v1", fullRoot); // controller finished booting
            DiscoveredService again = new ServiceDiscovery(client).discover();
            assertEquals(1, again.units().size(),
                    "a cached service root would make every empty-tree retry blind");
        }
    }

    @Test
    void discoveryStopsByNameAtTheResourceCap() throws Exception {
        server = new StubRedfishServer(Fixtures.syntheticCdu()).start();
        try (RedfishClient client = TestClients.client(server)) {
            DiscoveredService service = new ServiceDiscovery(client, 5).discover();
            assertTrue(service.warnings().stream().anyMatch(w -> w.contains("truncated")),
                    service.warnings().toString());
        }
    }
}
