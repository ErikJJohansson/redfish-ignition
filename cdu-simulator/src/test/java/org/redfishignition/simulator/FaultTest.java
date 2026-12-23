package org.redfishignition.simulator;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Fault injection over the wire, plus the request-counting hooks. */
class FaultTest {

    @Test
    void pumpFailureFailsOverAndRollsUpWarning() throws Exception {
        try (CduSimulator sim = CduSimulator.start(SimClient.testConfig().build())) {
            SimClient client = new SimClient(sim);
            client.login();
            sim.failPump(1);
            sim.advance(Duration.ofSeconds(4));
            assertTrue(client.get(Uris.SECONDARY).body()
                    .get("FlowLitersPerMinute").get("Reading").asDouble() < 500, "flow dip");
            JsonNode failed = client.get(Uris.pump(1)).body();
            assertEquals("UnavailableOffline", failed.get("Status").get("State").asText());
            assertEquals("Critical", failed.get("Status").get("Health").asText());
            assertTrue(failed.get("Status").has("Conditions"));

            sim.advance(Duration.ofMinutes(2));
            assertEquals(1472, client.get(Uris.SECONDARY).body()
                    .get("FlowLitersPerMinute").get("Reading").asDouble(), 60, "spare in service");
            assertEquals("Enabled", client.get(Uris.pump(2)).body()
                    .get("Status").get("State").asText());
            assertEquals("Warning", client.get(Uris.UNIT).body()
                    .get("Status").get("HealthRollup").asText(),
                    "running but down a pump is a Warning, not OK");

            sim.restorePump(1);
            assertEquals("StandbySpare", client.get(Uris.pump(1)).body()
                    .get("Status").get("State").asText(), "restored as spare, no duty steal");
            assertEquals("OK", client.get(Uris.UNIT).body()
                    .get("Status").get("HealthRollup").asText());
        }
    }

    @Test
    void leakGoesCriticalEverywhereItShould() throws Exception {
        try (CduSimulator sim = CduSimulator.start(SimClient.testConfig().build())) {
            SimClient client = new SimClient(sim);
            client.login();
            sim.triggerLeak("DripTray");

            JsonNode detector = client.get(Uris.LEAK_DETECTORS + "/DripTray").body();
            assertEquals("Critical", detector.get("DetectorState").asText());
            assertEquals("Critical", detector.get("Status").get("Health").asText());
            JsonNode leak = client.get(Uris.LEAK_DETECTION).body();
            assertEquals("Critical", leak.get("Status").get("Health").asText());
            assertEquals("Critical", leak.get("LeakDetectorGroups").get(0)
                    .get("Detectors").get(0).get("DetectorState").asText(),
                    "one-GET rollup sees it too");
            assertEquals("Critical", client.get(Uris.UNIT).body()
                    .get("Status").get("HealthRollup").asText());
            assertEquals("OK", client.get(Uris.LEAK_DETECTORS + "/Overflow").body()
                    .get("DetectorState").asText());

            sim.advance(Duration.ofHours(5));
            client.login(); // five simulated hours outlives any session
            assertTrue(client.get(Uris.RESERVOIR).body()
                    .get("FluidLevelPercent").get("Reading").asDouble() < 65,
                    "the coolant went somewhere");
            sim.clearLeak("DripTray");
            assertEquals("OK", client.get(Uris.LEAK_DETECTION).body()
                    .get("Status").get("Health").asText());
        }
    }

    @Test
    void blindDetectorIsNotDry() throws Exception {
        try (CduSimulator sim = CduSimulator.start(SimClient.testConfig().build())) {
            SimClient client = new SimClient(sim);
            client.login();
            sim.setDetectorState("Overflow", "Absent");
            JsonNode detector = client.get(Uris.LEAK_DETECTORS + "/Overflow").body();
            assertEquals("Absent", detector.get("DetectorState").asText());
            assertEquals("Absent", detector.get("Status").get("State").asText());
        }
    }

    @Test
    void nullAndAbsentSensorsNullTheirExcerpts() throws Exception {
        try (CduSimulator sim = CduSimulator.start(SimClient.testConfig().build())) {
            SimClient client = new SimClient(sim);
            client.login();
            sim.setSensorNull("SecondarySupplyTemp", true);
            sim.setSensorAbsent("SecondaryFlow", true);

            JsonNode secondary = client.get(Uris.SECONDARY).body();
            assertTrue(secondary.get("SupplyTemperatureCelsius").get("Reading").isNull());
            assertTrue(secondary.get("SupplyTemperatureCelsius").has("DataSourceUri"),
                    "excerpt shape survives the fault");
            assertTrue(secondary.get("FlowLitersPerMinute").get("Reading").isNull());
            assertTrue(secondary.get("HeatRemovedkW").get("Reading").isNumber(),
                    "other readings unaffected");

            JsonNode absent = client.get(Uris.sensor("SecondaryFlow")).body();
            assertEquals("Absent", absent.get("Status").get("State").asText());
            assertTrue(absent.get("Reading").isNull());
            assertEquals("Warning", client.get(Uris.UNIT).body()
                    .get("Status").get("HealthRollup").asText());

            sim.setSensorNull("SecondarySupplyTemp", false);
            sim.setSensorAbsent("SecondaryFlow", false);
            assertTrue(client.get(Uris.SECONDARY).body()
                    .get("SupplyTemperatureCelsius").get("Reading").isNumber());
        }
    }

