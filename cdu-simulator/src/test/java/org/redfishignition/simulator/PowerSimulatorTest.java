package org.redfishignition.simulator;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The power simulator held to its own accounting: outlets sum to branches,
 * branches plus controller to mains, energy integrates the watts that were
 * published, a tripped breaker kills its branch honestly, and an ATS has a
 * real dead interval between sources. Switching stays refused over Redfish.
 */
class PowerSimulatorTest {

    private static final String PDU = "/redfish/v1/PowerEquipment/RackPDUs/1";
    private static final String ATS = "/redfish/v1/PowerEquipment/TransferSwitches/1";

    private static PowerSimulatorConfig.Builder config() {
        return PowerSimulatorConfig.builder().clock(new ManualClock()).sessionTtl(Duration.ofDays(30));
    }

    private static double reading(JsonNode node, String property) {
        return node.get(property).get("Reading").asDouble();
    }

    private static List<JsonNode> members(SimClient c, String collection) throws Exception {
        List<JsonNode> out = new ArrayList<>();
        for (JsonNode m : c.get(collection).body().get("Members")) {
            out.add(c.get(m.get("@odata.id").asText()).body());
        }
        return out;
    }

    @Test
    void pduTreeAndAccountingClose() throws Exception {
        try (PowerSimulator sim = PowerSimulator.start(config().build())) {
            SimClient c = new SimClient(sim);
            assertEquals(401, c.get(PDU).status(), "auth required");
            c.login();
            JsonNode root = c.get("/redfish/v1").body();
            assertEquals("/redfish/v1/PowerEquipment",
                    root.get("PowerEquipment").get("@odata.id").asText());
            JsonNode unit = c.get(PDU).body();
            assertEquals("RackPDU", unit.get("EquipmentType").asText());
            assertEquals("OK", unit.get("Status").get("Health").asText());

            List<JsonNode> outlets = members(c, PDU + "/Outlets");
            List<JsonNode> branches = members(c, PDU + "/Branches");
            assertEquals(36, outlets.size());
            assertEquals(6, branches.size());
            JsonNode mains = c.get(PDU + "/Mains/AC1").body();
            JsonNode metrics = c.get(PDU + "/Metrics").body();

            double outletWatts = outlets.stream().mapToDouble(o -> reading(o, "PowerWatts")).sum();
            double branchWatts = branches.stream().mapToDouble(b -> reading(b, "PowerWatts")).sum();
            assertEquals(outletWatts, branchWatts, 1.0, "branches are the sum of their outlets");
            assertEquals(outletWatts + 18.0, reading(mains, "PowerWatts"), 1.0,
                    "mains = outlets + 18 W controller");
            assertEquals(reading(mains, "PowerWatts"), reading(metrics, "PowerWatts"), 0.1);
            assertTrue(outletWatts > 8000 && outletWatts < 18000,
                    "plausible rack load, got " + outletWatts);

            double outletKwh = outlets.stream().mapToDouble(o -> reading(o, "EnergykWh")).sum();
            double branchKwh = branches.stream().mapToDouble(b -> reading(b, "EnergykWh")).sum();
            assertEquals(outletKwh, branchKwh, 0.05);
            assertTrue(reading(mains, "EnergykWh") > outletKwh, "controller energy on top");

            // Per-phase: currents, L-N and L-L volts, phase watts sum to total.
            JsonNode currents = mains.get("PolyPhaseCurrentAmps");
            JsonNode voltages = mains.get("PolyPhaseVoltage");
            double phaseWatts = 0;
            for (int i = 1; i <= 3; i++) {
                double amps = currents.get("Line" + i).get("Reading").asDouble();
                assertTrue(amps > 5 && amps < 32, "phase current inside 32 A: " + amps);
                double ln = voltages.get("Line" + i + "ToNeutral").get("Reading").asDouble();
                assertTrue(ln > 225 && ln < 235, "L-N volts: " + ln);
                phaseWatts += mains.get("PolyPhasePowerWatts")
                        .get("Line" + i + "ToNeutral").get("Reading").asDouble();
            }
            assertEquals(reading(mains, "PowerWatts"), phaseWatts, 1.0);
            double ll = voltages.get("Line1ToLine2").get("Reading").asDouble();
            assertTrue(ll > 390 && ll < 410, "L-L volts: " + ll);

            // One outlet, checked electrically: I = P / (V * PF).
            JsonNode o1 = outlets.get(0);
            assertEquals(reading(o1, "PowerWatts")
                            / (reading(o1, "Voltage") * o1.get("PowerWatts").get("PowerFactor").asDouble()),
                    reading(o1, "CurrentAmps"), 0.02);
            assertEquals(PDU + "/Branches/CB1",
                    o1.get("Links").get("BranchCircuit").get("@odata.id").asText());
            // Empty outlets exist and read zero, not absent.
            assertEquals(0.0, reading(outlets.get(6), "PowerWatts"), 0.001);
            assertEquals("On", outlets.get(6).get("PowerState").asText());

            List<JsonNode> groups = members(c, PDU + "/OutletGroups");
            assertEquals(2, groups.size());
            assertEquals(outletWatts,
                    groups.stream().mapToDouble(g -> reading(g, "PowerWatts")).sum(), 1.0);
            // Environmental sensors are resources; electrical ones are not, by default.
            assertEquals(3, c.get("/redfish/v1/Chassis/PDU1/Sensors").body()
                    .get("Members@odata.count").asInt());
            assertFalse(outlets.get(0).get("PowerWatts").has("DataSourceUri"));
        }
    }

