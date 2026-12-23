package org.redfishignition.gateway;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.redfishignition.core.model.CsvProvisioning;
import org.redfishignition.core.transport.AuthMode;
import org.redfishignition.core.transport.TlsMode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BridgePiecesTest {

    @Test
    void nodePathsRoundTripIncludingRaw() {
        String raw = "Raw/%2Fredfish%2Fv1%2FChassis%2F1%2FSensors%2FInlet#/Reading";
        assertEquals("[CDU A1]" + raw, NodePaths.identifier("CDU A1", raw));
        assertEquals(Optional.of(raw), NodePaths.pathOf("CDU A1", "[CDU A1]" + raw));
        assertEquals(Optional.of("CDU_1/Secondary/Flow"),
                NodePaths.pathOf("CDU", "[CDU]/CDU_1/Secondary/Flow")); // hand-typed slash
        assertEquals(Optional.empty(), NodePaths.pathOf("CDU", "[Other]CDU_1/Flow"));
        assertEquals(Optional.empty(), NodePaths.pathOf("CDU", "[CDU]")); // the root itself
        assertEquals(Optional.empty(), NodePaths.pathOf("CDU", 42));
        assertEquals("", NodePaths.parent("Diagnostics"));
        assertEquals("Diagnostics", NodePaths.name("Diagnostics"));
    }

    @Test
    void diagnosticsCatalogIsUniqueAndRecognized() {
        assertEquals(DriverDiagnostics.TAGS.size(),
                new HashSet<>(DriverDiagnostics.TAGS.stream()
                        .map(DriverDiagnostics.DiagTag::path).toList()).size());
        assertTrue(DriverDiagnostics.isDriverDiagnostic("Diagnostics/Driver/Status"));
        assertTrue(DriverDiagnostics.isDriverDiagnostic("Diagnostics/Driver/PinnedFingerprint"));
        assertFalse(DriverDiagnostics.isDriverDiagnostic("Diagnostics/RedfishVersion"));
        assertFalse(DriverDiagnostics.isDriverDiagnostic("Diagnostics/Driver/Nope"));
    }

    @Test
    void tofuPinPersistsAndCorruptionNeverForgets(@TempDir Path folder) throws Exception {
        FileFingerprintStore store = new FileFingerprintStore(folder);
        assertEquals(Optional.empty(), store.pinnedFingerprint("cdu"));
        store.recordFingerprint("cdu", "AB:".repeat(31) + "AB");
        assertEquals(Optional.of("ab".repeat(32)),
                new FileFingerprintStore(folder).pinnedFingerprint("cdu"));
        String file = Files.readString(store.file());
        assertTrue(file.contains("re-pin"), file); // the 3 a.m. explanation

        Files.writeString(store.file(), "garbage that is not a fingerprint\n");
        // Present but unparseable: a pin that will not match, never no pin.
        assertTrue(store.pinnedFingerprint("cdu").isPresent());

        store.clearFingerprint("cdu");
        assertEquals(Optional.empty(), store.pinnedFingerprint("cdu"));
    }

    @Test
    void csvRowBecomesADeviceWithAReferencedSecret() {
        CsvProvisioning.Result parsed = CsvProvisioning.parse("""
                name,address,port,tls_mode,fingerprint,username,secret_ref,scan_floor_ms,concurrency,writes_enabled,description
                cdu-a1,192.0.2.11,443,tofu,,monitor,vault:cdu-monitor,1000,2,false,Row A position 1
                cdu-lab,192.0.2.12,443,tofu,,,,2000,1,true,Bench unit
                """);
        assertTrue(parsed.clean(), parsed.errors().toString());

        CsvDeviceMapping.MappedDevice mapped = CsvDeviceMapping.map(parsed.devices().get(0));
        assertEquals("cdu-a1", mapped.name());
        assertEquals(AuthMode.SESSION, mapped.config().security().authMode());
        assertTrue(mapped.config().security().password().isReferenced());
        assertEquals("vault", mapped.config().security().password().getAsReferenced().getProviderName());
        assertEquals("cdu-monitor", mapped.config().security().password().getAsReferenced().getSecretName());
        assertFalse(DeviceSettings.of(mapped.config()).writesEnabled());

        CsvDeviceMapping.MappedDevice lab = CsvDeviceMapping.map(parsed.devices().get(1));
        assertEquals(AuthMode.NONE, lab.config().security().authMode());
        assertTrue(DeviceSettings.of(lab.config()).writesEnabled());
    }

    @Test
    void csvSecretRefWithoutProviderRefusesByName() {
        CsvProvisioning.DeviceProvision row = new CsvProvisioning.DeviceProvision(
                "cdu-a1", "192.0.2.11", 443, TlsMode.TOFU, null, "monitor",
                "just-a-name", 1000, 2, false, "");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> CsvDeviceMapping.map(row));
        assertTrue(e.getMessage().contains("provider:secret-name"), e.getMessage());
    }
}
