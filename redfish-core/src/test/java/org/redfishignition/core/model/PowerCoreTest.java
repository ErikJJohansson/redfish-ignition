package org.redfishignition.core.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.redfishignition.core.discovery.DiscoveredPower;
import org.redfishignition.core.discovery.PowerDiscovery;
import org.redfishignition.core.poll.PollConfig;
import org.redfishignition.core.poll.PollEngine;
import org.redfishignition.core.poll.PollStatus;
import org.redfishignition.core.testutil.MutableClock;
import org.redfishignition.core.testutil.PowerFixture;
import org.redfishignition.core.testutil.PowerFixture.Shape;
import org.redfishignition.core.testutil.StubRedfishServer;
import org.redfishignition.core.testutil.TestClients;
import org.redfishignition.core.transport.RedfishClient;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Rack power end to end in core: discovery by links under relocated URIs,
 * the curated tree in both sensor shapes, honest quality, and GET counts
 * asserted at the server — coalescing is the product claim, so it is
 * measured, not inferred.
 */
class PowerCoreTest {

    private static final String PDU = "pdu_a7";
    private static final String ATS = "ats_2";

    private record Harness(StubRedfishServer server, RedfishClient client,
                           DiscoveredPower service, BrowseTree tree) implements AutoCloseable {
        @Override
        public void close() {
            server.close();
        }
    }

    private static Harness start(Shape shape) throws Exception {
        return start(PowerFixture.tree(shape));
    }

    private static Harness start(Map<String, JsonNode> fixture) throws Exception {
        StubRedfishServer server = new StubRedfishServer(new LinkedHashMap<>(fixture)).start();
        RedfishClient client = TestClients.client(server);
        DiscoveredPower service = new PowerDiscovery(client).discover();
        BrowseTree tree = PowerModelBuilder.build(service, ModelConfig.defaults());
        return new Harness(server, client, service, tree);
    }

    private static TagValue extract(Harness h, String path, JsonNode body) {
        TagNode node = h.tree().tag(path).orElseThrow(() -> new AssertionError("no tag " + path));
        Instant now = Instant.now();
        return new ValueExtractor().extract(node, body, PollStatus.GOOD, now, now, null);
    }

    private static JsonNode body(Harness h, String uri) {
        return h.server().tree().get(uri);
    }

    @Test
    void discoveryFollowsLinksAndNamesTheUnclaimed() throws Exception {
        try (Harness h = start(Shape.INLINE)) {
            assertEquals(DiscoveredPower.Outcome.POWER_EQUIPMENT, h.service().outcome());
            assertEquals(2, h.service().units().size());
            assertEquals(DiscoveredPower.Kind.RACK_PDU, h.service().units().get(0).kind());
            assertEquals(DiscoveredPower.Kind.TRANSFER_SWITCH, h.service().units().get(1).kind());
            assertEquals(36, h.service().units().get(0).outlets().size());
            assertEquals(java.util.List.of("FloorPDUs"), h.service().unclaimedCollections());
            assertTrue(h.tree().tag("Diagnostics/UnclaimedCollections").isPresent());
            // The floor PDU collection was named, not walked.
            assertEquals(0, h.server().gets(PowerFixture.POWER + "/Floor"));
        }
    }

    @Test
    void noPowerEquipmentIsTypedNeverInvented() throws Exception {
        try (Harness h = start(PowerFixture.floorPduOnly())) {
            assertEquals(DiscoveredPower.Outcome.NO_POWER_EQUIPMENT, h.service().outcome());
            assertTrue(h.service().outcomeDetail().contains("FloorPDUs"), h.service().outcomeDetail());
            assertTrue(h.tree().paths().stream().noneMatch(p -> p.contains("Outlet")));
        }
        Map<String, JsonNode> bare = new LinkedHashMap<>();
        ObjectNode root = (ObjectNode) PowerFixture.floorPduOnly().get("/redfish/v1").deepCopy();
        root.remove("PowerEquipment");
        bare.put("/redfish/v1", root);
        try (Harness h = start(bare)) {
            assertEquals(DiscoveredPower.Outcome.NO_POWER_EQUIPMENT, h.service().outcome());
            assertEquals("NO_POWER_EQUIPMENT", h.tree().outcome());
        }
    }