    @Test
    void loadsVaryAndEnergyIntegratesPublishedWatts() throws Exception {
        try (PowerSimulator sim = PowerSimulator.start(config().build())) {
            SimClient c = new SimClient(sim);
            c.login();
            double before = reading(c.get(PDU + "/Outlets/1").body(), "PowerWatts");
            sim.advance(Duration.ofMinutes(7));
            double after = reading(c.get(PDU + "/Outlets/1").body(), "PowerWatts");
            assertTrue(Math.abs(after - before) > 1.0, "load moves: " + before + " -> " + after);

            for (int i = 1; i <= 36; i++) {
                sim.setOutletWatts(i, 500.0);
            }
            double kwh0 = reading(c.get(PDU + "/Metrics").body(), "EnergykWh");
            double outlet0 = reading(c.get(PDU + "/Outlets/1").body(), "EnergykWh");
            sim.advance(Duration.ofHours(2));
            double kwh1 = reading(c.get(PDU + "/Metrics").body(), "EnergykWh");
            double outlet1 = reading(c.get(PDU + "/Outlets/1").body(), "EnergykWh");
            assertEquals(1.0, outlet1 - outlet0, 0.002, "500 W for 2 h is 1 kWh");
            assertEquals((36 * 500.0 + 18.0) * 2 / 1000.0, kwh1 - kwh0, 0.01);
        }
    }

