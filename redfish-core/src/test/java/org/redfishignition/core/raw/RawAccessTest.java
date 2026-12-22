package org.redfishignition.core.raw;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redfishignition.core.testutil.Fixtures;
import org.redfishignition.core.testutil.StubRedfishServer;
import org.redfishignition.core.testutil.TestClients;
import org.redfishignition.core.transport.RedfishClient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RawAccessTest {

    private StubRedfishServer server;
    private RedfishClient client;
    private RawAccess raw;

    @BeforeEach
    void setUp() {
        server = new StubRedfishServer(Fixtures.syntheticCdu()).start();
        client = TestClients.client(server);
        raw = new RawAccess(client);
    }

    @AfterEach
    void tearDown() {
        client.close();
        server.close();
    }

    @Test
    void pointerExtraction() throws Exception {
        JsonNode flow = raw.getPointer(
                "/redfish/v1/ThermalEquipment/CDUs/1/SecondaryCoolantConnectors/1",
                "/FlowLitersPerMinute/Reading").orElseThrow();
        assertEquals(1472, flow.asInt());

        JsonNode whole = raw.get("/redfish/v1/Chassis/CDU1");
        assertEquals("CDU1", RawAccess.extract(whole, "/Id").orElseThrow().asText());
        assertTrue(RawAccess.extract(whole, "").isPresent());
        // Array index and ~1 escape for a key containing a slash would go
        // through Jackson's RFC 6901 implementation; Links is an object here.
        assertEquals("/redfish/v1/ThermalEquipment/CDUs/1",
                RawAccess.extract(whole, "/Links/CoolingUnits/0/@odata.id").orElseThrow().asText());
    }

    @Test
    void missingPointerIsEmptyNotZero() throws Exception {
        assertTrue(raw.getPointer("/redfish/v1/Chassis/CDU1", "/Oem/Vendor/Nope").isEmpty());
        assertThrows(IllegalArgumentException.class,
                () -> RawAccess.extract(raw.get("/redfish/v1/Chassis/CDU1"), "Id"));
    }

    @Test
    void pathsOutsideServiceRootRefused() {
        assertThrows(IllegalArgumentException.class, () -> raw.validatePath("/etc/passwd"));
        assertThrows(IllegalArgumentException.class, () -> raw.validatePath("/redfish/other"));
        assertThrows(IllegalArgumentException.class,
                () -> raw.validatePath("/redfish/v1/Chassis/CDU1?$expand=."));
        assertThrows(IllegalArgumentException.class,
                () -> raw.validatePath("/redfish/v1/../v1/Chassis"));
        assertEquals("/redfish/v1/Chassis/CDU1", raw.validatePath("/redfish/v1/Chassis/CDU1"));
        assertEquals("/redfish/v1", raw.validatePath("/redfish/v1"));
    }
}
