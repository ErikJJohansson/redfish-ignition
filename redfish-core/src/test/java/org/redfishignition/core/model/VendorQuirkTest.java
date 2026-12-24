package org.redfishignition.core.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.redfishignition.core.discovery.DiscoveredPower;
import org.redfishignition.core.discovery.PowerDiscovery;
import org.redfishignition.core.poll.PollConfig;
import org.redfishignition.core.poll.PollEngine;
import org.redfishignition.core.poll.PollStatus;
import org.redfishignition.core.testutil.StubRedfishServer;
import org.redfishignition.core.testutil.TestClients;
import org.redfishignition.core.testutil.VendorFixture;
import org.redfishignition.core.transport.AuthMode;
import org.redfishignition.core.transport.RedfishClient;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Vendor-shaped power, measured before it was fixed (docs/SCHEMA-NOTES-POWER.md,
 * "Vendor scorecard"): the documented Vertiv and CPI trees from
 * {@link VendorFixture} through discovery, the curated model, quality and
 * the poll engine, with counts asserted at the server. Guide-shaped, not
 * hardware: a real unit can still disagree, and the scorecard says exactly
 * which documented shapes are proven and which are deliberately not chased.
 */
class VendorQuirkTest {

    private record Harness(StubRedfishServer server, RedfishClient client,
                           DiscoveredPower service, BrowseTree tree) implements AutoCloseable {
        @Override
        public void close() {
            client.close();
            server.close();
        }
    }

    /** Every curated tag extracted from its source body: the scorecard. */
    private record Score(int tags, int good, int uncertain, int bad,
                         List<String> notGood, int sources) {
    }

    private static Harness start(Map<String, JsonNode> fixture) throws Exception {
        StubRedfishServer server = new StubRedfishServer(new LinkedHashMap<>(fixture)).start();
        RedfishClient client = TestClients.client(server);
        DiscoveredPower service = new PowerDiscovery(client).discover();
        return new Harness(server, client, service,
                PowerModelBuilder.build(service, ModelConfig.defaults()));
    }

    private static Score score(Harness h) {
        int good = 0;
        int uncertain = 0;
        int bad = 0;
        List<String> notGood = new ArrayList<>();
        ValueExtractor extractor = new ValueExtractor();
        Instant now = Instant.now();
        for (TagNode node : h.tree().tags()) {
            TagValue v = extractor.extract(node, h.server().tree().get(strip(node.sourceUri())),
                    PollStatus.GOOD, now, now, null);
            switch (v.quality().level()) {
                case GOOD -> good++;
                case UNCERTAIN -> {
                    uncertain++;
                    notGood.add("UNCERTAIN " + node.path() + " " + v.quality().reason());
                }
                case BAD -> {
                    bad++;
                    notGood.add("BAD " + node.path() + " " + v.quality().reason());
                }
            }
        }
        return new Score(h.tree().tags().size(), good, uncertain, bad, notGood,
                (int) h.tree().tags().stream().map(TagNode::sourceUri).distinct().count());
    }

    private static TagValue value(Harness h, String path) {
        TagNode node = h.tree().tag(path)
                .orElseThrow(() -> new AssertionError("no tag " + path + " in " + h.tree().paths()));
        Instant now = Instant.now();
        return new ValueExtractor().extract(node, h.server().tree().get(strip(node.sourceUri())),
                PollStatus.GOOD, now, now, null);
    }

    // ---- Vertiv ---------------------------------------------------------------