    @Test
    void breakerTripKillsBranchHonestly() throws Exception {
        try (PowerSimulator sim = PowerSimulator.start(config().build())) {
            SimClient c = new SimClient(sim);
            c.login();
            double total0 = reading(c.get(PDU + "/Metrics").body(), "PowerWatts");
            double branch0 = reading(c.get(PDU + "/Branches/CB2").body(), "PowerWatts");
            sim.tripBreaker("CB2");
            JsonNode branch = c.get(PDU + "/Branches/CB2").body();
            assertEquals("Tripped", branch.get("BreakerState").asText());
            assertEquals("Critical", branch.get("Status").get("Health").asText());
            assertEquals(0.0, reading(branch, "PowerWatts"), 0.001);
            assertEquals(0.0, reading(branch, "Voltage"), 0.001);
            JsonNode outlet = c.get(PDU + "/Outlets/7").body(); // first outlet on CB2
            assertEquals("Off", outlet.get("PowerState").asText());
            assertFalse(outlet.get("PowerEnabled").asBoolean());
            assertEquals(0.0, reading(outlet, "CurrentAmps"), 0.001);
            assertEquals(total0 - branch0, reading(c.get(PDU + "/Metrics").body(), "PowerWatts"), 1.0);
            JsonNode unit = c.get(PDU).body();
            assertEquals("Critical", unit.get("Status").get("Health").asText());
            assertTrue(unit.get("Status").get("Conditions").toString().contains("CB2"));
            // Energy on the dead branch stops; a live branch keeps counting.
            double dead0 = reading(branch, "EnergykWh");
            double live0 = reading(c.get(PDU + "/Branches/CB1").body(), "EnergykWh");
            sim.advance(Duration.ofHours(1));
            assertEquals(dead0, reading(c.get(PDU + "/Branches/CB2").body(), "EnergykWh"), 0.001);
            assertTrue(reading(c.get(PDU + "/Branches/CB1").body(), "EnergykWh") > live0);
            sim.resetBreaker("CB2");
            assertEquals("Normal", c.get(PDU + "/Branches/CB2").body().get("BreakerState").asText());
            assertTrue(reading(c.get(PDU + "/Branches/CB2").body(), "PowerWatts") > 0);
        }
    }

    @Test
    void overcurrentWarnsThenTrips() throws Exception {
        try (PowerSimulator sim = PowerSimulator.start(config().build())) {
            SimClient c = new SimClient(sim);
            c.login();
            sim.setBranchLoadPercent("CB1", 95);
            JsonNode branch = c.get(PDU + "/Branches/CB1").body();
            assertEquals("Normal", branch.get("BreakerState").asText());
            assertEquals("Warning", branch.get("Status").get("Health").asText());
            assertEquals(95.0, reading(branch, "PowerLoadPercent"), 3.0);
            sim.setBranchLoadPercent("CB1", 150);
            branch = c.get(PDU + "/Branches/CB1").body();
            assertEquals("Tripped", branch.get("BreakerState").asText(),
                    "150% of a 20 A breaker does not stay on");
            assertEquals(0.0, reading(branch, "CurrentAmps"), 0.001);
        }
    }

    @Test
    void redfishSwitchingRefusedRelayIsSimOnly() throws Exception {
        try (PowerSimulator sim = PowerSimulator.start(config().build())) {
            SimClient c = new SimClient(sim);
            c.login();
            assertEquals(501, c.post(PDU + "/Outlets/1/Actions/Outlet.PowerControl",
                    "{\"PowerState\":\"Off\"}").status());
            assertEquals(501, c.post(PDU + "/Branches/CB1/Actions/Circuit.BreakerControl",
                    "{\"PowerState\":\"On\"}").status());
            assertEquals(405, c.patch(PDU + "/Outlets/1", "{\"PowerState\":\"Off\"}").status());
            assertEquals("On", c.get(PDU + "/Outlets/1").body().get("PowerState").asText(),
                    "refused writes changed nothing");
            sim.setOutletRelay(1, false);
            JsonNode outlet = c.get(PDU + "/Outlets/1").body();
            assertEquals("Off", outlet.get("PowerState").asText());
            assertTrue(outlet.get("PowerEnabled").asBoolean(), "can be powered, relay is off");
            assertEquals(0.0, reading(outlet, "PowerWatts"), 0.001);
        }
    }

