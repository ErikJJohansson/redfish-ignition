package org.redfishignition.simulator;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The published tree, excerpt shapes, and the session lifecycle. */
class TreeAndAuthTest {

    @Test
    void serviceRootIsPublicAndAdvertisesFeatures() throws Exception {
        try (CduSimulator sim = CduSimulator.start(SimClient.testConfig().build())) {
            SimClient client = new SimClient(sim);
            SimClient.Response root = client.get(Uris.ROOT);
            assertEquals(200, root.status());
            assertEquals("1.20.0", root.body().get("RedfishVersion").asText());
            assertEquals(Uris.THERMAL, root.body().get("ThermalEquipment").get("@odata.id").asText());
            assertEquals(Uris.SESSIONS,
                    root.body().get("Links").get("Sessions").get("@odata.id").asText());
            JsonNode features = root.body().get("ProtocolFeaturesSupported");
            assertTrue(features.get("ExpandQuery").get("Levels").asBoolean());
            assertEquals(4, features.get("ExpandQuery").get("MaxLevels").asInt());
            assertFalse(features.get("FilterQuery").asBoolean());
            assertEquals(401, client.get(Uris.UNIT).status(), "the tree itself needs auth");
            assertEquals(200, client.get("/redfish").status());
            assertEquals(200, client.get(Uris.ROOT + "/").status(), "trailing slash tolerated");
        }
    }

    @Test
    void fullTreeDiscoversByLinksAndExcerptsCarryDataSourceUri() throws Exception {
        try (CduSimulator sim = CduSimulator.start(SimClient.testConfig().build())) {
            SimClient client = new SimClient(sim);
            client.login();

            JsonNode unit = client.get(Uris.UNIT).body();
            assertEquals("CDU", unit.get("EquipmentType").asText());
            assertEquals(1500000, unit.get("CoolingCapacityWatts").asInt());
            assertEquals(25, unit.get("Coolant").get("AdditivePercent").asInt());
            assertEquals(Uris.CHASSIS,
                    unit.get("Links").get("Chassis").get(0).get("@odata.id").asText());

            JsonNode secondary = client.get(Uris.SECONDARY).body();
            assertEquals("Pair", secondary.get("CoolantConnectorType").asText());
            JsonNode supply = secondary.get("SupplyTemperatureCelsius");
            assertEquals(32.0, supply.get("Reading").asDouble(), 0.1);
            assertEquals(Uris.sensor("SecondarySupplyTemp"), supply.get("DataSourceUri").asText());
            // Excerpt and its Sensor agree; that is the client's dedupe key.
            JsonNode sensor = client.get(supply.get("DataSourceUri").asText()).body();
            assertEquals(supply.get("Reading").asDouble(), sensor.get("Reading").asDouble(), 0.001);
            assertEquals("Cel", sensor.get("ReadingUnits").asText());
            assertTrue(sensor.has("Thresholds"));

            // Flow and supply-temp loops active; the rest Disabled with setpoints.
            assertEquals("Automatic",
                    secondary.get("SupplyTemperatureControlCelsius").get("ControlMode").asText());
            assertEquals("Automatic",
                    secondary.get("FlowControlLitersPerMinute").get("ControlMode").asText());
            for (String disabled : new String[]{"DeltaPressureControlkPa",
                    "DeltaTemperatureControlCelsius", "ReturnTemperatureControlCelsius"}) {
                assertEquals("Disabled", secondary.get(disabled).get("ControlMode").asText(), disabled);
                assertTrue(secondary.get(disabled).has("SetPoint"), disabled);
                assertFalse(secondary.get(disabled).has("Reading"), disabled + " has no live reading");
            }

            JsonNode pumps = client.get(Uris.PUMPS).body();
            assertEquals(2, pumps.get("Members@odata.count").asInt());
            JsonNode spare = client.get(Uris.pump(2)).body();
            assertEquals("StandbySpare", spare.get("Status").get("State").asText());
            assertEquals("OK", spare.get("Status").get("Health").asText(),
                    "a standby pump is not a fault");
            JsonNode duty = client.get(Uris.pump(1)).body();
            assertTrue(duty.get("PumpSpeedPercent").get("SpeedRPM").asDouble() > 2000);

            assertEquals(28, client.get(Uris.FILTER).body()
                    .get("DeltaLiquidPressurekPa").get("Reading").asDouble(), 1);
            assertEquals(72, client.get(Uris.RESERVOIR).body()
                    .get("FluidLevelPercent").get("Reading").asDouble(), 0.5);
            assertEquals(20, client.get(Uris.SENSORS).body().get("Members@odata.count").asInt());
            assertTrue(client.get(Uris.CHASSIS_ENVIRONMENT).body()
                    .get("PowerWatts").get("Reading").asDouble() > 20000);
            assertEquals("ManagementController",
                    client.get(Uris.MANAGER).body().get("ManagerType").asText());
            assertEquals(600, client.get(Uris.SESSION_SERVICE).body().get("SessionTimeout").asInt());
            assertEquals(404, client.get(Uris.ROOT + "/Systems").status());
        }
    }