    @Test
    void vertivManyCircuitMainsLandWhole() throws Exception {
        try (Harness h = start(VendorFixture.vertiv())) {
            assertEquals(2, h.service().units().size());
            assertEquals(6, h.service().units().get(0).mains().size(),
                    "three phases and three lines in one Mains collection");
            assertEquals(8, h.service().units().get(1).mains().size(),
                    "two sources, three phases, three lines");
            Score s = score(h);
            System.out.println("VERTIV " + s + " warnings=" + h.tree().warnings());
            assertEquals(V_TAGS, s.tags());
            assertEquals(s.tags(), s.good(), "every documented shape lands Good: " + s.notGood());
            assertEquals(List.of(), h.tree().warnings());

            // The non-standard line current: context tags, no flat Bad tag.
            assertTrue(h.tree().tag("PDU_1/Mains/Line_A/Current").isEmpty(),
                    "no flat Current to report Bad forever");
            TagValue lineA = value(h, "PDU_1/Mains/Line_A/Current/Line1");
            assertTrue(lineA.quality().isGood(), lineA.toString());
            assertTrue(lineA.asDouble() > 0);
            assertTrue(value(h, "TransferSwitch_1/Mains/Line_C/Current/Line3")
                    .quality().isGood());

            // Classification by published properties, never Id spelling.
            assertEquals("Line1ToNeutral",
                    value(h, "PDU_1/Mains/Phase_A/Info/ElectricalContext").asString());
            assertEquals("Line1",
                    value(h, "PDU_1/Mains/Line_A/Info/ElectricalContext").asString());
            assertEquals("Mains",
                    value(h, "PDU_1/Mains/Line_A/Info/CircuitType").asString());
            assertTrue(value(h, "PDU_1/Mains/Phase_A/Phases/Power/Line1ToNeutral")
                    .asDouble() > 0);

            // Normal/Off only: Off is good data, health stays as published,
            // and no Tripped tag or boolean is invented from it.
            TagValue breaker = value(h, "PDU_1/Branches/Branch_6/BreakerState");
            assertEquals("Off", breaker.asString());
            assertTrue(breaker.quality().isGood());
            assertEquals("OK", value(h, "PDU_1/Branches/Branch_6/Status/Health").asString(),
                    "optimistic health published as published");
            assertTrue(h.tree().paths().stream().noneMatch(p -> p.contains("Tripped")));

            // PowerEnabled means "has measurements" here: an unmetered outlet
            // is On with PowerEnabled false and no invented metering, and the
            // tag description refuses both readings of the word.
            assertEquals(Boolean.FALSE, value(h, "PDU_1/Outlets/Outlet_19/PowerEnabled").asBoolean());
            assertEquals("On", value(h, "PDU_1/Outlets/Outlet_19/PowerState").asString());
            assertTrue(h.tree().tag("PDU_1/Outlets/Outlet_19/Current").isEmpty());
            assertTrue(h.tree().tag("PDU_1/Outlets/Outlet_19/PowerEnabled").orElseThrow()
                    .description().contains("has measurements"));

            // ATS: sources, transfer state, redundancy health as published.
            assertEquals("Source_A",
                    value(h, "TransferSwitch_1/Transfer/ActiveMainsId").asString());
            assertEquals("OK",
                    value(h, "TransferSwitch_1/Transfer/MainsRedundancy/Health").asString());
            TagValue standby = value(h, "TransferSwitch_1/Mains/Source_B/Voltage");
            assertTrue(standby.quality().isGood(),
                    "a qualified standby source at full voltage is the truth: " + standby);
            assertEquals(207.4, standby.asDouble());

            // Serial-built environmental Ids curate by ReadingType.
            assertEquals(23.6, value(h, "PDU_1/Environment/SN7F3A_TEMP/Reading").asDouble());
            assertTrue(h.tree().tag("PDU_1/Environment/SN7F3A_FLOW/Reading").isPresent());

            // Deliberately not curated: OEM and the non-standard residual
            // current. Raw/ still reaches them explicitly.
            assertTrue(h.tree().paths().stream()
                    .noneMatch(p -> p.contains("Residual") || p.contains("Oem")));
            String raw = RawPath.of(VendorFixture.V_ATS, "/ResidualCurrentAmps/Reading");
            List<TagValue> rawValues = new OnDemandReader(h.client(), Runnable::run,
                    Duration.ofSeconds(1)).read(h.tree(), List.of(raw));
            assertEquals(0.012, rawValues.get(0).asDouble());
            assertTrue(rawValues.get(0).quality().isGood());

            assertTrue(h.tree().tags().stream().noneMatch(TagNode::writable));
            assertEquals(1, h.server().count("POST", VendorFixture.SESSIONS),
                    "one session for the whole discovery, against a documented ceiling of 15");
            assertEquals(0, h.server().queriesContaining("expand"),
                    "expansion was never advertised, so it is never asked for");
        }
    }

