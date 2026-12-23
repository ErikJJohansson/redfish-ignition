package org.redfishignition.core.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.redfishignition.core.discovery.DiscoveredPower;
import org.redfishignition.core.discovery.PowerDiscovery;
import org.redfishignition.core.poll.PollStatus;
import org.redfishignition.core.testutil.Fixtures;
import org.redfishignition.core.testutil.MutableClock;
import org.redfishignition.core.testutil.PowerFixture;
import org.redfishignition.core.testutil.PowerFixture.Shape;
import org.redfishignition.core.testutil.StubRedfishServer;
import org.redfishignition.core.testutil.TestClients;
import org.redfishignition.core.transport.RedfishClient;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The skeptical pass over rack power: hostile published text, the same
 * hardware published twice, absent equipment wearing Good, and the read
 * path that could queue the shared pool. Findings that need a design call
 * or hardware are filed in docs/KNOWN-ISSUES.md; these are the ones that
 * were simply bugs.
 */
class SkepticalPowerTest {

    private static final String PDU = "pdu_a7";

    private record Harness(StubRedfishServer server, RedfishClient client,
                           DiscoveredPower service, BrowseTree tree) implements AutoCloseable {
        @Override
        public void close() {
            server.close();
        }
    }

    private static Harness start(Map<String, JsonNode> fixture) throws Exception {
        StubRedfishServer server = new StubRedfishServer(new LinkedHashMap<>(fixture)).start();
        RedfishClient client = TestClients.client(server);
        DiscoveredPower service = new PowerDiscovery(client).discover();
        return new Harness(server, client, service,
                PowerModelBuilder.build(service, ModelConfig.defaults()));
    }

    private static TagValue extract(Harness h, String path, JsonNode body) {
        TagNode node = h.tree().tag(path).orElseThrow(() -> new AssertionError("no tag " + path));
        Instant now = Instant.now();
        return new ValueExtractor().extract(node, body, PollStatus.GOOD, now, now, null);
    }

    private static void addMember(Map<String, JsonNode> fixture, String collection, String uri) {
        ((ArrayNode) fixture.get(collection).get("Members"))
                .add(Fixtures.mapper().createObjectNode().put("@odata.id", uri));
    }

    @Test
    void hostileDataSourceUrisNeverBecomePollSources() throws Exception {
        // Each of these passed the first version's plausibility check and
        // then threw in the client's normalizePath or URI parsing at
        // subscription time, taking the whole poll plan with it.
        List<String> hostile = List.of(
                "/redfish/v1/./Sensors/1",
                "/redfish/v1/Sensors/a%5cb",
                "/redfish/v1/Sensors/a b",
                "/redfish/v1/Sensors/a|b",
                "/redfish/v1/Sensors/" + "x".repeat(3000));
        for (String uri : hostile) {
            Map<String, JsonNode> fixture = PowerFixture.tree(Shape.SENSOR);
            ObjectNode outlet = (ObjectNode) fixture.get(PowerFixture.PDU + "/Outlets/1");
            ((ObjectNode) outlet.get("CurrentAmps")).put("DataSourceUri", uri);
            try (Harness h = start(fixture)) {
                assertEquals(PowerFixture.PDU + "/Outlets/1",
                        h.tree().tag(PDU + "/Outlets/Outlet_1/Current").orElseThrow().sourceUri(),
                        "refused, fell back inline: " + uri.substring(0, Math.min(60, uri.length())));
            }
        }
        // The same encoded-separator check in the raw hatch threw a regex
        // error instead of its named refusal; both are fixed together.
        assertThrows(RawPath.RawPathException.class, () -> RawPath.parse(
                "Raw/%2Fredfish%2Fv1%2FSensors%2Fa%255cb#/Reading", "/redfish/v1"));
    }

    @Test
    void sameUnitAndCircuitPublishedTwiceAreMeteredOnce() throws Exception {
        Map<String, JsonNode> fixture = PowerFixture.tree(Shape.INLINE);
        addMember(fixture, PowerFixture.POWER + "/Transfer", PowerFixture.PDU);
        addMember(fixture, PowerFixture.PDU + "/Mains", PowerFixture.PDU + "/Branches/b1");
        try (Harness h = start(fixture)) {
            assertEquals(2, h.service().units().size(),
                    "the PDU in both collections is one unit, plus the ATS");
            var pdu = h.service().units().get(0);
            assertEquals(2, pdu.mains().size(), "first category wins for b1");
            assertEquals(5, pdu.branches().size(), "b1 is not also a branch");
            assertTrue(h.service().warnings().stream()
                            .anyMatch(w -> w.contains("kept once")),
                    h.service().warnings().toString());
        }
    }