    @Test
    void treeCountsAndShape() throws Exception {
        try (Harness h = start(Shape.INLINE)) {
            long pduTags = h.tree().paths().stream().filter(p -> p.startsWith(PDU + "/")).count();
            long atsTags = h.tree().paths().stream().filter(p -> p.startsWith(ATS + "/")).count();
            System.out.println("POWER TREE total=" + h.tree().tags().size()
                    + " pdu=" + pduTags + " ats=" + atsTags
                    + " resources=" + h.tree().tags().stream().map(TagNode::sourceUri).distinct().count()
                    + " folders=" + h.tree().folders().size());
            // Exact, so a model change that drops or invents tags is a
            // reviewed diff, not a drift: 36 outlets (2 unmetered), 6
            // branches, 3-phase mains, groups, metrics, environment, leak,
            // door; ATS with 2 sources and 8 outlets; 4 diagnostics tags.
            assertEquals(607, pduTags);
            assertEquals(80, atsTags);
            assertEquals(691, h.tree().tags().size());

            // Phases as published, units on tags, published load only.
            TagNode l1 = h.tree().tag(PDU + "/Mains/in1/Phases/Current/Line1").orElseThrow();
            assertEquals("A", l1.units());
            assertEquals(14.8, extract(h, l1.path(), body(h, PowerFixture.PDU + "/Mains/in1")).asDouble());
            assertTrue(h.tree().tag(PDU + "/Mains/in1/Phases/Voltage/Line1ToNeutral").isPresent());
            assertTrue(h.tree().tag(PDU + "/Mains/in1/PowerFactor").isPresent());
            assertEquals("VA", h.tree().tag(PDU + "/Mains/in1/ApparentPower").orElseThrow().units());
            assertTrue(h.tree().tag(PDU + "/Branches/b1/LoadPercent").isPresent());
            assertTrue(h.tree().tag(PDU + "/Branches/b6/LoadPercent").isEmpty(),
                    "not published: no derived load tag");

            // Unmetered outlets: state, no invented metering.
            assertTrue(h.tree().tag(PDU + "/Outlets/Outlet_36/PowerState").isPresent());
            assertTrue(h.tree().tag(PDU + "/Outlets/Outlet_36/Current").isEmpty());
            assertEquals("switch-a psu2",
                    extract(h, PDU + "/Outlets/Outlet_1/UserLabel",
                            body(h, PowerFixture.PDU + "/Outlets/1")).asString());

            // Environment, leak, door, groups, metrics, inventory.
            assertTrue(h.tree().tag(PDU + "/Environment/InletTemp/Reading").isPresent());
            assertTrue(h.tree().tag(PDU + "/Environment/Airflow/Reading").isPresent());
            assertTrue(h.tree().tag(PDU + "/LeakDetection/Rope/LeakDetected").isPresent());
            assertTrue(h.tree().tag(PDU + "/Chassis/pdu_a7/IntrusionSensor").isPresent());
            assertTrue(h.tree().tag(PDU + "/OutletGroups/servers/Power").isPresent());
            assertEquals("4.2.1", extract(h, PDU + "/Info/FirmwareVersion",
                    body(h, PowerFixture.PDU)).asString());
            assertTrue(h.tree().folders().stream()
                    .anyMatch(f -> f.path().equals(PDU + "/Sensors") && f.placeholder()),
                    "electrical sensors explained, not crawled");

            // Nothing writable, whatever the config says.
            BrowseTree writesOn = PowerModelBuilder.build(h.service(),
                    ModelConfig.defaults().withWritesEnabled(true));
            assertTrue(writesOn.tags().stream().noneMatch(TagNode::writable));
        }
    }

