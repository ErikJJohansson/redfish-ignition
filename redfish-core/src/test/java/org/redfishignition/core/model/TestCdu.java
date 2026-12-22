package org.redfishignition.core.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.redfishignition.core.discovery.DiscoveredService;
import org.redfishignition.core.discovery.ServiceDiscovery;
import org.redfishignition.core.testutil.Fixtures;
import org.redfishignition.core.testutil.StubRedfishServer;
import org.redfishignition.core.testutil.TestClients;
import org.redfishignition.core.transport.RedfishClient;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The synthetic CDU fixture, discovered for real through the stub server, so
 * model tests build on the same snapshot shape production gets. Mutations
 * happen on the in-memory copy before discovery; the committed tree is
 * never edited.
 */
final class TestCdu implements AutoCloseable {

    static final String CDU = "/redfish/v1/ThermalEquipment/CDUs/1";
    static final String SECONDARY = CDU + "/SecondaryCoolantConnectors/1";
    static final String PRIMARY = CDU + "/PrimaryCoolantConnectors/1";
    static final String PUMPS = CDU + "/Pumps";
    static final String DRIP_TRAY = "/redfish/v1/Chassis/CDU1/LeakDetectors/DripTray";

    final StubRedfishServer server;
    final RedfishClient client;
    final DiscoveredService service;

    private TestCdu(StubRedfishServer server, RedfishClient client, DiscoveredService service) {
        this.server = server;
        this.client = client;
        this.service = service;
    }

    static TestCdu start() throws Exception {
        return start(tree -> { });
    }

    static TestCdu start(Consumer<Map<String, JsonNode>> mutate) throws Exception {
        Map<String, JsonNode> fixture = new LinkedHashMap<>(Fixtures.syntheticCdu());
        mutate.accept(fixture);
        StubRedfishServer server = new StubRedfishServer(fixture).start();
        RedfishClient client = TestClients.client(server);
        return new TestCdu(server, client, new ServiceDiscovery(client).discover());
    }

    BrowseTree tree() {
        return CduModelBuilder.build(service, ModelConfig.defaults());
    }

    BrowseTree tree(ModelConfig config) {
        return CduModelBuilder.build(service, config);
    }

    static ObjectNode object(Map<String, JsonNode> tree, String uri) {
        return (ObjectNode) tree.get(uri);
    }

    /** The live server copy, for faults applied after discovery. */
    ObjectNode live(String uri) {
        return (ObjectNode) server.tree().get(uri);
    }

    @Override
    public void close() {
        client.close();
        server.close();
    }
}
