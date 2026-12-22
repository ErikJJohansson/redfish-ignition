package org.redfishignition.core.model;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.redfishignition.core.poll.PollStatus;
import org.redfishignition.core.testutil.Fixtures;

import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The DESIGN section 7 quality table, row by row, plus the states the table
 * left to arbitration (Disabled, transitional, unknown). If a row here ever
 * disagrees with a real CDU, the device wins and both change together.
 */
class QualityTest {

    private static final Instant ACQUIRED = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant EVENT = Instant.parse("2026-01-01T00:01:00Z");

    private static TestCdu cdu;
    private static BrowseTree tree;

    @BeforeAll
    static void discover() throws Exception {
        cdu = TestCdu.start();
        tree = cdu.tree();
    }

    @AfterAll
    static void close() {
        cdu.close();
    }

    private TagValue extract(String path, String json) throws Exception {
        return extract(path, json, PollStatus.GOOD);
    }

    private TagValue extract(String path, String json, PollStatus poll) throws Exception {
        JsonNode body = json == null ? null : Fixtures.mapper().readTree(json);
        return new ValueExtractor().extract(tree.tag(path).orElseThrow(), body, poll,
                ACQUIRED, EVENT, "scripted");
    }

    private static String connector(String state, String health, String flow) {
        return "{\"Status\":{\"State\":\"" + state + "\",\"Health\":\"" + health + "\"},"
                + "\"FlowLitersPerMinute\":" + flow + "}";
    }

    @Test
    void freshReadingIsGoodWithAcquisitionTimestamp() throws Exception {
        TagValue value = extract("CDU_1/Secondary/Flow",
                connector("Enabled", "OK", "{\"Reading\":1472}"));
        assertEquals(Double.valueOf(1472.0), value.asDouble());
        assertEquals(Quality.Level.GOOD, value.quality().level());
        assertEquals(ACQUIRED, value.timestamp());
    }

    @Test
    void healthIsDataNotQuality() throws Exception {
        for (String health : new String[]{"Warning", "Critical"}) {
            TagValue value = extract("CDU_1/Secondary/Flow",
                    connector("Enabled", health, "{\"Reading\":1472}"));
            assertEquals(Quality.Level.GOOD, value.quality().level(), health);
            assertEquals(Double.valueOf(1472.0), value.asDouble());
        }
    }

    @Test
    void standbySparePumpIsNotBad() throws Exception {
        TagValue value = extract("CDU_1/Pumps/Pump_2/SpeedPercent",
                "{\"Status\":{\"State\":\"StandbySpare\",\"Health\":\"OK\"},"
                        + "\"PumpSpeedPercent\":{\"Reading\":0,\"SpeedRPM\":0}}");
        assertEquals(Quality.Level.GOOD, value.quality().level());
        assertEquals(Double.valueOf(0.0), value.asDouble(), "0 % is the truth about a spare");
    }

    @Test
    void stateMatrix() throws Exception {
        Map<String, Quality> expected = Map.ofEntries(
                Map.entry("Absent", Quality.bad(Quality.Reason.ABSENT, "")),
                Map.entry("UnavailableOffline", Quality.bad(Quality.Reason.OFFLINE, "")),
                Map.entry("StandbyOffline", Quality.bad(Quality.Reason.OFFLINE, "")),
                Map.entry("Degraded", Quality.uncertain(Quality.Reason.DEGRADED, "")),
                Map.entry("Disabled", Quality.uncertain(Quality.Reason.DISABLED, "")),
                Map.entry("Starting", Quality.uncertain(Quality.Reason.TRANSITIONAL_STATE, "")),
                Map.entry("Updating", Quality.uncertain(Quality.Reason.TRANSITIONAL_STATE, "")),
                Map.entry("InTest", Quality.uncertain(Quality.Reason.TRANSITIONAL_STATE, "")),
                Map.entry("Quiesced", Quality.uncertain(Quality.Reason.TRANSITIONAL_STATE, "")),
                Map.entry("Deferring", Quality.uncertain(Quality.Reason.TRANSITIONAL_STATE, "")),
                Map.entry("Qualified", Quality.uncertain(Quality.Reason.TRANSITIONAL_STATE, "")),
                Map.entry("SomeFutureState", Quality.uncertain(Quality.Reason.UNKNOWN_STATE, "")));
        for (Map.Entry<String, Quality> row : expected.entrySet()) {
            TagValue value = extract("CDU_1/Secondary/Flow",
                    connector(row.getKey(), "OK", "{\"Reading\":1472}"));
            assertEquals(row.getValue().level(), value.quality().level(), row.getKey());
            assertEquals(row.getValue().reason(), value.quality().reason(), row.getKey());
            if (row.getValue().isBad()) {
                assertNull(value.value(), row.getKey() + " must not carry a number");
            } else {
                assertEquals(Double.valueOf(1472.0), value.asDouble(), row.getKey() + " keeps its value");
            }
        }
        // No Status at all is fine: many resources publish none.
        assertEquals(Quality.Level.GOOD, extract("CDU_1/Secondary/Flow",
                "{\"FlowLitersPerMinute\":{\"Reading\":1}}").quality().level());
    }

    @Test
    void statusTagStaysReadableWhenAbsent() throws Exception {
        TagValue state = extract("CDU_1/Secondary/Status/State",
                connector("Absent", "Critical", "null"));
        assertEquals("Absent", state.asString(),
                "the operator must see why everything else went bad");
        assertEquals(Quality.Level.GOOD, state.quality().level());
    }

