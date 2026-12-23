package org.redfishignition.core.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redfishignition.core.testutil.Fixtures;
import org.redfishignition.core.testutil.StubRedfishServer;
import org.redfishignition.core.testutil.TestClients;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RedfishClientTest {

    private static final String CDU = "/redfish/v1/ThermalEquipment/CDUs/1";
    private static final String SESSIONS = "/redfish/v1/SessionService/Sessions";

    private StubRedfishServer server;

    @BeforeEach
    void startServer() {
        server = new StubRedfishServer(Fixtures.syntheticCdu()).start();
    }

    @AfterEach
    void stopServer() {
        server.close();
    }

    @Test
    void sessionLifecycleOneSessionReusedAndDeletedOnClose() throws Exception {
        try (RedfishClient client = TestClients.client(server)) {
            JsonNode unit = client.get(CDU);
            assertEquals("CDU", unit.get("EquipmentType").asText());
            client.get(CDU + "/Pumps/1");
            client.get(CDU + "/Pumps/2");

            assertEquals(1, server.count("POST", SESSIONS), "one session, reused");
            assertEquals("X-Auth-Token", server.lastAuthHeaderName());
            assertTrue(client.sessionActive());
            assertTrue(client.sessionAge().isPresent());
            assertTrue(client.authState().startsWith("session"));
        }
        assertEquals(1, server.count("DELETE", SESSIONS + "/1"), "session DELETEd on clean close");
    }

    @Test
    void expiredSessionReauthenticatesExactlyOnce() throws Exception {
        try (RedfishClient client = TestClients.client(server)) {
            client.get(CDU);
            server.expireAllSessions();
            JsonNode unit = client.get(CDU); // 401, one re-auth, retry
            assertNotNull(unit);
            assertEquals(2, server.count("POST", SESSIONS));
            client.get(CDU);
            assertEquals(2, server.count("POST", SESSIONS), "no further re-auth once healthy");
        }
    }

    @Test
    void concurrent401sOnOneDeadSessionReauthenticateExactlyOnce() throws Exception {
        // Live gate Dec 22: a session wipe under 2-way polling produced 2
        // logins / 2 live sessions, because each 401ing thread nulled the
        // session unconditionally. Re-auth is single-flight per dead session.
        try (RedfishClient client = TestClients.client(server)) {
            client.get(CDU);
            server.expireAllSessions();
            int threads = 8;
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<JsonNode>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit((Callable<JsonNode>) () -> {
                    go.await();
                    return client.get(CDU);
                }));
            }
            go.countDown();
            for (Future<JsonNode> f : futures) {
                assertNotNull(f.get());
            }
            pool.shutdown();
            assertEquals(2, server.count("POST", SESSIONS),
                    "one initial login + exactly one re-auth for all concurrent 401s");
        }
    }

    @Test
    void describeNeverSaysNull() {
        assertEquals("ConnectException: Connection refused",
                RedfishClient.describe(new java.io.IOException(null,
                        new java.net.ConnectException("Connection refused"))));
        assertEquals("IOException", RedfishClient.describe(new java.io.IOException()));
    }

    @Test
    void badCredentialsFailImmediatelyWithoutGuessingLoop() {
        ClientConfig config = TestClients.config(server)
                .credentials(Credentials.of(StubRedfishServer.USERNAME, "wrong-fake-password"))
                .build();
        try (RedfishClient client = new RedfishClient(config)) {
            assertThrows(RedfishAuthException.class, () -> client.get(CDU));
            assertEquals(1, server.count("POST", SESSIONS), "exactly one attempt");
        }
    }

    @Test
    void sessionDiscoveryFallsBackToSessionServiceLink() throws Exception {
        ObjectNode root = (ObjectNode) server.tree().get("/redfish/v1").deepCopy();
        root.remove("Links"); // no Links.Sessions; SessionService still published
        server.put("/redfish/v1", root);
        try (RedfishClient client = TestClients.client(server)) {
            assertNotNull(client.get(CDU));
            assertEquals(1, server.count("POST", SESSIONS));
            assertTrue(client.sessionActive());
        }
    }

    @Test
    void noSessionsCollectionFallsBackToBasic() throws Exception {
        ObjectNode root = (ObjectNode) server.tree().get("/redfish/v1").deepCopy();
        root.remove("Links");
        root.remove("SessionService");
        server.put("/redfish/v1", root);
        try (RedfishClient client = TestClients.client(server)) {
            assertNotNull(client.get(CDU));
            assertEquals(0, server.count("POST", SESSIONS));
            assertEquals("Authorization", server.lastAuthHeaderName());
            assertTrue(client.authState().contains("no sessions collection"));
        }
    }

    @Test
    void basicWhenExplicitlyConfigured() throws Exception {
        try (RedfishClient client = new RedfishClient(
                TestClients.config(server).authMode(AuthMode.BASIC).build())) {
            assertNotNull(client.get(CDU));
            assertEquals(0, server.count("POST", SESSIONS));
            assertEquals("Authorization", server.lastAuthHeaderName());
        }
    }

    @Test
    void redfishErrorBodyParsedIntoTypedException() {
        server.failWith(CDU, 500, """
                {"error": {"code": "Base.1.18.InternalError",
                           "message": "The request failed due to an internal service error.",
                           "@Message.ExtendedInfo": [
                             {"MessageId": "Vendor.1.0.ControllerBusy",
                              "Message": "Controller is applying a configuration change.",
                              "Severity": "Warning",
                              "Resolution": "Retry after the change completes."}]}}""");
        try (RedfishClient client = TestClients.client(server)) {
            RedfishHttpException e = assertThrows(RedfishHttpException.class, () -> client.get(CDU));
            assertEquals(500, e.status());
            assertEquals(ErrorClass.HTTP_5XX, e.errorClass());
            assertEquals("Base.1.18.InternalError", e.errorCode());
            assertEquals(1, e.extendedInfo().size());
            assertEquals("Vendor.1.0.ControllerBusy", e.extendedInfo().get(0).messageId());
            assertTrue(e.getMessage().contains("configuration change"));
        }
    }

    @Test
    void notFoundIsTypedAndCounted() {
        try (RedfishClient client = TestClients.client(server)) {
            RedfishHttpException e = assertThrows(RedfishHttpException.class,
                    () -> client.get("/redfish/v1/ThermalEquipment/CDUs/99"));
            assertTrue(e.isNotFound());
            assertEquals(ErrorClass.HTTP_4XX, e.errorClass());
            assertEquals(1, client.metrics().snapshot().errors(ErrorClass.HTTP_4XX));
        }
    }

    @Test
    void etagConditionalRequest() throws Exception {
        server.etag(CDU, "\"rev-7\"");
        try (RedfishClient client = TestClients.client(server)) {
            RedfishResponse first = client.getResponse(CDU, null);
            assertEquals("\"rev-7\"", first.etag());
            assertFalse(first.notModified());
            RedfishResponse second = client.getResponse(CDU, first.etag());
            assertTrue(second.notModified());
            assertEquals(304, second.status());
        }
    }

    @Test
    void concurrencyCapHeldAtTheServer() throws Exception {
        server.delay("*", 250);
        ExecutorService pool = Executors.newFixedThreadPool(6);
        try (RedfishClient client = new RedfishClient(
                TestClients.config(server).maxConcurrentRequests(2).build())) {
            client.get(CDU); // establish session before the burst
            server.resetCounts();
            CountDownLatch go = new CountDownLatch(1);
            List<Callable<JsonNode>> tasks = new ArrayList<>();
            String[] paths = {CDU, CDU + "/Pumps/1", CDU + "/Pumps/2", CDU + "/Filters/1",
                    CDU + "/Reservoirs/1", CDU + "/LeakDetection"};
            for (String path : paths) {
                tasks.add(() -> {
                    go.await();
                    return client.get(path);
                });
            }
            List<Future<JsonNode>> futures = new ArrayList<>();
            for (Callable<JsonNode> task : tasks) {
                futures.add(pool.submit(task));
            }
            go.countDown();
            for (Future<JsonNode> future : futures) {
                assertNotNull(future.get());
            }
            assertEquals(2, server.peakConcurrency(),
                    "cap of 2 held, and actually used (not serialized to 1)");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void metricsCountRequestsAndLatency() throws Exception {
        try (RedfishClient client = TestClients.client(server)) {
            client.get(CDU);
            client.get(CDU);
            RequestMetrics.Snapshot snapshot = client.metrics().snapshot();
            assertTrue(snapshot.requests() >= 3); // root + session POST + GETs
            assertEquals(snapshot.requests(), snapshot.successes());
            assertTrue(snapshot.p50LatencyMs() >= 0);
            assertTrue(snapshot.p95LatencyMs() >= snapshot.p50LatencyMs());
        }
    }

    @Test
    void plainHttpRefusedUnlessExplicitlyAllowed() {
        assertThrows(IllegalArgumentException.class, () ->
                ClientConfig.builder(URI.create("http://192.0.2.11"))
                        .credentials(Credentials.of("monitor", "fake"))
                        .build());
    }

    @Test
    void concurrencyOutsideOneToFourRefused() {
        assertThrows(IllegalArgumentException.class, () ->
                TestClients.config(server).maxConcurrentRequests(9).build());
    }

    @Test
    void crossOriginAndEscapingPathsRefused() {
        try (RedfishClient client = TestClients.client(server)) {
            assertThrows(IllegalArgumentException.class,
                    () -> client.normalizePath("https://192.0.2.99/redfish/v1"));
            assertThrows(IllegalArgumentException.class,
                    () -> client.normalizePath("/redfish/v1/../etc/passwd"));
            assertThrows(IllegalArgumentException.class,
                    () -> client.normalizePath("//192.0.2.99/redfish/v1"));
        }
    }

    @Test
    void requestTimeoutIsTyped() {
        server.delay(CDU, 1500);
        try (RedfishClient client = new RedfishClient(TestClients.config(server)
                .requestTimeout(Duration.ofMillis(300)).build())) {
            RedfishException e = assertThrows(RedfishException.class, () -> client.get(CDU));
            assertEquals(ErrorClass.TIMEOUT, e.errorClass());
        }
    }
}
