package org.redfishignition.core.model;

import org.junit.jupiter.api.Test;
import org.redfishignition.core.discovery.DiscoveredPower;
import org.redfishignition.core.discovery.PowerDiscovery;
import org.redfishignition.core.poll.PollConfig;
import org.redfishignition.core.poll.PollEngine;
import org.redfishignition.core.testutil.MutableClock;
import org.redfishignition.core.transport.ClientConfig;
import org.redfishignition.core.transport.Credentials;
import org.redfishignition.core.transport.RedfishClient;
import org.redfishignition.simulator.PowerSimulator;
import org.redfishignition.simulator.PowerSimulatorConfig;
import org.redfishignition.simulator.SimulatorConfig;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The power model against the dynamic simulator — a separate implementation
 * that shares no model code (D-04). The core fixture tests prove shapes the
 * simulator does not publish (sensor-per-reading with no inline excerpt);
 * these prove the shapes it does, with the physics moving underneath:
 * a breaker trips, a source dies, sessions are wiped, and the request
 * counts are read at the simulator, not inferred from the client.
 */
class PowerSimulatorIntegrationTest {

    private static final String PDU_URI = "/redfish/v1/PowerEquipment/RackPDUs/1";

    private record Harness(PowerSimulator sim, RedfishClient client, MutableClock clock,
                           DiscoveredPower service, BrowseTree tree, PollEngine engine,
                           Map<String, TagValue> latest) implements AutoCloseable {
        @Override
        public void close() {
            engine.close();
            client.close();
            sim.close();
        }

        TagPoller.Handle subscribe(Map<String, Duration> interests) {
            return TagPoller.subscribe(engine, tree, interests,
                    values -> values.forEach(v -> latest.put(v.path(), v)));
        }

        void scan() {
            engine.tick().join();
        }

        void rescan() {
            clock.advance(Duration.ofSeconds(5));
            engine.tick().join();
        }
    }

    private static Harness start(PowerSimulatorConfig config) throws Exception {
        PowerSimulator sim = PowerSimulator.start(config);
        MutableClock clock = MutableClock.startingNow();
        RedfishClient client = new RedfishClient(ClientConfig.builder(sim.baseUri())
                .deviceKey("sim-power")
                .credentials(Credentials.of(SimulatorConfig.DEFAULT_USERNAME,
                        SimulatorConfig.DEFAULT_PASSWORD))
                .allowPlainHttp(true)
                .connectTimeout(Duration.ofSeconds(2))
                .requestTimeout(Duration.ofSeconds(5))
                .build(), clock);
        DiscoveredPower service = new PowerDiscovery(client).discover();
        BrowseTree tree = PowerModelBuilder.build(service, ModelConfig.defaults());
        PollEngine engine = new PollEngine(client, Runnable::run, service.protocolFeatures(),
                PollConfig.builder().jitterSupplier(() -> 0.0).build(), clock);
        sim.requests().reset();
        return new Harness(sim, client, clock, service, tree, engine, new ConcurrentHashMap<>());
    }