    @Test
    void thirdPumpIsASecondSpare() throws Exception {
        try (CduSimulator sim = CduSimulator.start(SimClient.testConfig().pumpCount(3).build())) {
            SimClient client = new SimClient(sim);
            client.login();
            assertEquals(3, client.get(Uris.PUMPS).body().get("Members@odata.count").asInt());
            assertEquals("StandbySpare",
                    client.get(Uris.pump(3)).body().get("Status").get("State").asText());
        }
    }

    @Test
    void readingsMoveWithSimulatedTime() throws Exception {
        try (CduSimulator sim = CduSimulator.start(SimClient.testConfig().build())) {
            SimClient client = new SimClient(sim);
            client.login();
            sim.setHeatLoadKw(700);
            sim.advance(Duration.ofMinutes(10));
            client.login(); // ten simulated minutes also expires the 600 s session
            JsonNode secondary = client.get(Uris.SECONDARY).body();
            assertEquals(700, secondary.get("HeatRemovedkW").get("Reading").asDouble(), 20);
            assertEquals(32.0, secondary.get("SupplyTemperatureCelsius").get("Reading").asDouble(), 0.3);
            assertTrue(secondary.get("ReturnTemperatureCelsius").get("Reading").asDouble() < 40.0);
        }
    }

    @Test
    void sessionLifecycle() throws Exception {
        try (CduSimulator sim = CduSimulator.start(SimClient.testConfig().build())) {
            SimClient client = new SimClient(sim);
            SimClient.Response bad = client.post(Uris.SESSIONS,
                    "{\"UserName\":\"operator\",\"Password\":\"wrong\"}");
            assertEquals(401, bad.status());
            assertTrue(bad.body().has("error"));

            SimClient.Response created = client.post(Uris.SESSIONS,
                    "{\"UserName\":\"operator\",\"Password\":\"sim-password\"}");
            assertEquals(201, created.status());
            assertNotNull(created.header("X-Auth-Token"));
            assertEquals(Uris.session("1"), created.header("Location"));
            assertFalse(created.body().toString().contains(created.header("X-Auth-Token")),
                    "token travels in the header, not the body");
            client.useToken(created.header("X-Auth-Token"));

            assertEquals(1, client.get(Uris.SESSIONS).body().get("Members@odata.count").asInt());
            assertEquals(200, client.get(Uris.session("1")).status());
            assertEquals(204, client.delete(Uris.session("1")).status());
            assertEquals(401, client.get(Uris.UNIT).status(), "deleted session is dead");
        }
    }

    @Test
    void sessionExpiresOnTheSimulatedClock() throws Exception {
        try (CduSimulator sim = CduSimulator.start(
                SimClient.testConfig().sessionTtl(Duration.ofMinutes(10)).build())) {
            SimClient client = new SimClient(sim);
            client.login();
            sim.advance(Duration.ofMinutes(9));
            assertEquals(200, client.get(Uris.UNIT).status());
            sim.advance(Duration.ofMinutes(2));
            assertEquals(401, client.get(Uris.UNIT).status(), "TTL passed, no wall-clock sleep needed");
            client.login();
            assertEquals(200, client.get(Uris.UNIT).status(), "re-auth works");
        }
    }

    @Test
    void basicAuthOnlyWhenConfigured() throws Exception {
        try (CduSimulator sim = CduSimulator.start(SimClient.testConfig().build())) {
            assertEquals(401, new SimClient(sim)
                    .getWithBasic(Uris.UNIT, "operator", "sim-password").status());
        }
        try (CduSimulator sim = CduSimulator.start(
                SimClient.testConfig().basicAuthEnabled(true).build())) {
            SimClient client = new SimClient(sim);
            assertEquals(200, client.getWithBasic(Uris.UNIT, "operator", "sim-password").status());
            assertEquals(401, client.getWithBasic(Uris.UNIT, "operator", "nope").status());
        }
    }

    @Test
    void setpointPatchIsRangeCheckedAndMovesPhysics() throws Exception {
        try (CduSimulator sim = CduSimulator.start(SimClient.testConfig().build())) {
            SimClient client = new SimClient(sim);
            client.login();
            SimClient.Response ok = client.patch(Uris.SECONDARY,
                    "{\"SupplyTemperatureControlCelsius\":{\"SetPoint\":28.0}}");
            assertEquals(200, ok.status());
            assertEquals(28.0, ok.body().get("SupplyTemperatureControlCelsius")
                    .get("SetPoint").asDouble(), 0.001);
            sim.advance(Duration.ofMinutes(15));
            client.login(); // the session expired with the simulated clock
            assertEquals(28.0, client.get(Uris.SECONDARY).body()
                    .get("SupplyTemperatureCelsius").get("Reading").asDouble(), 0.2);

            assertEquals(400, client.patch(Uris.SECONDARY,
                    "{\"SupplyTemperatureControlCelsius\":{\"SetPoint\":60}}").status(),
                    "outside AllowableMax");
            assertEquals(400, client.patch(Uris.SECONDARY,
                    "{\"FlowLitersPerMinute\":{\"Reading\":10}}").status(),
                    "readings are not writable");
            assertEquals(501, client.post(Uris.pump(1) + "/Actions/Pump.SetMode",
                    "{\"Mode\":\"Disabled\"}").status(), "actions are not simulated");
        }
    }
}
