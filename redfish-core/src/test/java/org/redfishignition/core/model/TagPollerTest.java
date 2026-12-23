package org.redfishignition.core.model;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redfishignition.core.poll.PollConfig;
import org.redfishignition.core.poll.PollEngine;
import org.redfishignition.core.testutil.MutableClock;
import org.redfishignition.core.testutil.StubRedfishServer;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Coalescing is asserted at the server, not inferred: N tags, one GET.
 */
class TagPollerTest {

    private TestCdu cdu;
    private BrowseTree tree;
    private MutableClock clock;
    private PollEngine engine;
    private Map<String, TagValue> latest;

    @BeforeEach
    void setUp() throws Exception {
        cdu = TestCdu.start();
        tree = cdu.tree();
        clock = MutableClock.startingNow();
        engine = new PollEngine(cdu.client, Runnable::run, cdu.service.protocolFeatures(),
                PollConfig.builder().jitterSupplier(() -> 0.0).build(), clock);
        latest = new ConcurrentHashMap<>();
        cdu.server.resetCounts(); // discovery is not polling
    }

    @AfterEach
    void tearDown() {
        engine.close();
        cdu.close();
    }

    private void collect(List<TagValue> values) {
        values.forEach(v -> latest.put(v.path(), v));
    }

    @Test
    void wholeLoopPlusRawIsOneGet() {
        Map<String, Duration> interests = new LinkedHashMap<>();
        tree.tags().stream()
                .filter(t -> t.sourceUri().equals(TestCdu.SECONDARY))
                .forEach(t -> interests.put(t.path(), Duration.ofSeconds(5)));
        String raw = RawPath.of(TestCdu.SECONDARY, "/Coolant/AdditivePercent");
        interests.put(raw, Duration.ofSeconds(5));
        assertTrue(interests.size() > 20, "the whole loop, setpoints and all: " + interests.size());

        try (TagPoller.Handle handle = TagPoller.subscribe(engine, tree, interests, this::collect)) {
            assertEquals(1, handle.resourceCount());
            assertEquals(1, handle.subscriptionCount());
            engine.tick().join();
            assertEquals(1, cdu.server.gets(TestCdu.SECONDARY),
                    interests.size() + " tags on one connector must be one GET");
            assertEquals(Double.valueOf(1472.0), latest.get("CDU_1/Secondary/Flow").asDouble());
            assertEquals(Double.valueOf(32.0),
                    latest.get("CDU_1/Secondary/Setpoints/SupplyTemperature").asDouble());
            assertEquals("Automatic",
                    latest.get("CDU_1/Secondary/Setpoints/SupplyTemperatureMode").asString());
            assertEquals(Double.valueOf(25.0), latest.get(raw).asDouble(),
                    "raw rides the curated fetch");

            engine.tick().join();
            assertEquals(1, cdu.server.gets(TestCdu.SECONDARY), "not due yet");
            clock.advance(Duration.ofSeconds(5));
            engine.tick().join();
            assertEquals(2, cdu.server.gets(TestCdu.SECONDARY));
        }
    }

    @Test
    void fastestTagSetsResourcePeriodAndFloorClamps() {
        Map<String, Duration> interests = Map.of(
                "CDU_1/Secondary/Flow", Duration.ofMillis(100),
                "CDU_1/Secondary/Info/RatedFlow", Duration.ofMinutes(5));
        try (TagPoller.Handle handle = TagPoller.subscribe(engine, tree, interests, this::collect)) {
            assertEquals(Duration.ofSeconds(1), handle.effectivePeriods().get(TestCdu.SECONDARY),
                    "100 ms asked, 1 s scan floor reported honestly");
        }
    }