    @Test
    void pduDiscoversCoalescesAndIdlesAtZero() throws Exception {
        try (Harness h = start(PowerSimulatorConfig.builder().build())) {
            assertEquals(DiscoveredPower.Outcome.POWER_EQUIPMENT, h.service().outcome());
            assertEquals(1, h.service().units().size());
            assertEquals(36, h.service().units().get(0).outlets().size());
            assertEquals(6, h.service().units().get(0).branches().size());
            assertTrue(h.tree().tags().stream().noneMatch(TagNode::writable),
                    "metering first: no writable power tag exists");
            assertTrue(h.tree().setpoints().isEmpty());

            // Idle is zero requests, counted at the simulator.
            h.scan();
            assertEquals(0, h.sim().requests().total(), "no subscriptions, no polling");

            Map<String, Duration> all = new LinkedHashMap<>();
            h.tree().tags().forEach(t -> all.put(t.path(), Duration.ofSeconds(5)));
            try (TagPoller.Handle handle = h.subscribe(all)) {
                h.scan();
                long gets = h.sim().requests().total();
                System.out.println("POWER SIM PDU tags=" + h.tree().tags().size()
                        + " resources=" + handle.resourceCount()
                        + " collections=" + handle.collectionCount()
                        + " gets=" + gets + " expand=" + h.engine().expandState()
                        + " byUri=" + h.sim().requests().countsByUri());
                assertEquals(1, h.sim().requests().count("GET", PDU_URI + "/Outlets"),
                        "36 fully subscribed outlets, one expanded GET");
                for (int o = 1; o <= 36; o++) {
                    assertEquals(0, h.sim().requests().count("GET", PDU_URI + "/Outlets/" + o),
                            "outlet " + o + " must not be fetched beside its collection");
                }
                // Exact, so a model or engine change that costs requests is
                // a reviewed diff: 956 tags over 51 resources, 8 GETs a scan
                // (913 before ElectricalContext curated on every circuit and outlet, D-26)
                // with $expand verified (root, unit, metrics, mains, and one
                // expanded GET each for branches, outlets, groups, sensors).
                assertEquals(956, h.tree().tags().size());
                assertEquals(51, handle.resourceCount());
                assertEquals(8, gets, "956 tags, 8 GETs, counted at the simulator");
                TagValue amps = h.latest().get("PDU_1/Outlets/Outlet_1/Current");
                assertTrue(amps.quality().isGood(), amps.toString());
                assertTrue(amps.asDouble() > 0, "a loaded outlet: " + amps);
                assertTrue(h.latest().get("PDU_1/Mains/AC1/Phases/Current/Line1")
                        .quality().isGood());
                assertEquals("Normal",
                        h.latest().get("PDU_1/Branches/CB1/BreakerState").asString());
            }
        }
    }

    @Test
    void breakerTripIsUncertainWithValueAndSessionWipeReauthenticates() throws Exception {
        try (Harness h = start(PowerSimulatorConfig.builder().build())) {
            Map<String, Duration> interests = Map.of(
                    "PDU_1/Branches/CB2/Current", Duration.ofSeconds(5),
                    "PDU_1/Branches/CB2/BreakerState", Duration.ofSeconds(5),
                    "PDU_1/Outlets/Outlet_1/Current", Duration.ofSeconds(5));
            try (TagPoller.Handle ignored = h.subscribe(interests)) {
                h.scan();
                assertTrue(h.latest().get("PDU_1/Branches/CB2/Current").quality().isGood());
                assertTrue(h.latest().get("PDU_1/Branches/CB2/Current").asDouble() > 0);

                h.sim().tripBreaker("CB2");
                h.rescan();
                TagValue state = h.latest().get("PDU_1/Branches/CB2/BreakerState");
                assertEquals("Tripped", state.asString());
                assertTrue(state.quality().isGood(), "the state alarms; it is good data");
                TagValue amps = h.latest().get("PDU_1/Branches/CB2/Current");
                assertEquals(Quality.Level.UNCERTAIN, amps.quality().level());
                assertEquals(Quality.Reason.BREAKER_TRIPPED, amps.quality().reason());
                assertEquals(0.0, amps.asDouble(), "0 A is the truth, kept");

                // Controller rebooted under us: every session gone. One
                // re-authentication, then good data again — no credential loop.
                h.sim().expireAllSessions();
                h.rescan();
                assertTrue(h.latest().get("PDU_1/Outlets/Outlet_1/Current").quality().isGood(),
                        "re-authenticated after session wipe: "
                                + h.latest().get("PDU_1/Outlets/Outlet_1/Current"));
            }
        }
    }

    @Test
    void atsTransferReadsThroughTheModel() throws Exception {
        try (Harness h = start(PowerSimulatorConfig.builder()
                .kind(PowerSimulatorConfig.Kind.RACK_ATS).build())) {
            assertEquals(DiscoveredPower.Kind.TRANSFER_SWITCH,
                    h.service().units().get(0).kind());
            assertEquals(12, h.service().units().get(0).outlets().size());
            String base = "TransferSwitch_1";
            Map<String, Duration> interests = Map.of(
                    base + "/Transfer/ActiveMainsId", Duration.ofSeconds(5),
                    base + "/Mains/SourceA/Voltage", Duration.ofSeconds(5),
                    base + "/Mains/SourceB/Current", Duration.ofSeconds(5),
                    base + "/Metrics/Power", Duration.ofSeconds(5));
            try (TagPoller.Handle ignored = h.subscribe(interests)) {
                h.scan();
                assertEquals(391, h.tree().tags().size(),
                        "373 before ElectricalContext and MainsRedundancy health, D-26");
                assertEquals("SourceA",
                        h.latest().get(base + "/Transfer/ActiveMainsId").asString());
                assertTrue(h.latest().get(base + "/Metrics/Power").asDouble() > 1000);

                h.sim().setSourcePresent("SourceA", false);
                h.sim().advance(Duration.ofSeconds(1)); // past the 100 ms dead time
                h.rescan();
                assertEquals("SourceB",
                        h.latest().get(base + "/Transfer/ActiveMainsId").asString(),
                        "the transfer is visible as data, not inferred");
                assertEquals(0.0, h.latest().get(base + "/Mains/SourceA/Voltage").asDouble());
                assertTrue(h.latest().get(base + "/Mains/SourceB/Current").asDouble() > 0);
                assertTrue(h.latest().get(base + "/Metrics/Power").quality().isGood());
            }
        }
    }