    @Test
    void perPhaseMainsAndSensorExplosionShapes() throws Exception {
        try (PowerSimulator sim = PowerSimulator.start(config()
                .mainsLayout(PowerSimulatorConfig.MainsLayout.PER_PHASE).build())) {
            SimClient c = new SimClient(sim);
            c.login();
            List<JsonNode> mains = members(c, PDU + "/Mains");
            assertEquals(3, mains.size());
            assertEquals("Line1ToNeutral", mains.get(0).get("ElectricalContext").asText());
            double sum = mains.stream().mapToDouble(m -> reading(m, "PowerWatts")).sum();
            assertEquals(reading(c.get(PDU + "/Metrics").body(), "PowerWatts"), sum, 1.0);
        }
        try (PowerSimulator sim = PowerSimulator.start(config().sensorResources(true).build())) {
            SimClient c = new SimClient(sim);
            c.login();
            int sensors = c.get("/redfish/v1/Chassis/PDU1/Sensors").body()
                    .get("Members@odata.count").asInt();
            assertEquals(3 + 36 * 3 + 6 * 3 + 2, sensors, "env + outlet/branch/total readings");
            JsonNode outlet = c.get(PDU + "/Outlets/1").body();
            String dsu = outlet.get("PowerWatts").get("DataSourceUri").asText();
            JsonNode sensor = c.get(dsu).body();
            assertEquals("Power", sensor.get("ReadingType").asText());
            assertEquals(reading(outlet, "PowerWatts"), sensor.get("Reading").asDouble(), 0.1,
                    "same number inline and as a resource — polling both is waste a count can catch");
        }
    }

    @Test
    void atsTransferDeadTimeAndRetransfer() throws Exception {
        try (PowerSimulator sim = PowerSimulator.start(
                config().kind(PowerSimulatorConfig.Kind.RACK_ATS).build())) {
            SimClient c = new SimClient(sim);
            c.login();
            JsonNode unit = c.get(ATS).body();
            assertEquals("AutomaticTransferSwitch", unit.get("EquipmentType").asText());
            assertEquals("SourceA", unit.get("TransferConfiguration").get("ActiveMainsId").asText());
            assertEquals(12, c.get(ATS + "/Outlets").body().get("Members@odata.count").asInt());
            assertEquals("StandbySpare",
                    c.get(ATS + "/Mains/SourceB").body().get("Status").get("State").asText());
            double load = reading(c.get(ATS + "/Metrics").body(), "PowerWatts");
            assertTrue(load > 1000, "ATS carries a load: " + load);

            sim.setSourcePresent("SourceA", false);
            sim.advance(Duration.ofMillis(50)); // inside the 100 ms dead time
            JsonNode during = c.get(ATS).body();
            assertTrue(during.get("TransferConfiguration").get("ActiveMainsId").isNull(),
                    "no source is active mid-transfer");
            assertEquals(0.0, reading(c.get(ATS + "/Outlets/1").body(), "Voltage"), 0.001);
            assertEquals(0.0, reading(c.get(ATS + "/Metrics").body(), "PowerWatts"), 0.001);

            sim.advance(Duration.ofMillis(100));
            assertEquals("SourceB", c.get(ATS).body().get("TransferConfiguration")
                    .get("ActiveMainsId").asText());
            assertEquals(1, sim.transferCount());
            assertTrue(reading(c.get(ATS + "/Metrics").body(), "PowerWatts") > 1000);
            assertEquals("Warning", c.get(ATS).body().get("Status").get("Health").asText(),
                    "on the spare source is degraded, not OK");
            assertEquals(0.0, reading(c.get(ATS + "/Mains/SourceA").body(), "Voltage"), 0.001);
            assertTrue(reading(c.get(ATS + "/Mains/SourceB").body(), "CurrentAmps") > 0);

            // Preferred returns: no instant bounce-back, retransfer after the delay.
            sim.setSourcePresent("SourceA", true);
            sim.advance(Duration.ofSeconds(10));
            assertEquals("SourceB", sim.activeSourceId());
            sim.advance(Duration.ofSeconds(25));
            assertEquals("SourceA", sim.activeSourceId(), "retransferred after 30 s + dead time");
            assertEquals(2, sim.transferCount());
            assertEquals("OK", c.get(ATS).body().get("Status").get("Health").asText());
        }
    }