    @Test
    void vertivAccountingClosesWhereTheShapeAllows() throws Exception {
        try (Harness h = start(VendorFixture.vertiv())) {
            double outlets = 0;
            double outletKwh = 0;
            for (int o = 1; o <= VendorFixture.V_OUTLETS; o++) {
                String base = "PDU_1/Outlets/Outlet_" + o;
                if (h.tree().tag(base + "/Power").isPresent()) {
                    outlets += value(h, base + "/Power").asDouble();
                    outletKwh += value(h, base + "/Energy").asDouble();
                }
            }
            // The two unmetered outlets carry no load in this fixture, which
            // is the stated reason this closes; the driver asserts none of it.
            assertEquals(value(h, "PDU_1/Metrics/Power").asDouble(), outlets, 1e-6);
            double branches = 0;
            for (int b = 1; b <= 6; b++) {
                branches += value(h, "PDU_1/Branches/Branch_" + b + "/Power").asDouble();
            }
            assertEquals(outlets, branches, 1e-6);
            double phases = 0;
            for (String[] p : List.of(new String[]{"A", "Line1ToNeutral"},
                    new String[]{"B", "Line2ToNeutral"}, new String[]{"C", "Line3ToNeutral"})) {
                phases += value(h, "PDU_1/Mains/Phase_" + p[0]
                        + "/Phases/Power/" + p[1]).asDouble();
            }
            assertEquals(outlets, phases, 1e-6,
                    "L-N phase keys sum to the unit; nothing was summed driver-side");
            assertTrue(outletKwh < value(h, "PDU_1/Metrics/Energy").asDouble(),
                    "unmetered outlets' history is in the unit counter, not in outlet tags");
        }
    }

    // ---- CPI ------------------------------------------------------------------

    @Test
    void cpiPdusBehindOneAddressEnumerateByLinks() throws Exception {
        try (Harness h = start(VendorFixture.cpi())) {
            assertEquals(3, h.service().units().size(), "enumeration is mandatory, Ids opaque");
            Score s = score(h);
            System.out.println("CPI " + s + " warnings=" + h.tree().warnings());
            assertEquals(C_TAGS, s.tags());
            assertEquals(s.tags(), s.good(), s.notGood().toString());
            assertEquals(List.of(), h.tree().warnings());
            for (String selector : VendorFixture.CPI_SELECTORS) {
                String base = "PDU_" + selector;
                assertTrue(value(h, base + "/Mains/AC1/Phases/Current/Line1").asDouble() > 0, base);
                assertTrue(h.tree().tag(base + "/Branches/CB4/BreakerState").isPresent());
                assertTrue(h.tree().tag(base + "/Outlets/Outlet_12/Power").isPresent(),
                        "the same outlet Ids under every PDU, kept apart by unit");
                assertTrue(h.tree().paths().stream()
                                .noneMatch(p -> p.startsWith(base + "/Metrics")
                                        || p.startsWith(base + "/OutletGroups")
                                        || p.startsWith(base + "/Environment")),
                        "not documented, not invented: " + base);
            }
            // Each PDU's own numbers, not the first PDU three times.
            double first = value(h, "PDU_" + VendorFixture.CPI_SELECTORS.get(0)
                    + "/Mains/AC1/Power").asDouble();
            double third = value(h, "PDU_" + VendorFixture.CPI_SELECTORS.get(2)
                    + "/Mains/AC1/Power").asDouble();
            assertTrue(third > first, first + " vs " + third);
        }
        // Basic auth is documented beside sessions; configured, it works.
        StubRedfishServer server = new StubRedfishServer(
                new LinkedHashMap<>(VendorFixture.cpi())).start();
        try (server; RedfishClient client = new RedfishClient(TestClients.config(server)
                .authMode(AuthMode.BASIC).build())) {
            assertEquals(3, new PowerDiscovery(client).discover().units().size());
            assertEquals(0, server.count("POST", VendorFixture.SESSIONS));
        }
    }

