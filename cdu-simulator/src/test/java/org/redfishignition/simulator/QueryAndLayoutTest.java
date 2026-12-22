package org.redfishignition.simulator;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** $expand in its honest and dishonest flavours, only/excerpt/$select, tree layouts. */
class QueryAndLayoutTest {

    @Test
    void expandInlinesCollectionMembers() throws Exception {
        try (CduSimulator sim = CduSimulator.start(SimClient.testConfig().build())) {
            SimClient client = new SimClient(sim);
            client.login();

            JsonNode plain = client.get(Uris.PUMPS).body();
            assertFalse(plain.get("Members").get(0).has("PumpSpeedPercent"), "links only");

            JsonNode dot = client.get(Uris.PUMPS, "%24expand=.").body();
            assertTrue(dot.get("Members").get(0).has("PumpSpeedPercent"),
                    "$expand=. inlines members");

            JsonNode levels = client.get(Uris.PUMPS, "%24expand=.($levels=1)").body();
            assertTrue(levels.get("Members").get(0).has("PumpSpeedPercent"));

            // Two levels from the unit reaches connectors through collections.
            JsonNode deep = client.get(Uris.UNIT, "%24expand=.($levels=2)").body();
            assertTrue(deep.get("SecondaryCoolantConnectors").get("Members").get(0)
                    .has("FlowLitersPerMinute"));
            assertFalse(deep.get("Links").get("Chassis").get(0).has("Sensors"),
                    "'.' does not expand Links");

            JsonNode links = client.get(Uris.UNIT, "%24expand=~($levels=1)").body();
            assertTrue(links.get("Links").get("Chassis").get(0).has("Sensors"),
                    "'~' expands Links");
            assertFalse(links.get("Pumps").has("Members"), "'~' expands only Links");

            assertEquals(400, client.get(Uris.PUMPS, "%24expand=banana").status());
        }
    }

    @Test
    void expandRefusedWith501WhenUnsupported() throws Exception {
        try (CduSimulator sim = CduSimulator.start(SimClient.testConfig()
                .expandMode(ExpandMode.NOT_SUPPORTED_501).build())) {
            SimClient client = new SimClient(sim);
            assertFalse(client.get(Uris.ROOT).body()
                    .get("ProtocolFeaturesSupported").has("ExpandQuery"), "not advertised");
            client.login();
            assertEquals(501, client.get(Uris.PUMPS, "%24expand=.").status());
            assertEquals(200, client.get(Uris.PUMPS).status(), "plain GETs still work");
        }
    }

    @Test
    void expandSilentlyIgnoredLiesInTheAdvert() throws Exception {
        try (CduSimulator sim = CduSimulator.start(SimClient.testConfig()
                .expandMode(ExpandMode.SILENTLY_IGNORED).build())) {
            SimClient client = new SimClient(sim);
            assertTrue(client.get(Uris.ROOT).body()
                    .get("ProtocolFeaturesSupported").has("ExpandQuery"),
                    "advertised, the liar");
            client.login();
            SimClient.Response response = client.get(Uris.PUMPS, "%24expand=.($levels=1)");
            assertEquals(200, response.status());
            assertFalse(response.body().get("Members").get(0).has("PumpSpeedPercent"),
                    "200 with unexpanded links: client must verify, not trust");
        }
    }

    @Test
    void onlyExcerptSelectAndUnsupportedQueries() throws Exception {
        try (CduSimulator sim = CduSimulator.start(SimClient.testConfig().build())) {
            SimClient client = new SimClient(sim);
            client.login();

            JsonNode only = client.get(Uris.SECONDARY_CONNECTORS, "only").body();
            assertEquals(Uris.SECONDARY, only.get("@odata.id").asText());
            assertEquals(400, client.get(Uris.PUMPS, "only").status(),
                    "two pumps is not 'only'");

            JsonNode excerpt = client.get(Uris.SECONDARY, "excerpt").body();
            assertTrue(excerpt.has("FlowLitersPerMinute"));
            assertTrue(excerpt.has("SupplyTemperatureControlCelsius"));
            assertFalse(excerpt.has("RatedPressurekPa"), "flat inventory stripped");
            assertFalse(excerpt.has("Coolant"));

            JsonNode select = client.get(Uris.SECONDARY,
                    "%24select=FlowLitersPerMinute,Status").body();
            assertTrue(select.has("FlowLitersPerMinute"));
            assertTrue(select.has("Status"));
            assertTrue(select.has("@odata.id"));
            assertFalse(select.has("HeatRemovedkW"));

            assertEquals(501, client.get(Uris.SENSORS, "%24filter=Reading%20gt%2010").status());
            assertEquals(501, client.get(Uris.SENSORS, "%24top=5").status());
        }
    }

