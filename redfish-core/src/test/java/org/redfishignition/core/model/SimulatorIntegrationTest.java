package org.redfishignition.core.model;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redfishignition.core.discovery.DiscoveredService;
import org.redfishignition.core.discovery.ServiceDiscovery;
import org.redfishignition.core.poll.PollConfig;
import org.redfishignition.core.poll.PollEngine;
import org.redfishignition.core.testutil.MutableClock;
import org.redfishignition.core.transport.ClientConfig;
import org.redfishignition.core.transport.Credentials;
import org.redfishignition.core.transport.RedfishClient;
import org.redfishignition.simulator.CduSimulator;
import org.redfishignition.simulator.SimulatorConfig;
import org.redfishignition.simulator.Uris;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The model against the dynamic simulator — a separate implementation that
 * shares no model code (D-04), reached only as a test-scope dependency, so
 * the dependency arrow still points one way and the simulator never learns
 * what the client expects.
 */
class SimulatorIntegrationTest {

    private CduSimulator sim;
    private RedfishClient client;
    private MutableClock clock;
    private DiscoveredService service;
    private BrowseTree tree;
    private PollEngine engine;
    private Map<String, TagValue> latest;

    @BeforeEach
    void setUp() throws Exception {
        sim = CduSimulator.start(SimulatorConfig.builder().noisePercent(0).build());
        clock = MutableClock.startingNow();
        client = new RedfishClient(ClientConfig.builder(sim.baseUri())
                .deviceKey("sim-cdu")
                .credentials(Credentials.of(SimulatorConfig.DEFAULT_USERNAME,
                        SimulatorConfig.DEFAULT_PASSWORD))
                .allowPlainHttp(true)
                .connectTimeout(Duration.ofSeconds(2))
                .requestTimeout(Duration.ofSeconds(5))
                .build(), clock);
        service = new ServiceDiscovery(client).discover();
        tree = CduModelBuilder.build(service, ModelConfig.defaults().withWritesEnabled(true));
        engine = new PollEngine(client, Runnable::run, service.protocolFeatures(),
                PollConfig.builder().jitterSupplier(() -> 0.0).build(), clock);
        latest = new ConcurrentHashMap<>();
        sim.requests().reset();
    }

    @AfterEach
    void tearDown() {
        engine.close();
        client.close();
        sim.close();
    }

    @Test
    void discoversPollsCoalescedAndSurvivesFaults() {
        assertEquals(5, tree.setpoints().size(), "the simulator publishes all five controls");
        assertTrue(tree.tag("CDU_1/Secondary/Flow").isPresent(), tree.paths().toString());
        assertTrue(tree.tag("CDU_1/Secondary/Setpoints/SupplyTemperature")
                .orElseThrow().writable());
        assertEquals(false, tree.tag("CDU_1/Secondary/Setpoints/DeltaPressure")
                .orElseThrow().writable(), "Disabled loop");

        Map<String, Duration> interests = Map.of(
                "CDU_1/Secondary/Flow", Duration.ofSeconds(5),
                "CDU_1/Secondary/SupplyTemperature", Duration.ofSeconds(5),
                "CDU_1/Secondary/HeatRemoved", Duration.ofSeconds(5),
                "CDU_1/LeakDetection/DripTray/LeakDetected", Duration.ofSeconds(5),
                "CDU_1/LeakDetection/DripTray/DetectorState", Duration.ofSeconds(5));
        try (TagPoller.Handle handle = TagPoller.subscribe(engine, tree, interests,
                values -> values.forEach(v -> latest.put(v.path(), v)))) {
            engine.tick().join();
            assertEquals(1, sim.requests().count("GET", Uris.SECONDARY),
                    "three loop tags, one GET, counted at the simulator");
            double flow = latest.get("CDU_1/Secondary/Flow").asDouble();
            assertTrue(flow > 1400 && flow < 1550, "duty-point flow, got " + flow);
            assertEquals(Boolean.FALSE,
                    latest.get("CDU_1/LeakDetection/DripTray/LeakDetected").asBoolean());

            sim.triggerLeak("DripTray");
            clock.advance(Duration.ofSeconds(5));
            engine.tick().join();
            assertEquals(Boolean.TRUE,
                    latest.get("CDU_1/LeakDetection/DripTray/LeakDetected").asBoolean());
            assertEquals("Critical",
                    latest.get("CDU_1/LeakDetection/DripTray/DetectorState").asString());

            sim.setDetectorState("DripTray", "Unavailable");
            clock.advance(Duration.ofSeconds(5));
            engine.tick().join();
            TagValue blind = latest.get("CDU_1/LeakDetection/DripTray/LeakDetected");
            assertEquals(Quality.Reason.BLIND_DETECTOR, blind.quality().reason());
            assertNull(blind.value(), "blind is never dry");

            sim.setSecondaryOffline(true);
            clock.advance(Duration.ofSeconds(5));
            engine.tick().join();
            assertEquals(Quality.Level.BAD, latest.get("CDU_1/Secondary/Flow").quality().level(),
                    "offline connector, bad flow: " + latest.get("CDU_1/Secondary/Flow"));
        }
    }

    @Test
    void setpointWriteMovesTheSimulator() {
        SetpointWriter writer = new SetpointWriter(client, tree);
        SetpointWriter.WriteResult result =
                writer.write("CDU_1/Secondary/Setpoints/SupplyTemperature", 30);
        assertEquals(SetpointWriter.Outcome.ACCEPTED_VERIFIED, result.outcome(), result.detail());
        assertEquals(Uris.SECONDARY, result.patchedUri(),
                "no Control resources in the simulator: connector PATCH");
        assertEquals(Double.valueOf(30.0), result.deviceValue());

        assertEquals(SetpointWriter.Refusal.CONTROL_DISABLED,
                writer.write("CDU_1/Secondary/Setpoints/DeltaPressure", 200).refusal());
        assertEquals(SetpointWriter.Refusal.OUT_OF_RANGE,
                writer.write("CDU_1/Secondary/Setpoints/SupplyTemperature", 45).refusal());
    }
}