    @Test
    void cpiGuideDefectsDegradeByNameNeverLie() throws Exception {
        try (Harness h = start(VendorFixture.cpiHostile())) {
            Score s = score(h);
            System.out.println("CPI HOSTILE " + s + " warnings=" + h.tree().warnings());
            String base = "PDU_" + VendorFixture.CPI_SELECTORS.get(0);

            // String readings are Bad with no value, unambiguous or not:
            // types are contracts, and a guide this loose is not evidence a
            // stack sends strings. The tag exists, so the defect is visible.
            for (String path : List.of(base + "/Outlets/Outlet_1/Current",
                    base + "/Outlets/Outlet_1/Power",
                    base + "/Outlets/Outlet_3/Current",
                    base + "/Mains/AC1/Phases/Current/Line1")) {
                TagValue v = value(h, path);
                assertTrue(v.quality().isBad(), path + " " + v);
                assertEquals(Quality.Reason.TYPE_MISMATCH, v.quality().reason(), path);
                assertNull(v.value(), path + " is never a parsed guess");
            }
            assertEquals(Quality.Reason.NO_VALUE,
                    value(h, base + "/Outlets/Outlet_5/Current").quality().reason());

            // Non-enum state words are kept, Uncertain, never normalised.
            for (String[] c : List.of(new String[]{base + "/Outlets/Outlet_2/PowerState", "ON"},
                    new String[]{base + "/Outlets/Outlet_3/PowerState", "Powered"},
                    new String[]{base + "/Branches/CB2/BreakerState", "Closed"})) {
                TagValue v = value(h, c[0]);
                assertEquals(c[1], v.asString(), c[0]);
                assertEquals(Quality.Level.UNCERTAIN, v.quality().level(), c[0] + " " + v);
                assertEquals(Quality.Reason.UNKNOWN_STATE, v.quality().reason(), c[0]);
            }

            // An implausible current is published data: plausibility policing
            // needs a rating, a de-rating and a policy, and belongs to the
            // engineer's alarms, not to a driver inventing thresholds.
            TagValue huge = value(h, base + "/Outlets/Outlet_4/Current");
            assertEquals(9999.0, huge.asDouble());
            assertTrue(huge.quality().isGood());

            // The stray Sensors object is named, not curated, not a crash.
            assertTrue(h.tree().warnings().stream()
                            .anyMatch(w -> w.contains("non-schema Sensors object")),
                    h.tree().warnings().toString());
            assertTrue(h.tree().paths().stream().noneMatch(p -> p.contains("/CB1/Sensors")));
            // The dangling member is a warning; the other twelve outlets stand.
            assertTrue(h.tree().warnings().stream().anyMatch(w -> w.contains("Outlets/99")),
                    h.tree().warnings().toString());
            assertEquals(12, h.service().units().get(0).outlets().size());
            // Duplicate outlet Ids get deterministic distinct paths.
            assertTrue(h.tree().tag(base + "/Outlets/Outlet_7/Current").isPresent());
            assertTrue(h.tree().tag(base + "/Outlets/Outlet_7_2/Current").isPresent());

            assertEquals(5, s.bad(), s.notGood().toString());
            assertEquals(3, s.uncertain(), s.notGood().toString());
            assertEquals(s.tags() - 8, s.good(), "the damage stays where it was published");
        }
    }