    @Test
    void currentLayoutDetectorsUnderChassisWithGroupsRollup() throws Exception {
        try (CduSimulator sim = CduSimulator.start(SimClient.testConfig().build())) {
            SimClient client = new SimClient(sim);
            client.login();
            assertTrue(client.get(Uris.CHASSIS).body().has("LeakDetectors"));
            JsonNode leak = client.get(Uris.LEAK_DETECTION).body();
            assertTrue(leak.has("LeakDetectorGroups"));
            assertFalse(leak.has("LeakDetectors"));
            assertEquals(Uris.LEAK_DETECTORS + "/DripTray", leak.get("LeakDetectorGroups")
                    .get(0).get("Detectors").get(0).get("DataSourceUri").asText());
            assertEquals(200, client.get(Uris.LEAK_DETECTORS + "/Overflow").status());
            assertEquals(404, client.get(Uris.LEAK_DETECTORS_OLD).status());
        }
    }

    @Test
    void pre2024LayoutDetectorsUnderLeakDetection() throws Exception {
        try (CduSimulator sim = CduSimulator.start(
                SimClient.testConfig().layout(Layout.PRE_2024_4).build())) {
            SimClient client = new SimClient(sim);
            client.login();
            assertFalse(client.get(Uris.CHASSIS).body().has("LeakDetectors"));
            JsonNode leak = client.get(Uris.LEAK_DETECTION).body();
            assertFalse(leak.has("LeakDetectorGroups"), "no rollup on old firmware");
            assertEquals(Uris.LEAK_DETECTORS_OLD, leak.get("LeakDetectors").get("@odata.id").asText());
            assertEquals(2, client.get(Uris.LEAK_DETECTORS_OLD).body()
                    .get("Members@odata.count").asInt());
            assertEquals("OK", client.get(Uris.LEAK_DETECTORS_OLD + "/DripTray").body()
                    .get("DetectorState").asText());
            assertEquals(404, client.get(Uris.LEAK_DETECTORS).status());

            // Faults still land in the old location.
            sim.triggerLeak("DripTray");
            assertEquals("Critical", client.get(Uris.LEAK_DETECTORS_OLD + "/DripTray").body()
                    .get("DetectorState").asText());
        }
    }

    @Test
    void chassisOnlyLayoutHasNoThermalEquipment() throws Exception {
        try (CduSimulator sim = CduSimulator.start(
                SimClient.testConfig().layout(Layout.CHASSIS_ONLY).build())) {
            SimClient client = new SimClient(sim);
            assertFalse(client.get(Uris.ROOT).body().has("ThermalEquipment"));
            client.login();
            assertEquals(404, client.get(Uris.THERMAL).status());
            assertEquals(404, client.get(Uris.UNIT).status());
            assertEquals(20, client.get(Uris.SENSORS).body().get("Members@odata.count").asInt(),
                    "sensors are all such firmware offers");
            assertFalse(client.get(Uris.CHASSIS).body().get("Links").has("CoolingUnits"));
            assertEquals(200, client.get(Uris.LEAK_DETECTORS + "/DripTray").status());
        }
    }

    @Test
    void layoutCanSwitchMidRunLikeAFirmwareUpdate() throws Exception {
        try (CduSimulator sim = CduSimulator.start(
                SimClient.testConfig().layout(Layout.PRE_2024_4).build())) {
            SimClient client = new SimClient(sim);
            client.login();
            assertEquals(404, client.get(Uris.LEAK_DETECTORS).status());
            sim.setLayout(Layout.CURRENT);
            assertEquals(200, client.get(Uris.LEAK_DETECTORS).status());
            assertEquals(404, client.get(Uris.LEAK_DETECTORS_OLD).status());
        }
    }
}