    @Test
    void allMembersUseCollectionAndVerifiedExpand() {
        cdu.server.expandMode(StubRedfishServer.ExpandMode.HONOR);
        Map<String, Duration> interests = Map.of(
                "CDU_1/Pumps/Pump_1/SpeedPercent", Duration.ofSeconds(5),
                "CDU_1/Pumps/Pump_1/Status/Health", Duration.ofSeconds(5),
                "CDU_1/Pumps/Pump_2/SpeedPercent", Duration.ofSeconds(5));
        try (TagPoller.Handle handle = TagPoller.subscribe(engine, tree, interests, this::collect)) {
            assertEquals(1, handle.collectionCount());
            assertEquals(2, handle.resourceCount());
            assertEquals(1, handle.subscriptionCount());
            engine.tick().join();
            assertEquals(1, cdu.server.gets(TestCdu.PUMPS), "one expanded collection GET");
            assertEquals(0, cdu.server.gets(TestCdu.PUMPS + "/1"));
            assertEquals(0, cdu.server.gets(TestCdu.PUMPS + "/2"));
            assertEquals(Double.valueOf(78.0),
                    latest.get("CDU_1/Pumps/Pump_1/SpeedPercent").asDouble());
            assertEquals(Double.valueOf(0.0),
                    latest.get("CDU_1/Pumps/Pump_2/SpeedPercent").asDouble());
            assertEquals(Quality.Level.GOOD,
                    latest.get("CDU_1/Pumps/Pump_2/SpeedPercent").quality().level(),
                    "standby spare, good");
        }
    }

    @Test
    void lyingExpandFallsBackAndPartialCollectionStaysPerResource() {
        cdu.server.expandMode(StubRedfishServer.ExpandMode.IGNORE);
        Map<String, Duration> both = Map.of(
                "CDU_1/Pumps/Pump_1/SpeedPercent", Duration.ofSeconds(5),
                "CDU_1/Pumps/Pump_2/SpeedPercent", Duration.ofSeconds(5));
        try (TagPoller.Handle ignored = TagPoller.subscribe(engine, tree, both, this::collect)) {
            engine.tick().join();
            assertEquals(PollEngine.ExpandState.BROKEN, engine.expandState());
            assertEquals(1, cdu.server.gets(TestCdu.PUMPS + "/1"));
            assertEquals(1, cdu.server.gets(TestCdu.PUMPS + "/2"));
            assertEquals(Double.valueOf(78.0),
                    latest.get("CDU_1/Pumps/Pump_1/SpeedPercent").asDouble());
        }

        cdu.server.resetCounts();
        try (TagPoller.Handle handle = TagPoller.subscribe(engine, tree,
                Map.of("CDU_1/Pumps/Pump_1/SpeedPercent", Duration.ofSeconds(5)), this::collect)) {
            assertEquals(0, handle.collectionCount(),
                    "expanding a collection for one pump fetches pumps nobody asked for");
            engine.tick().join();
            assertEquals(0, cdu.server.gets(TestCdu.PUMPS));
            assertEquals(1, cdu.server.gets(TestCdu.PUMPS + "/1"));
        }
    }

    @Test
    void unknownOrMalformedInterestRefusesWholePlan() {
        assertThrows(IllegalArgumentException.class, () -> TagPoller.subscribe(engine, tree,
                Map.of("CDU_1/Secondary/Flow", Duration.ofSeconds(5),
                        "CDU_1/Secondary/NoSuchTag", Duration.ofSeconds(5)), this::collect));
        assertThrows(RawPath.RawPathException.class, () -> TagPoller.subscribe(engine, tree,
                Map.of("Raw/%2Fetc%2Fpasswd#/x", Duration.ofSeconds(5)), this::collect));
        assertTrue(engine.diagnostics().isEmpty(), "nothing half-applied");
    }

    @Test
    void idleAfterCloseIsZeroRequests() {
        TagPoller.Handle handle = TagPoller.subscribe(engine, tree,
                Map.of("CDU_1/Secondary/Flow", Duration.ofSeconds(5)), this::collect);
        handle.close();
        engine.tick().join();
        assertEquals(0, cdu.server.totalRequests());
    }

    @Test
    void clampedTagsAreNamedWithAskedAndActualRates() {
        Map<String, Duration> interests = Map.of(
                "CDU_1/Secondary/Flow", Duration.ofMillis(50),
                "CDU_1/Secondary/Info/RatedFlow", Duration.ofMinutes(5));
        try (TagPoller.Handle handle = TagPoller.subscribe(engine, tree, interests, this::collect)) {
            assertEquals(1, handle.clampedTags().size(),
                    "the slow tag riding a fast resource is fresher than asked, not clamped");
            assertTrue(handle.clampedTags().get("CDU_1/Secondary/Flow")
                    .contains("50 ms asked, polled at 1000 ms"),
                    handle.clampedTags().toString());
        }
    }
}
