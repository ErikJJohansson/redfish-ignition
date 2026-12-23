package org.redfishignition.gateway;

import com.inductiveautomation.ignition.common.resourcecollection.Resource;
import com.inductiveautomation.ignition.gateway.config.DecodedResource;
import com.inductiveautomation.ignition.gateway.config.ExtensionPointConfig;
import com.inductiveautomation.ignition.gateway.opcua.server.api.DeviceProfileConfig;
import org.junit.jupiter.api.Test;
import org.redfishignition.core.model.CsvProvisioning;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Import rules without a gateway, plus the one platform fact that can be
 * proven here: the config resource this module builds decodes back through
 * the platform's own codec to the same device.
 */
class CsvImportTest {

    private static final String HEADER =
            "name,address,port,tls_mode,fingerprint,username,secret_ref,scan_floor_ms,concurrency,writes_enabled,description\n";

    private static final class FakeStore implements CsvImport.DeviceStore {
        final Set<String> existing = new HashSet<>();
        final List<String> created = new ArrayList<>();
        String failOn;

        @Override
        public boolean exists(String name) {
            return existing.contains(name);
        }

        @Override
        public void create(CsvDeviceMapping.MappedDevice device) {
            if (device.name().equals(failOn)) {
                throw new IllegalStateException("config push refused");
            }
            created.add(device.name());
            existing.add(device.name());
        }
    }

    @Test
    void badRowFailsThatRowNotTheFleet() {
        FakeStore store = new FakeStore();
        store.existing.add("cdu-a2");
        CsvImport.Report report = new CsvImport(store).importCsv(HEADER
                + "cdu-a1,192.0.2.11,443,tofu,,monitor,vault:cdu-monitor,1000,2,false,A1\n"
                + "cdu-a2,192.0.2.12,443,tofu,,monitor,vault:cdu-monitor,1000,2,false,A2\n"
                + "cdu-bad,192.0.2.13,443,tofu,,monitor,no-provider,1000,2,false,Bad secret\n"
                + "cdu-fast,192.0.2.14,443,tofu,,,,10,2,false,Below floor\n", false);
        assertEquals(List.of("cdu-a1"), store.created);
        assertEquals(1, report.count(CsvImport.Outcome.CREATED));
        assertEquals(1, report.count(CsvImport.Outcome.SKIPPED_EXISTS),
                "create-only: a running device is never overwritten by a spreadsheet");
        assertEquals(2, report.count(CsvImport.Outcome.REFUSED), report.rows().toString());
        assertTrue(report.rows().stream().anyMatch(r -> r.name().equals("cdu-bad")
                && r.detail().contains("provider:secret-name")), report.rows().toString());
    }

    @Test
    void dryRunReportsExactlyAndWritesNothing() {
        FakeStore store = new FakeStore();
        store.existing.add("cdu-a2");
        String csv = HEADER
                + "cdu-a1,192.0.2.11,443,tofu,,,,1000,2,false,A1\n"
                + "cdu-a2,192.0.2.12,443,tofu,,,,1000,2,false,A2\n";
        CsvImport.Report dry = new CsvImport(store).importCsv(csv, true);
        assertTrue(store.created.isEmpty());
        assertEquals(1, dry.count(CsvImport.Outcome.WOULD_CREATE));
        assertEquals(1, dry.count(CsvImport.Outcome.SKIPPED_EXISTS),
                "collisions show in the dry run too");
        CsvImport.Report real = new CsvImport(store).importCsv(csv, false);
        assertEquals(List.of("cdu-a1"), store.created);
        assertEquals(1, real.count(CsvImport.Outcome.CREATED));
    }

    @Test
    void powerRowSkippedOverAnExistingNameSaysSo() {
        // Create-only plus two types: a power row whose name a cooling
        // device already holds must not read as success. The row was not
        // applied and the existing type stands, in the report's words.
        FakeStore store = new FakeStore();
        store.existing.add("rack-7");
        CsvImport.Report report = new CsvImport(store).importCsv(
                "name,address,device_type,writes_enabled\n"
                        + "rack-7,192.0.2.20,power,false\n", false);
        assertEquals(1, report.count(CsvImport.Outcome.SKIPPED_EXISTS));
        assertTrue(report.rows().get(0).detail().contains("power row was not applied"),
                report.rows().toString());
        assertTrue(store.created.isEmpty());
    }

    @Test
    void storeFailureIsARowNotAnExplosion() {
        FakeStore store = new FakeStore();
        store.failOn = "cdu-a1";
        CsvImport.Report report = new CsvImport(store).importCsv(HEADER
                + "cdu-a1,192.0.2.11,443,tofu,,,,1000,2,false,A1\n"
                + "cdu-a2,192.0.2.12,443,tofu,,,,1000,2,false,A2\n", false);
        assertEquals(1, report.count(CsvImport.Outcome.FAILED));
        assertEquals(List.of("cdu-a2"), store.created, "the rest of the fleet still applies");
    }

    @Test
    void passwordColumnRefusesTheWholeFile() {
        FakeStore store = new FakeStore();
        assertThrows(CsvProvisioning.CsvException.class, () -> new CsvImport(store).importCsv(
                "name,address,password\ncdu-a1,192.0.2.11,hunter2\n", false));
        assertTrue(store.created.isEmpty());
    }

    @Test
    void builtResourceDecodesBackThroughThePlatformCodec() throws Exception {
        CsvProvisioning.Result parsed = CsvProvisioning.parse(HEADER
                + "cdu-a1,192.0.2.11,443,tofu,,monitor,vault:cdu-monitor,1000,2,false,Row A\n");
        CsvDeviceMapping.MappedDevice mapped = CsvDeviceMapping.map(parsed.devices().get(0));
        RedfishDeviceExtensionPoint extensionPoint = new RedfishDeviceExtensionPoint();
        Resource resource = GatewayCsvDeviceStore.buildResource(mapped, extensionPoint,
                new RedfishPowerDeviceExtensionPoint());

        assertEquals("cdu-a1", resource.getResourceName());
        assertEquals("core", resource.getCollectionName());
        assertEquals("Row A", resource.getDocumentation());
        String json = resource.getData(Resource.DEFAULT_JSON_KEY)
                .map(b -> new String(b.getBytes(), java.nio.charset.StandardCharsets.UTF_8))
                .orElse("");
        assertFalse(json.isBlank(), "codec wrote " + resource.getDataKeys());
        assertFalse(json.contains("hunter"), json);

        DecodedResource<ExtensionPointConfig<DeviceProfileConfig, ?>> decoded =
                GatewayCsvDeviceStore.codec(extensionPoint, new RedfishPowerDeviceExtensionPoint())
                        .decode(resource);
        assertEquals(RedfishDeviceExtensionPoint.TYPE_ID, decoded.config().profile().type());
        RedfishDeviceConfig settings =
                (RedfishDeviceConfig) decoded.config().settings().orElseThrow();
        assertEquals("192.0.2.11", settings.connection().address());
        assertEquals("monitor", settings.security().username());
        assertTrue(settings.security().password().isReferenced(),
                "the secret travels as a reference, never a value");
        assertEquals("vault",
                settings.security().password().getAsReferenced().getProviderName());
        assertFalse(settings.polling().writesEnabled(), "read-only survives the round trip");
    }
}
