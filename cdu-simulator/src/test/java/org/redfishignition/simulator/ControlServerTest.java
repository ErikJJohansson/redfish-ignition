package org.redfishignition.simulator;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The live-gate fault controls: every fault triggered and restored over
 * HTTP, verified on the Redfish side, not just echoed in control state.
 */
class ControlServerTest {

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5)).build();

    private record Reply(int status, JsonNode body) {
    }

    private static Reply call(CduSimulator sim, String method, String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(sim.controlBaseUri() + path))
                .method(method, HttpRequest.BodyPublishers.noBody()).build();
        HttpResponse<String> raw = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        return new Reply(raw.statusCode(), SimClient.JSON.readTree(raw.body()));
    }

    private static CduSimulator withControl() throws Exception {
        return CduSimulator.start(SimClient.testConfig().enableControl(0).build());
    }

    @Test
    void offByDefaultAndNeverOnTheRedfishPort() throws Exception {
        try (CduSimulator sim = CduSimulator.start(SimClient.testConfig().build())) {
            assertFalse(sim.config().controlEnabled());
            assertThrows(IllegalStateException.class, sim::controlBaseUri);
        }
        try (CduSimulator sim = withControl()) {
            SimClient client = new SimClient(sim);
            client.login();
            assertEquals(404, client.get("/control/state").status(),
                    "controls live on their own port only");
            assertEquals(200, call(sim, "GET", "/control/state").status());
        }
    }

    @Test
    void leakAndBlindDetectorTriggerAndRestore() throws Exception {
        try (CduSimulator sim = withControl()) {
            SimClient client = new SimClient(sim);
            client.login();

            Reply leak = call(sim, "POST", "/control/leak/DripTray");
            assertEquals(200, leak.status());
            assertEquals("Critical", leak.body().get("detectors").get("DripTray").asText());
            assertEquals("Critical", client.get(Uris.LEAK_DETECTORS + "/DripTray").body()
                    .get("DetectorState").asText());
            assertEquals("Critical", client.get(Uris.UNIT).body()
                    .get("Status").get("HealthRollup").asText());
            call(sim, "DELETE", "/control/leak/DripTray");
            assertEquals("OK", client.get(Uris.LEAK_DETECTORS + "/DripTray").body()
                    .get("DetectorState").asText());

            call(sim, "POST", "/control/blind-detector/Overflow");
            JsonNode blind = client.get(Uris.LEAK_DETECTORS + "/Overflow").body();
            assertEquals("Absent", blind.get("DetectorState").asText(), "blind, never dry");
            assertEquals("Absent", blind.get("Status").get("State").asText());
            call(sim, "POST", "/control/blind-detector/Overflow?state=Unavailable");
            assertEquals("Unavailable", client.get(Uris.LEAK_DETECTORS + "/Overflow").body()
                    .get("DetectorState").asText());
            call(sim, "DELETE", "/control/blind-detector/Overflow");
            assertEquals("OK", client.get(Uris.LEAK_DETECTORS + "/Overflow").body()
                    .get("DetectorState").asText());
        }
    }

    @Test
    void secondaryOfflineAndPumpFailTriggerAndRestore() throws Exception {
        try (CduSimulator sim = withControl()) {
            SimClient client = new SimClient(sim);
            client.login();

            call(sim, "POST", "/control/secondary-offline");
            JsonNode secondary = client.get(Uris.SECONDARY).body();
            assertEquals("UnavailableOffline", secondary.get("Status").get("State").asText());
            assertTrue(secondary.get("FlowLitersPerMinute").get("Reading").isNull());
            assertTrue(client.get(Uris.PRIMARY).body()
                    .get("FlowLitersPerMinute").get("Reading").isNumber());
            call(sim, "DELETE", "/control/secondary-offline");
            assertTrue(client.get(Uris.SECONDARY).body()
                    .get("FlowLitersPerMinute").get("Reading").isNumber());

            Reply failed = call(sim, "POST", "/control/pump-fail/1");
            assertTrue(failed.body().get("pumps").get(0).get("failed").asBoolean());
            sim.advance(Duration.ofSeconds(4));
            assertTrue(client.get(Uris.SECONDARY).body()
                    .get("FlowLitersPerMinute").get("Reading").asDouble() < 500, "flow dip");
            assertEquals("UnavailableOffline", client.get(Uris.pump(1)).body()
                    .get("Status").get("State").asText());
            sim.advance(Duration.ofMinutes(2));
            assertEquals("Enabled", client.get(Uris.pump(2)).body()
                    .get("Status").get("State").asText(), "spare in service");
            call(sim, "DELETE", "/control/pump-fail/1");
            assertEquals("StandbySpare", client.get(Uris.pump(1)).body()
                    .get("Status").get("State").asText());
            assertEquals("OK", client.get(Uris.UNIT).body()
                    .get("Status").get("HealthRollup").asText());
        }
    }

    @Test
    void latencySlowsRedfishNeverTheControlsAndRestores() throws Exception {
        try (CduSimulator sim = withControl()) {
            SimClient client = new SimClient(sim);
            client.login();
            call(sim, "POST", "/control/latency?ms=300");

            long start = System.nanoTime();
            assertEquals(300, call(sim, "GET", "/control/state").body().get("latencyMs").asLong());
            assertTrue((System.nanoTime() - start) / 1_000_000 < 250,
                    "control answers fast under the fault it injected");
            start = System.nanoTime();
            client.get(Uris.UNIT);
            assertTrue((System.nanoTime() - start) / 1_000_000 >= 270, "Redfish is slow");

            call(sim, "DELETE", "/control/latency");
            start = System.nanoTime();
            client.get(Uris.UNIT);
            assertTrue((System.nanoTime() - start) / 1_000_000 < 250, "restored");
        }
    }

    @Test
    void sessionWipeKillsTokensAndFreshLoginWorks() throws Exception {
        try (CduSimulator sim = withControl()) {
            SimClient client = new SimClient(sim);
            client.login();
            assertEquals(200, client.get(Uris.UNIT).status());
            Reply wiped = call(sim, "POST", "/control/sessions/wipe");
            assertEquals(0, wiped.body().get("sessions").asInt());
            assertEquals(401, client.get(Uris.UNIT).status(), "session table gone");
            client.login();
            assertEquals(200, client.get(Uris.UNIT).status(), "one re-auth, no lockout");
        }
    }

    @Test
    void requestLogReadableResettableAndUnpollutedByControl() throws Exception {
        try (CduSimulator sim = withControl()) {
            SimClient client = new SimClient(sim);
            client.login();
            call(sim, "POST", "/control/requests/reset");
            client.get(Uris.SECONDARY);
            client.get(Uris.SECONDARY);
            call(sim, "GET", "/control/state");
            JsonNode log = call(sim, "GET", "/control/requests").body();
            assertEquals(2, log.get("total").asLong(), "control traffic not counted");
            assertEquals(2, log.get("byUri").get(Uris.SECONDARY).asLong());
            assertEquals(0, call(sim, "POST", "/control/requests/reset").body()
                    .get("total").asLong());
        }
    }

    @Test
    void resetRestoresEveryFaultAndKeepsTheSession() throws Exception {
        try (CduSimulator sim = withControl()) {
            SimClient client = new SimClient(sim);
            client.login();
            call(sim, "POST", "/control/leak/DripTray");
            call(sim, "POST", "/control/secondary-offline");
            call(sim, "POST", "/control/pump-fail/1");
            call(sim, "POST", "/control/latency?ms=200");
            sim.setSensorNull("SecondaryFlow", true);
            sim.setError(Uris.FILTER, 500);

            Reply reset = call(sim, "POST", "/control/reset");
            assertEquals("OK", reset.body().get("detectors").get("DripTray").asText());
            assertFalse(reset.body().get("secondaryOffline").asBoolean());
            assertFalse(reset.body().get("pumps").get(0).get("failed").asBoolean());
            assertEquals(0, reset.body().get("latencyMs").asLong());
            assertEquals(200, client.get(Uris.UNIT).status(), "session survived the reset");
            assertEquals("OK", client.get(Uris.UNIT).body()
                    .get("Status").get("HealthRollup").asText());
            assertTrue(client.get(Uris.SECONDARY).body()
                    .get("FlowLitersPerMinute").get("Reading").isNumber());
            assertEquals(200, client.get(Uris.FILTER).status());
        }
    }

    @Test
    void badControlRequestsRefuseByName() throws Exception {
        try (CduSimulator sim = withControl()) {
            assertEquals(400, call(sim, "POST", "/control/leak/NoSuchDetector").status());
            assertEquals(400, call(sim, "POST", "/control/leak/DripTray?state=Absent").status(),
                    "blind is its own route, not a leak state");
            assertEquals(400, call(sim, "POST", "/control/pump-fail/9").status());
            assertEquals(400, call(sim, "POST", "/control/latency").status());
            assertEquals(400, call(sim, "POST", "/control/latency?ms=-5").status());
            assertEquals(404, call(sim, "POST", "/control/nope").status());
            assertEquals(405, call(sim, "GET", "/control/reset").status());
            assertTrue(call(sim, "POST", "/control/leak/NoSuchDetector").body()
                    .get("error").asText().contains("NoSuchDetector"));
        }
    }
}
