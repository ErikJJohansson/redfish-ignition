package org.redfishignition.core.model;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redfishignition.core.testutil.MutableClock;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * One-shot reads obey the same politeness as polling: coalesced by
 * resource, floor-held, honest quality. Counts asserted at the server.
 */
class OnDemandReaderTest {

    private TestCdu cdu;
    private BrowseTree tree;
    private MutableClock clock;
    private OnDemandReader reader;

    @BeforeEach
    void setUp() throws Exception {
        cdu = TestCdu.start();
        tree = cdu.tree();
        clock = MutableClock.startingNow();
        reader = new OnDemandReader(cdu.client, Runnable::run, Duration.ofSeconds(1), clock);
        cdu.server.resetCounts();
    }

    @AfterEach
    void tearDown() {
        cdu.close();
    }

    @Test
    void unsubscribedLoopIsOneGetWithRealValues() {
        List<TagValue> values = reader.read(tree, List.of(
                "CDU_1/Secondary/Flow",
                "CDU_1/Secondary/SupplyTemperature",
                "CDU_1/Secondary/HeatRemoved",
                RawPath.of(TestCdu.SECONDARY, "/Coolant/AdditivePercent")));
        assertEquals(1, cdu.server.gets(TestCdu.SECONDARY),
                "four tags, one connector, one GET");
        assertEquals(Double.valueOf(1472.0), values.get(0).asDouble());
        assertEquals(Quality.Level.GOOD, values.get(0).quality().level());
        assertEquals(Double.valueOf(25.0), values.get(3).asDouble(), "raw rides along");
    }

    @Test
    void readLoopCannotBeatTheScanFloor() {
        reader.read(tree, List.of("CDU_1/Secondary/Flow"));
        for (int i = 0; i < 20; i++) {
            clock.advance(Duration.ofMillis(40));
            List<TagValue> again = reader.read(tree, List.of("CDU_1/Secondary/Flow"));
            assertEquals(Double.valueOf(1472.0), again.get(0).asDouble());
        }
        assertEquals(1, cdu.server.gets(TestCdu.SECONDARY),
                "800 ms of looping reads cost the controller one GET, timestamp honest");
        clock.advance(Duration.ofMillis(300));
        reader.read(tree, List.of("CDU_1/Secondary/Flow"));
        assertEquals(2, cdu.server.gets(TestCdu.SECONDARY), "past the floor, a fresh GET");
    }

    @Test
    void goneResourceIsBadGoneNeverAValue() {
        cdu.server.remove(TestCdu.SECONDARY);
        List<TagValue> values = reader.read(tree, List.of("CDU_1/Secondary/Flow"));
        assertTrue(values.get(0).quality().isBad());
        assertEquals(Quality.Reason.GONE, values.get(0).quality().reason(),
                "404 is the re-discovery trigger, named as such");
        assertEquals(null, values.get(0).value());
    }

    @Test
    void failureIsFloorHeldToo() {
        cdu.server.failWith(TestCdu.SECONDARY, 503);
        reader.read(tree, List.of("CDU_1/Secondary/Flow"));
        int afterFirst = cdu.server.gets(TestCdu.SECONDARY);
        clock.advance(Duration.ofMillis(200));
        List<TagValue> again = reader.read(tree, List.of("CDU_1/Secondary/Flow"));
        assertTrue(again.get(0).quality().isBad());
        assertEquals(afterFirst, cdu.server.gets(TestCdu.SECONDARY),
                "a failing controller is not re-hit inside the floor");
    }

    @Test
    void unknownPathRefusesBeforeAnyGet() {
        assertThrows(IllegalArgumentException.class,
                () -> reader.read(tree, List.of("CDU_1/Secondary/Flow", "CDU_1/Nope")));
        assertEquals(0, cdu.server.gets(TestCdu.SECONDARY),
                "a read half-applied is worse than a read refused");
    }

    @Test
    void invalidateDropsTheFloorCache() {
        reader.read(tree, List.of("CDU_1/Secondary/Flow"));
        reader.invalidate();
        reader.read(tree, List.of("CDU_1/Secondary/Flow"));
        assertEquals(2, cdu.server.gets(TestCdu.SECONDARY));
    }
}