    @Test
    void dirtyFilterAndOfflineConnector() throws Exception {
        try (CduSimulator sim = CduSimulator.start(SimClient.testConfig().build())) {
            SimClient client = new SimClient(sim);
            client.login();
            sim.setFilterDirty(true);
            JsonNode filter = client.get(Uris.FILTER).body();
            assertTrue(filter.get("DeltaLiquidPressurekPa").get("Reading").asDouble() > 80);
            assertEquals("Warning", filter.get("Status").get("Health").asText());
            sim.setFilterDirty(false);
            assertEquals("OK", client.get(Uris.FILTER).body().get("Status").get("Health").asText());

            sim.setSecondaryOffline(true);
            JsonNode secondary = client.get(Uris.SECONDARY).body();
            assertEquals("UnavailableOffline", secondary.get("Status").get("State").asText());
            assertTrue(secondary.get("FlowLitersPerMinute").get("Reading").isNull());
            assertTrue(secondary.get("HeatRemovedkW").get("Reading").isNull());
            assertEquals("Critical", client.get(Uris.UNIT).body()
                    .get("Status").get("HealthRollup").asText());
            assertTrue(client.get(Uris.PRIMARY).body()
                    .get("FlowLitersPerMinute").get("Reading").isNumber(),
                    "primary side still answers");
        }
    }

    @Test
    void injectedHttpFaults() throws Exception {
        try (CduSimulator sim = CduSimulator.start(SimClient.testConfig().build())) {
            SimClient client = new SimClient(sim);
            client.login();

            sim.setError(Uris.pump(1), 500);
            SimClient.Response error = client.get(Uris.pump(1));
            assertEquals(500, error.status());
            assertTrue(error.body().get("error").get("code").asText().startsWith("Base."));
            assertEquals(200, client.get(Uris.pump(2)).status(), "fault is per-URI");
            sim.clearError(Uris.pump(1));
            assertEquals(200, client.get(Uris.pump(1)).status());

            sim.failNext(Uris.SECONDARY, 2, 503);
            assertEquals(503, client.get(Uris.SECONDARY).status());
            assertEquals(503, client.get(Uris.SECONDARY).status());
            assertEquals(200, client.get(Uris.SECONDARY).status(), "transient fault exhausts");

            sim.setForce401(Uris.FILTER, true);
            assertEquals(401, client.get(Uris.FILTER).status());
            sim.setForce401(Uris.FILTER, false);

            sim.setRejectAllTokens(true);
            assertEquals(401, client.get(Uris.UNIT).status(), "controller rebooted, sessions gone");
            sim.setRejectAllTokens(false);
            client.login();
            assertEquals(200, client.get(Uris.UNIT).status());

            sim.expireAllSessions();
            assertEquals(401, client.get(Uris.UNIT).status());
        }
    }

    @Test
    void latencyIsRealAndPerUri() throws Exception {
        try (CduSimulator sim = CduSimulator.start(
                SimClient.testConfig().latency(Duration.ofMillis(200)).build())) {
            SimClient client = new SimClient(sim);
            long start = System.nanoTime();
            client.login();
            long loginMs = (System.nanoTime() - start) / 1_000_000;
            assertTrue(loginMs >= 180, "global latency applied: " + loginMs + "ms");

            sim.setLatency(Duration.ZERO);
            sim.setLatency(Uris.SENSORS, Duration.ofMillis(300));
            start = System.nanoTime();
            client.get(Uris.SENSORS);
            assertTrue((System.nanoTime() - start) / 1_000_000 >= 280, "per-URI latency");
            start = System.nanoTime();
            client.get(Uris.UNIT);
            assertTrue((System.nanoTime() - start) / 1_000_000 < 250, "other URIs fast again");
        }
    }

    @Test
    void requestCountingAndPeakConcurrency() throws Exception {
        try (CduSimulator sim = CduSimulator.start(SimClient.testConfig().build())) {
            SimClient client = new SimClient(sim);
            client.login();
            sim.requests().reset();

            client.get(Uris.SECONDARY);
            client.get(Uris.SECONDARY);
            client.get(Uris.PUMPS, "%24expand=.");
            assertEquals(2, sim.requests().count(Uris.SECONDARY));
            assertEquals(2, sim.requests().count("GET", Uris.SECONDARY));
            assertEquals(1, sim.requests().count(Uris.PUMPS), "query does not split the count");
            assertEquals(3, sim.requests().total());
            assertEquals(0, sim.requests().count(Uris.FILTER));

            // Hold responses open so overlap is a fact, not a race.
            sim.setLatency(Duration.ofMillis(250));
            ExecutorService pool = Executors.newFixedThreadPool(4);
            try {
                List<Callable<Integer>> calls = new ArrayList<>();
                for (int i = 0; i < 4; i++) {
                    calls.add(() -> client.get(Uris.UNIT).status());
                }
                for (Future<Integer> future : pool.invokeAll(calls)) {
                    assertEquals(200, future.get().intValue());
                }
            } finally {
                pool.shutdownNow();
            }
            assertTrue(sim.requests().peakConcurrency() >= 3,
                    "server saw the overlap: " + sim.requests().peakConcurrency());
            assertTrue(sim.requests().recent().stream()
                    .anyMatch(e -> e.uri().equals(Uris.UNIT) && e.status() == 200));
        }
    }
}