    @Test
    void sensorTwinsAreNeverDoublePolledAndPerPhaseMainsDiscover() throws Exception {
        // DMTF-mockup shape: every electrical reading also exists as a
        // Sensor resource, excerpts carrying DataSourceUri beside an inline
        // Reading. The excerpt is the source; the twins cost nothing.
        try (Harness h = start(PowerSimulatorConfig.builder()
                .sensorResources(true).build())) {
            Map<String, Duration> all = new LinkedHashMap<>();
            h.tree().tags().forEach(t -> all.put(t.path(), Duration.ofSeconds(5)));
            try (TagPoller.Handle handle = h.subscribe(all)) {
                h.scan();
                long electricalSensorGets = h.sim().requests().countsByUri().entrySet().stream()
                        .filter(e -> e.getKey().contains("/Sensors/")
                                && !e.getKey().contains("Inlet") && !e.getKey().contains("DewPoint"))
                        .mapToLong(Map.Entry::getValue).sum();
                System.out.println("POWER SIM SENSOR-TWINS tags=" + h.tree().tags().size()
                        + " gets=" + h.sim().requests().total()
                        + " electricalSensorGets=" + electricalSensorGets
                        + " byUri=" + h.sim().requests().countsByUri());
                assertEquals(0, electricalSensorGets,
                        "inline excerpts never poll their Sensor twins");
                assertTrue(h.latest().get("PDU_1/Outlets/Outlet_1/Current").quality().isGood());
            }
        }
        // The other mains shape real firmware publishes: a circuit per phase.
        try (Harness h = start(PowerSimulatorConfig.builder()
                .mainsLayout(PowerSimulatorConfig.MainsLayout.PER_PHASE).build())) {
            System.out.println("POWER SIM PER-PHASE mains=" + h.service().units().get(0).mains().size()
                    + " tags=" + h.tree().tags().size() + " paths="
                    + h.tree().paths().stream().filter(p -> p.contains("/Mains/")).limit(12).toList());
            assertTrue(h.service().units().get(0).mains().size() >= 3,
                    "per-phase circuits discovered as published");
            assertTrue(h.tree().paths().stream()
                    .anyMatch(p -> p.startsWith("PDU_1/Mains/") && p.endsWith("/Current")));
        }
    }

    @Test
    void rawOnDemandAndSwitchingRefusalSendNothing() throws Exception {
        try (Harness h = start(PowerSimulatorConfig.builder().build())) {
            String raw = RawPath.of(PDU_URI + "/Outlets/1", "/OutletType");
            OnDemandReader reader = new OnDemandReader(h.client(), Runnable::run,
                    Duration.ofSeconds(1), h.clock());
            List<TagValue> values = reader.read(h.tree(),
                    List.of("PDU_1/Outlets/Outlet_1/Current", raw));
            assertEquals(2, values.size());
            assertTrue(values.get(0).quality().isGood());
            assertEquals("IEC_60320_C13", values.get(1).asString());
            assertEquals(1, h.sim().requests().count("GET", PDU_URI + "/Outlets/1"),
                    "curated and Raw/ on one resource, one GET");

            long before = h.sim().requests().total();
            PowerWrites.Result refused =
                    PowerWrites.refuseTagWrite("PDU_1/Outlets/Outlet_1/PowerState");
            assertTrue(refused.refused());
            assertTrue(refused.detail().contains("deferred"), refused.detail());
            assertEquals(before, h.sim().requests().total(),
                    "a refused switching write puts nothing on the wire");
        }
    }
}
