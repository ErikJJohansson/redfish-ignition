package org.redfishignition.core.transport;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redfishignition.core.testutil.Fixtures;
import org.redfishignition.core.testutil.StubRedfishServer;
import org.redfishignition.core.testutil.TestClients;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Skeptical pass, Dec 2026: the stack on the other end is not assumed friendly. */
class SkepticalTransportTest {

    private static final String CDU = "/redfish/v1/ThermalEquipment/CDUs/1";
    private static final String SESSIONS = "/redfish/v1/SessionService/Sessions";
    private StubRedfishServer server;

    @BeforeEach
    void start() { server = new StubRedfishServer(Fixtures.syntheticCdu()).start(); }

    @AfterEach
    void stop() { server.close(); }

    @Test
    void authFailureIsLatchedNotLoopedPerResource() {
        ClientConfig config = TestClients.config(server)
                .credentials(Credentials.of(StubRedfishServer.USERNAME, "wrong-fake-password"))
                .build();
        try (RedfishClient client = new RedfishClient(config)) {
            for (int i = 0; i < 5; i++) {
                assertThrows(RedfishAuthException.class, () -> client.get(CDU));
            }
            assertEquals(1, server.count("POST", SESSIONS),
                    "five polled resources, one login attempt, no lockout loop");
        }
    }

    @Test
    void oversizedResponseRefusedRatherThanBuffered() throws Exception {
        ObjectNode big = Fixtures.mapper().createObjectNode();
        big.put("Padding", "x".repeat(4096));
        server.put(CDU, big);
        server.requireAuth(false);
        try (RedfishClient client = new RedfishClient(
                TestClients.config(server).authMode(AuthMode.NONE).maxResponseBytes(1024).build())) {
            RedfishException e = assertThrows(RedfishException.class, () -> client.get(CDU));
            assertTrue(e.getMessage().contains("exceeds"), e.getMessage());
        }
    }

    @Test
    void encodedTraversalAndControlsRefused() {
        try (RedfishClient client = TestClients.client(server)) {
            assertThrows(IllegalArgumentException.class,
                    () -> client.normalizePath("/redfish/v1/%2e%2e/AccountService"));
            assertThrows(IllegalArgumentException.class,
                    () -> client.normalizePath("/redfish/v1/a%2fb"));
            assertThrows(IllegalArgumentException.class,
                    () -> client.normalizePath("/redfish/v1/has space"));
            assertEquals(CDU, client.normalizePath(CDU));
        }
    }
}
