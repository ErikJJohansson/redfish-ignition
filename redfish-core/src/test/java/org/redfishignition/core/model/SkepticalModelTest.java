package org.redfishignition.core.model;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.redfishignition.core.poll.PollStatus;
import org.redfishignition.core.testutil.Fixtures;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Skeptical pass, Dec 2026: defects a friendly simulator never produces. */
class SkepticalModelTest {

    private static final Instant NOW = Instant.parse("2026-12-21T00:00:00Z");

    private TagValue extract(BrowseTree tree, String path, String json) throws Exception {
        return new ValueExtractor().extract(tree.tag(path).orElseThrow(),
                Fixtures.mapper().readTree(json), PollStatus.GOOD, NOW, NOW, null);
    }

    @Test
    void infiniteReadingAndDegradedDetectorAreNotGood() throws Exception {
        try (TestCdu cdu = TestCdu.start()) {
            BrowseTree tree = cdu.tree();
            TagValue flow = extract(tree, "CDU_1/Secondary/Flow",
                    "{\"Status\":{\"State\":\"Enabled\"},\"FlowLitersPerMinute\":{\"Reading\":1e999}}");
            assertEquals(Quality.Level.BAD, flow.quality().level());
            assertNull(flow.value());

            TagValue leak = extract(tree, "CDU_1/LeakDetection/DripTray/LeakDetected",
                    "{\"Status\":{\"State\":\"Degraded\"},\"DetectorState\":\"OK\"}");
            assertEquals(Quality.Level.UNCERTAIN, leak.quality().level(),
                    "a degraded detector saying dry is handled with care, not Good");
            assertEquals(Boolean.FALSE, leak.value());
        }
    }

    @Test
    void unitIdRawCannotHijackTheRawHatch() throws Exception {
        try (TestCdu cdu = TestCdu.start(tree ->
                ((ObjectNode) tree.get(TestCdu.CDU)).put("Id", "Raw"))) {
            List<String> paths = cdu.tree().paths();
            assertTrue(paths.stream().noneMatch(p -> p.startsWith("Raw/")), paths.toString());
            assertTrue(paths.stream().anyMatch(p -> p.startsWith("Raw_2/")), paths.toString());
        }
    }

    @Test
    void dataSourceUriOutsideServiceRootIsNotAWriteTarget() {
        try (TestCdu cdu = TestCdu.start()) {
            ((ObjectNode) cdu.live(TestCdu.SECONDARY).get("SupplyTemperatureControlCelsius"))
                    .put("DataSourceUri", "/AccountService/Accounts/1");
            SetpointWriter writer = new SetpointWriter(cdu.client,
                    cdu.tree(ModelConfig.defaults().withWritesEnabled(true)));
            SetpointWriter.WriteResult result =
                    writer.write("CDU_1/Secondary/Setpoints/SupplyTemperature", 30);
            assertEquals(SetpointWriter.Outcome.REFUSED, result.outcome());
            assertTrue(result.detail().contains("outside the service root"), result.detail());
            assertEquals(0, cdu.server.count("PATCH", "/AccountService/Accounts/1"));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void csvCapsFormulaInjectionAndDoubleEncodedRaw() {
        assertThrows(CsvProvisioning.CsvException.class,
                () -> CsvProvisioning.parse("name,address\n" + "x".repeat(1_100_000)));
        String csv = CsvProvisioning.toCsv(List.of(new CsvProvisioning.DeviceProvision(
                "cdu-1", "192.0.2.1", 443, org.redfishignition.core.transport.TlsMode.TOFU,
                null, null, null, 1000, 2, false, "=cmd|calc")));
        assertTrue(csv.contains("'=cmd"), csv);
        assertThrows(IllegalArgumentException.class, () -> RawPath.parse(
                "Raw/" + "%2Fredfish%2Fv1%2F%252e%252e%2FAccountService" + "#/Id",
                "/redfish/v1/"));
    }
}