    @Test
    void skepticalVendorShapesDoNotCrashOrCollide() throws Exception {
        // Context-keyed explosion, nonsense entries, and a polyphase twin of
        // the same key beside it.
        Map<String, JsonNode> vertiv = VendorFixture.vertiv();
        ObjectNode line = (ObjectNode) vertiv.get(VendorFixture.V_PDU + "/Mains/Line_A");
        ObjectNode current = line.putObject("CurrentAmps");
        for (int i = 1; i <= 40; i++) {
            current.putObject("Ctx" + i).put("Reading", i * 1.0);
        }
        current.put("Nonsense", "yes");
        current.putObject("Empty");
        line.putObject("PolyPhaseCurrentAmps").putObject("Ctx1").put("Reading", 1.0);
        try (Harness h = start(vertiv)) {
            long contextTags = h.tree().paths().stream()
                    .filter(p -> p.startsWith("PDU_1/Mains/Line_A/Current/")).count();
            assertEquals(24, contextTags, "capped like phase keys");
            assertTrue(h.tree().warnings().stream()
                            .anyMatch(w -> w.contains("context-keyed")),
                    h.tree().warnings().toString());
            assertTrue(h.tree().tag("PDU_1/Mains/Line_A/Phases/Current/Ctx1").isPresent(),
                    "same key in both shapes: two paths, no collision, no crash");
        }

        // A context-keyed object with no Reading anywhere keeps the visible
        // flat Bad tag instead of vanishing.
        Map<String, JsonNode> empty = VendorFixture.vertiv();
        ObjectNode lineB = (ObjectNode) empty.get(VendorFixture.V_PDU + "/Mains/Line_B");
        lineB.putObject("CurrentAmps").putObject("Line2").put("CrestFactor", 1.4);
        try (Harness h = start(empty)) {
            assertTrue(value(h, "PDU_1/Mains/Line_B/Current").quality().isBad());
        }

        // Duplicate unit Ids and a selector far past a tag segment.
        Map<String, JsonNode> cpi = VendorFixture.cpi();
        ((ObjectNode) cpi.get(VendorFixture.cpiPdu(1)))
                .put("Id", VendorFixture.CPI_SELECTORS.get(0));
        ((ObjectNode) cpi.get(VendorFixture.cpiPdu(2))).put("Id", "9".repeat(200));
        try (Harness h = start(cpi)) {
            assertEquals(3, h.service().units().size());
            Set<String> roots = new TreeSet<>();
            h.tree().paths().forEach(p -> roots.add(p.split("/")[0]));
            assertEquals(4, roots.size(), "three units plus Diagnostics, none merged: " + roots);
            assertTrue(roots.stream().anyMatch(r -> r.endsWith("_2")), roots.toString());
            assertTrue(roots.stream().allMatch(r -> r.length() <= 80), roots.toString());
        }
    }

    // ---- poll economics ---------------------------------------------------------

    private record PollRun(StubRedfishServer server, RedfishClient client, PollEngine engine,
                           BrowseTree tree, ExecutorService pool) implements AutoCloseable {
        @Override
        public void close() {
            engine.close();
            pool.shutdownNow();
            client.close();
            server.close();
        }
    }

    private static PollRun pollRun(Map<String, JsonNode> fixture, long delayMs, int cap)
            throws Exception {
        StubRedfishServer server = new StubRedfishServer(new LinkedHashMap<>(fixture)).start();
        RedfishClient client = new RedfishClient(TestClients.config(server)
                .maxConcurrentRequests(cap).build());
        DiscoveredPower service = new PowerDiscovery(client).discover();
        BrowseTree tree = PowerModelBuilder.build(service, ModelConfig.defaults());
        server.delay("*", delayMs);
        server.resetCounts();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        PollEngine engine = new PollEngine(client, pool, service.protocolFeatures(),
                PollConfig.builder().scanFloor(Duration.ofMillis(50))
                        .tickInterval(Duration.ofMillis(250))
                        .jitterSupplier(() -> 0.0).build());
        return new PollRun(server, client, engine, tree, pool);
    }

    private static void subscribeAll(PollRun r, Duration period) {
        Map<String, Duration> all = new LinkedHashMap<>();
        r.tree().tags().forEach(t -> all.put(t.path(), period));
        TagPoller.subscribe(r.engine(), r.tree(), all, values -> { });
    }