    @Test
    void nullMissingAndTypelessReadings() throws Exception {
        assertEquals(Quality.Reason.NO_VALUE, extract("CDU_1/Secondary/Flow",
                connector("Enabled", "OK", "null")).quality().reason());
        assertEquals(Quality.Reason.NO_VALUE, extract("CDU_1/Secondary/Flow",
                connector("Enabled", "OK", "{\"Reading\":null}")).quality().reason());
        assertEquals(Quality.Reason.NO_VALUE, extract("CDU_1/Secondary/Flow",
                connector("Enabled", "OK", "{\"DataSourceUri\":\"/x\"}")).quality().reason());
        assertEquals(Quality.Reason.MISSING, extract("CDU_1/Secondary/Flow",
                "{\"Status\":{\"State\":\"Enabled\"}}").quality().reason());
        assertEquals(Quality.Reason.TYPE_MISMATCH, extract("CDU_1/Secondary/Flow",
                connector("Enabled", "OK", "{\"Reading\":\"fast\"}")).quality().reason());
        // Flat number tolerated defensively; no conformant service sends one.
        assertEquals(Double.valueOf(1472.0), extract("CDU_1/Secondary/Flow",
                connector("Enabled", "OK", "1472")).asDouble());
    }

    @Test
    void pollStatusMatrix() throws Exception {
        String body = connector("Enabled", "OK", "{\"Reading\":1472}");
        TagValue aging = extract("CDU_1/Secondary/Flow", body, PollStatus.AGING);
        assertEquals(Quality.Level.GOOD, aging.quality().level());
        assertEquals(Quality.Reason.AGING, aging.quality().reason());
        assertEquals(Double.valueOf(1472.0), aging.asDouble());
        assertEquals(ACQUIRED, aging.timestamp(), "aging data keeps its original timestamp");

        TagValue stale = extract("CDU_1/Secondary/Flow", body, PollStatus.STALE);
        assertEquals(Quality.Reason.STALE, stale.quality().reason());
        assertNull(stale.value(), "stale is absent, never a number wearing a fresh face");
        assertEquals(ACQUIRED, stale.timestamp());

        TagValue gone = extract("CDU_1/Secondary/Flow", body, PollStatus.GONE);
        assertEquals(Quality.Reason.GONE, gone.quality().reason());
        assertTrue(gone.quality().detail().contains("re-discovery"));

        TagValue failed = new ValueExtractor().extract(
                tree.tag("CDU_1/Secondary/Flow").orElseThrow(), null, PollStatus.FAILED,
                null, EVENT, "HTTP 401");
        assertEquals(Quality.Reason.NO_DATA, failed.quality().reason());
        assertTrue(failed.quality().detail().contains("401"));
        assertEquals(EVENT, failed.timestamp(), "never read: the fault itself is timestamped");
    }

    @Test
    void leakDetectorNeverReadsDryWhenBlind() throws Exception {
        String path = "CDU_1/LeakDetection/DripTray/LeakDetected";
        assertEquals(Boolean.FALSE, extract(path, detector("OK")).asBoolean());
        assertEquals(Boolean.TRUE, extract(path, detector("Warning")).asBoolean());
        assertEquals(Boolean.TRUE, extract(path, detector("Critical")).asBoolean());
        for (String blind : new String[]{"Absent", "Unavailable", "SomeFutureState"}) {
            TagValue value = extract(path, detector(blind));
            assertEquals(Quality.Level.BAD, value.quality().level(), blind);
            assertEquals(Quality.Reason.BLIND_DETECTOR, value.quality().reason(), blind);
            assertNull(value.value(), blind + " must never be false");
        }
        // The raw state beside it still says what the device said.
        TagValue raw = extract("CDU_1/LeakDetection/DripTray/DetectorState",
                detector("Unavailable"));
        assertEquals("Unavailable", raw.asString());
        assertEquals(Quality.Level.GOOD, raw.quality().level());
    }

    private static String detector(String state) {
        return "{\"Status\":{\"State\":\"Enabled\",\"Health\":\"OK\"},"
                + "\"DetectorState\":\"" + state + "\"}";
    }

    @Test
    void enumsLongsAndStaticFacts() throws Exception {
        assertEquals("Pair", extract("CDU_1/Secondary/Info/ConnectorType",
                "{\"CoolantConnectorType\":\"Pair\"}").asString());
        assertEquals(Long.valueOf(1_500_000L), extract("CDU_1/Info/CoolingCapacityWatts",
                "{\"CoolingCapacityWatts\":1500000}").asLong());
        assertEquals(Quality.Reason.TYPE_MISMATCH, extract("CDU_1/Info/CoolingCapacityWatts",
                "{\"CoolingCapacityWatts\":1.5}").quality().reason());
        assertEquals(TestCdu.CDU, extract("CDU_1/Diagnostics/ResourceUri", "{}").asString());
        assertEquals(Quality.Reason.GONE, extract("CDU_1/Diagnostics/ResourceUri", "{}",
                PollStatus.GONE).quality().reason(),
                "a gone resource does not keep reporting its URI with good quality");
    }

    @Test
    void deltaIsAsPublishedEvenWhenItDisagrees() throws Exception {
        // Supply 32, return 44, published delta 99: the tag says 99. Sign and
        // sanity are the device's statement; silently "fixing" it would hide
        // a broken controller behind a plausible trend.
        TagValue delta = extract("CDU_1/Secondary/DeltaTemperature",
                "{\"SupplyTemperatureCelsius\":{\"Reading\":32},"
                        + "\"ReturnTemperatureCelsius\":{\"Reading\":44},"
                        + "\"DeltaTemperatureCelsius\":{\"Reading\":99}}");
        assertEquals(Double.valueOf(99.0), delta.asDouble());
    }
}