    @Test
    void atsSourcesActiveSourceAndCriteriaReadOnly() throws Exception {
        try (Harness h = start(Shape.INLINE)) {
            assertEquals("B", extract(h, ATS + "/Transfer/ActiveMainsId",
                    body(h, PowerFixture.ATS)).asString());
            assertEquals("A", extract(h, ATS + "/Transfer/PreferredMainsId",
                    body(h, PowerFixture.ATS)).asString());
            assertEquals(-15.0, extract(h, ATS + "/Transfer/Criteria/UnderVoltageRMSPercent",
                    body(h, PowerFixture.ATS)).asDouble());
            assertEquals(207.6, extract(h, ATS + "/Mains/B/Voltage",
                    body(h, PowerFixture.ATS + "/Mains/B")).asDouble());
            assertTrue(h.tree().tag(ATS + "/Transfer/TransferInhibit").isPresent());
        }
    }

    @Test
    void honestQualityTrippedOffOfflineStale() throws Exception {
        try (Harness h = start(Shape.INLINE)) {
            // Tripped: state is good data, telemetry uncertain with its value.
            JsonNode b6 = body(h, PowerFixture.PDU + "/Branches/b6");
            TagValue state = extract(h, PDU + "/Branches/b6/BreakerState", b6);
            assertEquals("Tripped", state.asString());
            assertTrue(state.quality().isGood());
            TagValue amps = extract(h, PDU + "/Branches/b6/Current", b6);
            assertEquals(Quality.Level.UNCERTAIN, amps.quality().level());
            assertEquals(Quality.Reason.BREAKER_TRIPPED, amps.quality().reason());
            assertEquals(0.0, amps.asDouble());

            // Outlet Off is data, not Bad.
            JsonNode o3 = body(h, PowerFixture.PDU + "/Outlets/3");
            assertTrue(extract(h, PDU + "/Outlets/Outlet_3/PowerState", o3).quality().isGood());
            TagValue offAmps = extract(h, PDU + "/Outlets/Outlet_3/Current", o3);
            assertTrue(offAmps.quality().isGood(), offAmps.quality().toString());
            assertEquals(0.0, offAmps.asDouble());

            // Offline and stale, through the existing table.
            ObjectNode offline = o3.deepCopy();
            ((ObjectNode) offline.get("Status")).put("State", "UnavailableOffline");
            TagValue bad = extract(h, PDU + "/Outlets/Outlet_3/Current", offline);
            assertEquals(Quality.Reason.OFFLINE, bad.quality().reason());
            assertEquals(null, bad.value());

            TagNode node = h.tree().tag(PDU + "/Outlets/Outlet_3/Current").orElseThrow();
            Instant now = Instant.now();
            TagValue stale = new ValueExtractor().extract(node, o3, PollStatus.STALE,
                    now, now, "timeout");
            assertEquals(Quality.Reason.STALE, stale.quality().reason());
            assertEquals(null, stale.value());
        }
    }

    /** Subscribe everything, one scan, count at the server. */
    private Map<String, TagValue> scanAll(Harness h, StubRedfishServer.ExpandMode mode) {
        h.server().expandMode(mode);
        h.server().resetCounts();
        MutableClock clock = MutableClock.startingNow();
        PollEngine engine = new PollEngine(h.client(), Runnable::run,
                h.service().protocolFeatures(),
                PollConfig.builder().jitterSupplier(() -> 0.0).build(), clock);
        Map<String, TagValue> latest = new ConcurrentHashMap<>();
        Map<String, Duration> interests = new LinkedHashMap<>();
        h.tree().tags().forEach(t -> interests.put(t.path(), Duration.ofSeconds(5)));
        try (TagPoller.Handle handle = TagPoller.subscribe(engine, h.tree(), interests,
                values -> values.forEach(v -> latest.put(v.path(), v)))) {
            engine.tick().join();
            System.out.println("POWER SCAN mode=" + mode + " tags=" + handle.tagCount()
                    + " resources=" + handle.resourceCount()
                    + " collections=" + handle.collectionCount()
                    + " subscriptions=" + handle.subscriptionCount()
                    + " gets=" + h.server().totalRequests()
                    + " expand=" + engine.expandState());
        } finally {
            engine.close();
        }
        return latest;
    }