    private static void tickUntil(PollEngine engine, BooleanSupplier done) {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!done.getAsBoolean() && System.nanoTime() < deadline) {
            engine.tick().join();
        }
    }

    private static List<String> sources(BrowseTree tree) {
        return tree.tags().stream().map(t -> strip(t.sourceUri())).distinct().toList();
    }

    /** The service root is configured with a trailing slash; the server counts it without. */
    private static String strip(String uri) {
        return uri.length() > 1 && uri.endsWith("/") ? uri.substring(0, uri.length() - 1) : uri;
    }

    @Test
    void vertivExpandAbsentWholeTreeCountsAndHonestFloor() throws Exception {
        // One sweep: every source once, no collection GET, no $expand asked.
        try (PollRun r = pollRun(VendorFixture.vertiv(), 25, 2)) {
            subscribeAll(r, Duration.ofSeconds(60));
            List<String> sources = sources(r.tree());
            long started = System.nanoTime();
            tickUntil(r.engine(), () -> sources.stream().allMatch(u -> r.server().gets(u) >= 1));
            long sweepMs = (System.nanoTime() - started) / 1_000_000;
            System.out.println("VERTIV SWEEP tags=" + r.tree().tags().size()
                    + " sources=" + sources.size() + " sweepMs=" + sweepMs
                    + " gets=" + r.server().totalRequests()
                    + " peak=" + r.server().peakConcurrency() + " load=" + r.engine().load());
            assertTrue(sources.stream().allMatch(u -> r.server().gets(u) == 1),
                    "coalesced: one GET a resource, however many tags");
            assertEquals(0, r.server().queriesContaining("expand"));
            assertEquals(0, r.server().gets(VendorFixture.V_PDU + "/Outlets"),
                    "no expansion advertised, no collection GET spent");
            assertTrue(r.server().peakConcurrency() <= 2, "cap respected");
            assertEquals(sources.size(), r.engine().load().fetchUnits(),
                    "every resource is a fetch unit and the arithmetic says so");
        }
        // Asked faster than physics: the floor is named, the cap holds.
        try (PollRun r = pollRun(VendorFixture.vertiv(), 25, 2)) {
            subscribeAll(r, Duration.ofMillis(500));
            ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(1);
            try {
                r.engine().start(scheduler);
                Thread.sleep(4500);
                r.engine().stop();
            } finally {
                scheduler.shutdownNow();
            }
            Thread.sleep(200);
            PollEngine.PollLoad load = r.engine().load();
            List<String> sources = sources(r.tree());
            int min = sources.stream().mapToInt(r.server()::gets).min().orElse(0);
            System.out.println("VERTIV OVERLOAD load=" + load + " minGets=" + min
                    + " peak=" + r.server().peakConcurrency());
            assertTrue(load.overloaded(), "500 ms whole-tree at this latency does not fit: " + load);
            assertTrue(load.sustainableFastestPeriodMs() > 500,
                    "the honest floor, not the ask: " + load);
            assertTrue(load.overload().contains("cap"), load.overload());
            assertTrue(min >= 1, "stalest-first: nobody starved outright");
            assertTrue(r.server().peakConcurrency() <= 2,
                    "the cap was never exceeded to chase the rate");
        }
    }

    @Test
    void cpiDocumentedCadenceFitsWithRoom() throws Exception {
        // The guide suggests 15-60 s polling and one GET per outlet. Three
        // PDUs whole-tree at 15 s, 50 ms a GET, cap 2: measure the sweep and
        // the demand arithmetic instead of trusting either number.
        try (PollRun r = pollRun(VendorFixture.cpi(), 50, 2)) {
            subscribeAll(r, Duration.ofSeconds(15));
            List<String> sources = sources(r.tree());
            long started = System.nanoTime();
            tickUntil(r.engine(), () -> sources.stream().allMatch(u -> r.server().gets(u) >= 1));
            long sweepMs = (System.nanoTime() - started) / 1_000_000;
            PollEngine.PollLoad load = r.engine().load();
            System.out.println("CPI 15S tags=" + r.tree().tags().size()
                    + " sources=" + sources.size() + " sweepMs=" + sweepMs
                    + " peak=" + r.server().peakConcurrency() + " load=" + load);
            assertTrue(sources.stream().allMatch(u -> r.server().gets(u) == 1));
            assertFalse(load.overloaded(), "15 s is roomy even at 50 ms: " + load);
            assertTrue(load.sustainableFastestPeriodMs() < 15_000, load.toString());
            assertTrue(sweepMs < 15_000, "one sweep in " + sweepMs + " ms of a 15 s period");
            assertTrue(r.server().peakConcurrency() <= 2);
            assertEquals(0, r.server().queriesContaining("expand"));
        }
    }

    private static final int V_TAGS = 678;
    private static final int C_TAGS = 576;
}