    @Test
    void absentOutletDoesNotReadOnWithGoodQuality() throws Exception {
        try (Harness h = start(PowerFixture.tree(Shape.INLINE))) {
            ObjectNode outlet = ((ObjectNode) h.server().tree()
                    .get(PowerFixture.PDU + "/Outlets/1")).deepCopy();
            ((ObjectNode) outlet.get("Status")).put("State", "Absent");
            TagValue power = extract(h, PDU + "/Outlets/Outlet_1/PowerState", outlet);
            assertEquals(Quality.Reason.ABSENT, power.quality().reason());
            assertEquals(null, power.value(), "absent is not \"On\"");
            TagValue state = extract(h, PDU + "/Outlets/Outlet_1/Status/State", outlet);
            assertEquals("Absent", state.asString(), "Status itself stays readable");
            assertTrue(state.quality().isGood());

            // The states that must stay good data still do.
            ObjectNode tripped = (ObjectNode) h.server().tree()
                    .get(PowerFixture.PDU + "/Branches/b6");
            TagValue breaker = extract(h, PDU + "/Branches/b6/BreakerState", tripped);
            assertEquals("Tripped", breaker.asString());
            assertTrue(breaker.quality().isGood(), "the alarm tag reads Tripped, good");
        }
    }

    @Test
    void atsWithNoActiveSourceIsBadNotBlankGood() throws Exception {
        try (Harness h = start(PowerFixture.tree(Shape.INLINE))) {
            ObjectNode ats = ((ObjectNode) h.server().tree().get(PowerFixture.ATS)).deepCopy();
            ((ObjectNode) ats.get("TransferConfiguration")).putNull("ActiveMainsId");
            TagValue active = extract(h, "ats_2/Transfer/ActiveMainsId", ats);
            assertEquals(Quality.Reason.NO_VALUE, active.quality().reason());
            assertEquals(null, active.value());
        }
    }

    @Test
    void phaseExplosionAndKilobyteIdsAreBoundedByName() throws Exception {
        Map<String, JsonNode> fixture = PowerFixture.tree(Shape.INLINE);
        ObjectNode currents = (ObjectNode) fixture.get(PowerFixture.PDU + "/Mains/in1")
                .get("PolyPhaseCurrentAmps");
        for (int i = 0; i < 200; i++) {
            currents.putObject("Invented" + i).put("Reading", 1.0);
        }
        ((ObjectNode) fixture.get(PowerFixture.PDU + "/Outlets/1"))
                .put("Id", "x".repeat(5000));
        try (Harness h = start(fixture)) {
            long phaseTags = h.tree().paths().stream()
                    .filter(p -> p.contains("/Mains/in1/Phases/Current/")).count();
            assertEquals(24, phaseTags, "a schema object runs to about a dozen keys");
            assertTrue(h.tree().warnings().stream().anyMatch(w -> w.contains("phase keys")),
                    h.tree().warnings().toString());
            assertTrue(h.tree().paths().stream()
                            .allMatch(p -> p.length() < 200),
                    "no kilobyte tag segments");
        }
    }

    @Test
    void discoveryWarningsCannotBecomeMegabytes() throws Exception {
        Map<String, JsonNode> fixture = PowerFixture.tree(Shape.INLINE);
        for (int i = 0; i < 300; i++) {
            addMember(fixture, PowerFixture.PDU + "/Branches", "//elsewhere.invalid/" + i);
        }
        try (Harness h = start(fixture)) {
            assertTrue(h.service().warnings().size() <= 101,
                    "capped: " + h.service().warnings().size());
            assertTrue(h.service().warnings().stream()
                            .anyMatch(w -> w.contains("further discovery warning")),
                    "the drop is stated, not silent");
        }
    }

    @Test
    void wholePduOnDemandReadSubmitsOnlyTheDeviceCap() throws Exception {
        // The poll engine learned this in the multi-device soak; on-demand
        // had not. A sensor-per-reading PDU read whole is hundreds of
        // resources, and one submitted task per resource blocking on the
        // client semaphore is the shared pool, queued by one device.
        try (Harness h = start(PowerFixture.tree(Shape.SENSOR))) {
            AtomicInteger submissions = new AtomicInteger();
            Executor counting = r -> {
                submissions.incrementAndGet();
                r.run();
            };
            OnDemandReader reader = new OnDemandReader(h.client(), counting,
                    Duration.ofSeconds(1), MutableClock.startingNow());
            List<String> all = h.tree().paths();
            List<TagValue> values = reader.read(h.tree(), all);
            assertEquals(all.size(), values.size());
            assertTrue(submissions.get() <= h.client().config().maxConcurrentRequests(),
                    all.size() + " tags submitted " + submissions.get() + " workers");
            assertTrue(values.stream().anyMatch(v -> v.quality().isGood()));
        }
    }

    @Test
    void energyResetIsPublishedNotHidden() throws Exception {
        // Cumulative energy that goes backwards (metrics reset, firmware,
        // a swapped PDU) is the device's statement. The driver synthesizes
        // no monotonic lifetime counter; historian deltas must handle a
        // reset, and docs/KNOWN-ISSUES.md says so.
        try (Harness h = start(PowerFixture.tree(Shape.INLINE))) {
            ObjectNode outlet = ((ObjectNode) h.server().tree()
                    .get(PowerFixture.PDU + "/Outlets/1")).deepCopy();
            ((ObjectNode) outlet.get("EnergykWh")).put("Reading", 3.0);
            TagValue energy = extract(h, PDU + "/Outlets/Outlet_1/Energy", outlet);
            assertEquals(3.0, energy.asDouble());
            assertTrue(energy.quality().isGood());
        }
    }
}