    @Test
    void inlineShapeCoalescesAndExpands() throws Exception {
        try (Harness h = start(Shape.INLINE)) {
            Map<String, TagValue> values = scanAll(h, StubRedfishServer.ExpandMode.HONOR);
            int gets = h.server().totalRequests();
            assertEquals(1, h.server().gets(PowerFixture.PDU + "/Outlets"),
                    "36 outlets, one expanded GET");
            for (int o = 1; o <= 36; o++) {
                assertEquals(0, h.server().gets(PowerFixture.PDU + "/Outlets/" + o));
            }
            assertEquals(13, gets,
                    "691 tags: 13 GETs expanded, vs 63 per-resource, vs 691 naive per-tag");
            assertEquals(14.8, values.get(PDU + "/Mains/in1/Phases/Current/Line1").asDouble());
            assertTrue(values.get(PDU + "/Outlets/Outlet_1/Current").quality().isGood());

            // A stack that ignores $expand: per-resource, still coalesced by
            // resource — one GET per outlet, never one per tag or per sensor.
            scanAll(h, StubRedfishServer.ExpandMode.IGNORE);
            for (int o = 1; o <= 36; o++) {
                assertEquals(1, h.server().gets(PowerFixture.PDU + "/Outlets/" + o),
                        "outlet " + o);
            }
            assertEquals(0, h.server().gets(PowerFixture.CHASSIS + "/Sensors/Outlet1Current"),
                    "inline readings never poll their Sensors");
        }
    }

    @Test
    void sensorResourceShapeExpandsOrPaysHonestly() throws Exception {
        try (Harness h = start(Shape.SENSOR)) {
            TagNode current = h.tree().tag(PDU + "/Outlets/Outlet_1/Current").orElseThrow();
            assertEquals(PowerFixture.CHASSIS + "/Sensors/Outlet1Current", current.sourceUri(),
                    "no inline Reading: the Sensor is the source");

            Map<String, TagValue> values = scanAll(h, StubRedfishServer.ExpandMode.HONOR);
            assertEquals(1, h.server().gets(PowerFixture.CHASSIS + "/Sensors"),
                    "140 subscribed sensors, one expanded GET");
            assertEquals(0, h.server().gets(PowerFixture.CHASSIS + "/Sensors/Outlet1Current"));
            assertTrue(values.get(PDU + "/Outlets/Outlet_1/Current").quality().isGood());
            int expandedGets = h.server().totalRequests();
            assertEquals(13, expandedGets,
                    "688 tags over 200 resources: 13 GETs when $expand is honoured");

            // $expand ignored: one GET per sensor resource, counted, not hidden.
            scanAll(h, StubRedfishServer.ExpandMode.IGNORE);
            int sensorGets = 0;
            for (String uri : h.server().tree().keySet()) {
                if (uri.startsWith(PowerFixture.CHASSIS + "/Sensors/")) {
                    sensorGets += h.server().gets(uri);
                }
            }
            System.out.println("POWER SENSOR-SHAPE unexpanded sensor GETs=" + sensorGets
                    + " total=" + h.server().totalRequests());
            assertEquals(140, sensorGets, "34 outlets x 4 readings + mains power + 3 environmental");
        }
    }

    @Test
    void rawRidesTheSamePlan() throws Exception {
        try (Harness h = start(Shape.INLINE)) {
            String raw = RawPath.of(PowerFixture.PDU + "/Outlets/1", "/OutletType");
            h.server().resetCounts();
            PollEngine engine = new PollEngine(h.client(), Runnable::run,
                    h.service().protocolFeatures(),
                    PollConfig.builder().jitterSupplier(() -> 0.0).build(),
                    MutableClock.startingNow());
            Map<String, TagValue> latest = new ConcurrentHashMap<>();
            try (TagPoller.Handle handle = TagPoller.subscribe(engine, h.tree(),
                    Map.of(PDU + "/Outlets/Outlet_1/Current", Duration.ofSeconds(5),
                            raw, Duration.ofSeconds(5)),
                    values -> values.forEach(v -> latest.put(v.path(), v)))) {
                assertEquals(1, handle.resourceCount());
                engine.tick().join();
                assertEquals(1, h.server().totalRequests());
                assertEquals("NEMA_5_15R", latest.get(raw).asString());
            } finally {
                engine.close();
            }
        }
    }