    @Test
    void atsTotalLossAndInhibitedTransferAreHonest() throws Exception {
        try (PowerSimulator sim = PowerSimulator.start(
                config().kind(PowerSimulatorConfig.Kind.RACK_ATS).build())) {
            SimClient c = new SimClient(sim);
            c.login();
            sim.setAutoTransferEnabled(false);
            sim.setSourcePresent("SourceA", false);
            sim.advance(Duration.ofSeconds(5));
            assertEquals(0.0, reading(c.get(ATS + "/Metrics").body(), "PowerWatts"), 0.001,
                    "auto-transfer off means the load stays down");
            assertEquals("Critical", c.get(ATS).body().get("Status").get("Health").asText());
            sim.resetFaults();
            sim.advance(Duration.ofSeconds(1));
            assertTrue(reading(c.get(ATS + "/Metrics").body(), "PowerWatts") > 0,
                    "reset brings a source back through the state machine");
            sim.setSourcePresent("SourceA", false);
            sim.setSourcePresent("SourceB", false);
            sim.advance(Duration.ofSeconds(5));
            assertEquals("Critical", c.get(ATS).body().get("Status").get("Health").asText());
            assertEquals(0.0, reading(c.get(ATS + "/Outlets/1").body(), "Voltage"), 0.001);
        }
    }

    @Test
    void expandFlavoursSessionsAndEnvFaults() throws Exception {
        try (PowerSimulator sim = PowerSimulator.start(config().build())) {
            SimClient c = new SimClient(sim);
            c.login();
            JsonNode expanded = c.get(PDU + "/Outlets", "$expand=.").body();
            assertTrue(expanded.get("Members").get(0).has("PowerWatts"),
                    "expand inlines 36 outlets into one GET");
            assertEquals(36, expanded.get("Members").size());
            sim.setExpandMode(ExpandMode.SILENTLY_IGNORED);
            JsonNode ignored = c.get(PDU + "/Outlets", "$expand=.").body();
            assertFalse(ignored.get("Members").get(0).has("PowerWatts"));
            sim.setExpandMode(ExpandMode.NOT_SUPPORTED_501);
            assertEquals(501, c.get(PDU + "/Outlets", "$expand=.").status());
            sim.setExpandMode(ExpandMode.SUPPORTED);

            sim.setSensorNull("InletTemperature", true);
            JsonNode env = c.get("/redfish/v1/Chassis/PDU1/EnvironmentMetrics").body();
            assertTrue(env.get("TemperatureCelsius").get("Reading").isNull());
            assertEquals("Warning", c.get(PDU).body().get("Status").get("Health").asText());
            sim.setSensorAbsent("InletHumidity", true);
            assertEquals("Absent", c.get("/redfish/v1/Chassis/PDU1/Sensors/InletHumidity")
                    .body().get("Status").get("State").asText());
            sim.resetFaults();

            long before = sim.requests().total();
            assertTrue(before > 0 && sim.requests().count(PDU + "/Outlets") >= 3);
            sim.expireAllSessions();
            assertEquals(401, c.get(PDU).status(), "wiped session table");
            c.login();
            assertEquals(200, c.get(PDU).status());
        }
    }

    @Test
    void voltageSagRaisesConstantPowerCurrent() throws Exception {
        try (PowerSimulator sim = PowerSimulator.start(config().build())) {
            SimClient c = new SimClient(sim);
            c.login();
            sim.setOutletWatts(1, 1000.0);
            double amps0 = reading(c.get(PDU + "/Outlets/1").body(), "CurrentAmps");
            sim.setSourceVoltageFactor("AC1", 0.9);
            JsonNode outlet = c.get(PDU + "/Outlets/1").body();
            assertEquals(1000.0, reading(outlet, "PowerWatts"), 0.1, "PSU holds power");
            assertTrue(reading(outlet, "CurrentAmps") > amps0 * 1.08, "current rises into a sag");
            assertTrue(reading(outlet, "Voltage") < 215);
        }
    }