    @Test
    void writesRefuseByName() {
        for (PowerWrites.Action action : PowerWrites.Action.values()) {
            PowerWrites.Result r = PowerWrites.refuse(action, "/redfish/v1/x");
            assertTrue(r.refused());
            assertTrue(r.detail().contains("deferred"), r.detail());
            assertTrue(r.detail().contains("Nothing was sent"), r.detail());
        }
        assertTrue(PowerWrites.refuseTagWrite(PDU + "/Outlets/Outlet_1/PowerState")
                .detail().contains("read-only"));
    }

    @Test
    void csvPowerRowsSecretRefOnlyAndWritesRefused() {
        String csv = "name,address,device_type,username,secret_ref,description\n"
                + "pdu-a7,192.0.2.21,power,monitor,vault:pdu-monitor,Row A rack 7\n"
                + "cdu-1,192.0.2.22,,monitor,vault:cdu,Old sheet row\n";
        CsvProvisioning.Result result = CsvProvisioning.parse(csv);
        assertTrue(result.clean(), result.errors().toString());
        assertEquals(CsvProvisioning.DeviceType.POWER, result.devices().get(0).deviceType());
        assertEquals(CsvProvisioning.DeviceType.COOLING, result.devices().get(1).deviceType(),
                "absent device_type is cooling: old sheets import unchanged");
        assertTrue(CsvProvisioning.toCsv(result.devices()).contains("power"));

        CsvProvisioning.Result switching = CsvProvisioning.parse(
                "name,address,device_type,writes_enabled\npdu-x,192.0.2.23,power,true\n");
        assertFalse(switching.clean());
        assertTrue(switching.errors().get(0).errors().get(0).contains("read-only metering"));

        CsvProvisioning.Result unknown = CsvProvisioning.parse(
                "name,address,device_type\nx,192.0.2.24,ups\n");
        assertFalse(unknown.clean());
    }

    @Test
    void collectionWinsOverDisagreeingEquipmentType() throws Exception {
        Map<String, JsonNode> fixture = PowerFixture.tree(Shape.INLINE);
        ((ObjectNode) fixture.get(PowerFixture.PDU)).put("EquipmentType", "FloorPDU");
        try (Harness h = start(fixture)) {
            assertEquals(DiscoveredPower.Kind.RACK_PDU, h.service().units().get(0).kind());
            assertTrue(h.service().warnings().stream()
                    .anyMatch(w -> w.contains("EquipmentType FloorPDU")), h.service().warnings().toString());
        }
    }

    @Test
    void hostileDataSourceUriNeverBecomesAPollSource() throws Exception {
        Map<String, JsonNode> fixture = PowerFixture.tree(Shape.SENSOR);
        ObjectNode outlet = (ObjectNode) fixture.get(PowerFixture.PDU + "/Outlets/1");
        ((ObjectNode) outlet.get("CurrentAmps")).put("DataSourceUri", "/redfish/v1/../../etc");
        try (Harness h = start(fixture)) {
            assertEquals(PowerFixture.PDU + "/Outlets/1",
                    h.tree().tag(PDU + "/Outlets/Outlet_1/Current").orElseThrow().sourceUri());
        }
    }

    @Test
    void nullExcerptIsNoValueNotChased() throws Exception {
        Map<String, JsonNode> fixture = PowerFixture.tree(Shape.INLINE);
        ObjectNode outlet = (ObjectNode) fixture.get(PowerFixture.PDU + "/Outlets/1");
        ((ObjectNode) outlet.get("CurrentAmps")).putNull("Reading");
        try (Harness h = start(fixture)) {
            TagNode node = h.tree().tag(PDU + "/Outlets/Outlet_1/Current").orElseThrow();
            assertEquals(PowerFixture.PDU + "/Outlets/1", node.sourceUri(),
                    "published null stays inline");
            TagValue v = extract(h, node.path(), body(h, PowerFixture.PDU + "/Outlets/1"));
            assertEquals(Quality.Reason.NO_VALUE, v.quality().reason());
        }
    }

}