    @Test
    void controlHarnessDrivesFaultsOffTheRedfishPort() throws Exception {
        try (PowerSimulator sim = PowerSimulator.start(config()
                .kind(PowerSimulatorConfig.Kind.RACK_ATS).enableControl(0).build())) {
            SimClient c = new SimClient(sim);
            c.login();
            HttpClient http = HttpClient.newHttpClient();
            String base = sim.controlBaseUri().toString();
            long redfishBefore = sim.requests().total();
            HttpResponse<String> trip = http.send(HttpRequest.newBuilder(
                    URI.create(base + "/control/breaker-trip/CB1"))
                    .POST(HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, trip.statusCode());
            assertTrue(trip.body().contains("\"CB1\":\"Tripped\""), trip.body());
            assertEquals(redfishBefore, sim.requests().total(),
                    "control traffic never pollutes the Redfish log");
            assertEquals("Tripped", c.get(ATS + "/Branches/CB1").body().get("BreakerState").asText());
            http.send(HttpRequest.newBuilder(URI.create(base + "/control/reset"))
                    .POST(HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals("Normal", c.get(ATS + "/Branches/CB1").body().get("BreakerState").asText());
            HttpResponse<String> loss = http.send(HttpRequest.newBuilder(
                    URI.create(base + "/control/source-loss/SourceA"))
                    .POST(HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, loss.statusCode());
            sim.advance(Duration.ofSeconds(1));
            assertEquals("SourceB", sim.activeSourceId());
            http.send(HttpRequest.newBuilder(URI.create(base + "/control/sessions/wipe"))
                    .POST(HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(401, c.get(ATS).status());
        }
    }

    @Test
    void latencyAndInjectedErrors() throws Exception {
        try (PowerSimulator sim = PowerSimulator.start(config().build())) {
            SimClient c = new SimClient(sim);
            c.login();
            sim.setError(PDU + "/Metrics", 500);
            assertEquals(500, c.get(PDU + "/Metrics").status());
            sim.clearError(PDU + "/Metrics");
            sim.failNext(PDU + "/Metrics", 1, 503);
            assertEquals(503, c.get(PDU + "/Metrics").status());
            assertEquals(200, c.get(PDU + "/Metrics").status());
            sim.setLatency(Duration.ofMillis(120));
            long start = System.nanoTime();
            c.get(PDU);
            assertTrue((System.nanoTime() - start) / 1_000_000 >= 100, "latency is real wall time");
            sim.resetFaults();
        }
    }

    @Test
    void httpsWithSelfSignedKeystore(@org.junit.jupiter.api.io.TempDir java.nio.file.Path temp)
            throws Exception {
        java.nio.file.Path keytool = java.nio.file.Path.of(
                System.getProperty("java.home"), "bin", "keytool");
        org.junit.jupiter.api.Assumptions.assumeTrue(java.nio.file.Files.isExecutable(keytool));
        java.nio.file.Path keystore = temp.resolve("power-keystore");
        Process process = new ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", "pdu",
                "-keyalg", "RSA", "-keysize", "2048", "-validity", "30",
                "-dname", "CN=127.0.0.1", "-ext", "SAN=IP:127.0.0.1",
                "-keystore", keystore.toString(), "-storetype", "PKCS12",
                "-storepass", "sim-test-only").redirectErrorStream(true).start();
        process.getInputStream().readAllBytes();
        assertEquals(0, process.waitFor());
        try (PowerSimulator sim = PowerSimulator.start(
                config().tls(keystore, "sim-test-only".toCharArray()).build())) {
            assertTrue(sim.baseUri().toString().startsWith("https://"));
            javax.net.ssl.TrustManager[] trustAll = {new javax.net.ssl.X509TrustManager() {
                public void checkClientTrusted(java.security.cert.X509Certificate[] c, String a) { }
                public void checkServerTrusted(java.security.cert.X509Certificate[] c, String a) { }
                public java.security.cert.X509Certificate[] getAcceptedIssuers() {
                    return new java.security.cert.X509Certificate[0];
                }
            }};
            javax.net.ssl.SSLContext context = javax.net.ssl.SSLContext.getInstance("TLS");
            context.init(null, trustAll, null);
            SimClient c = new SimClient(sim.baseUri(), HttpClient.newBuilder()
                    .sslContext(context).connectTimeout(Duration.ofSeconds(5)).build());
            c.login();
            assertEquals("RackPDU", c.get(PDU).body().get("EquipmentType").asText());
        }
    }
}
