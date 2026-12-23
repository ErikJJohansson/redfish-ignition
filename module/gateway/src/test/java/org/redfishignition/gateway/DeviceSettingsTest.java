package org.redfishignition.gateway;

import org.junit.jupiter.api.Test;
import org.redfishignition.core.transport.AuthMode;
import org.redfishignition.core.transport.TlsMode;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DeviceSettingsTest {

    private static RedfishDeviceConfig config(String address, int port, boolean plainHttp,
                                              AuthMode auth, String username, TlsMode tls,
                                              String pin, RedfishDeviceConfig.Polling polling) {
        return new RedfishDeviceConfig(
                new RedfishDeviceConfig.Connection(address, port, null, plainHttp),
                new RedfishDeviceConfig.Security(auth, username, null, tls, pin),
                polling);
    }

    private static RedfishDeviceConfig minimal(String address) {
        return config(address, 0, false, null, "monitor", null, null, null);
    }

    @Test
    void bareAddressIsHttpsWithDocumentedDefaults() {
        DeviceSettings settings = DeviceSettings.of(minimal("cdu-a1.example.com"));
        assertEquals("https://cdu-a1.example.com:443", settings.baseUri().toString());
        assertEquals("/redfish/v1/", settings.serviceRoot());
        assertEquals(AuthMode.SESSION, settings.authMode());
        assertEquals(TlsMode.TOFU, settings.tlsMode());
        assertEquals(Duration.ofSeconds(1), settings.scanFloor());
        assertEquals(2, settings.concurrency());
        assertTrue(settings.useExpand());
        assertFalse(settings.writesEnabled()); // read-only is the default
    }

    @Test
    void uriSchemeAndPortWinAndHostPortIsUnderstood() {
        assertEquals("https://cdu.example.com:8443",
                DeviceSettings.of(minimal("https://cdu.example.com:8443")).baseUri().toString());
        assertEquals("https://192.0.2.11:8443",
                DeviceSettings.of(minimal("192.0.2.11:8443")).baseUri().toString());
        assertEquals("https://cdu.example.com:9443",
                DeviceSettings.of(config("cdu.example.com", 9443, false, null, "m", null, null, null))
                        .baseUri().toString());
    }

    @Test
    void plainHttpNeedsExplicitAcceptanceAndNeverSneaksIn() {
        // The checkbox alone never downgrades a bare address.
        assertEquals("https", DeviceSettings.of(
                config("cdu.example.com", 0, true, null, "m", null, null, null))
                .baseUri().getScheme());
        List<String> refused = DeviceSettings.validate(
                config("http://cdu.example.com", 0, false, null, "m", null, null, null));
        assertTrue(refused.stream().anyMatch(e -> e.contains("plain HTTP refused")), refused.toString());
        assertEquals("http://cdu.example.com:80", DeviceSettings.of(
                config("http://cdu.example.com", 0, true, null, "m", null, null, null))
                .baseUri().toString());
    }

    @Test
    void credentialsInTheAddressAndPathsAreRefused() {
        assertTrue(DeviceSettings.validate(minimal("https://user@cdu.example.com"))
                .stream().anyMatch(e -> e.contains("credentials")));
        assertTrue(DeviceSettings.validate(minimal("https://cdu.example.com/redfish/v1/"))
                .stream().anyMatch(e -> e.contains("service root")));
        assertTrue(DeviceSettings.validate(minimal("cdu.example.com/some/path"))
                .stream().anyMatch(e -> e.contains("hostname")));
        assertTrue(DeviceSettings.validate(minimal("2001:db8::1"))
                .stream().anyMatch(e -> e.contains("IPv6")));
        assertEquals("https://[2001:db8::1]:443",
                DeviceSettings.of(minimal("https://[2001:db8::1]")).baseUri().toString(),
                "IPv6 URI form round-trips");
    }

    @Test
    void authAndTlsRules() {
        assertTrue(DeviceSettings.validate(
                        config("cdu.example.com", 0, false, AuthMode.SESSION, " ", null, null, null))
                .stream().anyMatch(e -> e.contains("username")));
        assertTrue(DeviceSettings.validate(
                        config("cdu.example.com", 0, false, AuthMode.NONE, null, null, null, null))
                .isEmpty());
        assertTrue(DeviceSettings.validate(
                        config("cdu.example.com", 0, false, null, "m", TlsMode.PINNED, null, null))
                .stream().anyMatch(e -> e.contains("fingerprint")));
        assertTrue(DeviceSettings.validate(
                        config("cdu.example.com", 0, false, null, "m", TlsMode.PINNED, "not-hex", null))
                .stream().anyMatch(e -> e.contains("SHA-256")));
        String colonPin = "ab:".repeat(31) + "ab";
        DeviceSettings pinned = DeviceSettings.of(
                config("cdu.example.com", 0, false, null, "m", TlsMode.PINNED, colonPin, null));
        assertEquals("ab".repeat(32), pinned.pinnedFingerprint());
    }

    @Test
    void pollingRulesAndAllErrorsTogether() {
        RedfishDeviceConfig.Polling bad = new RedfishDeviceConfig.Polling(
                50, 9, -1, 0, null, 0, false);
        List<String> errors = DeviceSettings.validate(
                config("", 0, false, AuthMode.SESSION, null, TlsMode.PINNED, null, bad));
        // One round-trip, every problem: address, username, pin, floor,
        // concurrency, timeout.
        assertTrue(errors.size() >= 6, errors.toString());
        assertThrows(IllegalArgumentException.class, () -> DeviceSettings.of(
                config("", 0, false, null, null, null, null, null)));

        RedfishDeviceConfig.Polling polling = new RedfishDeviceConfig.Polling(
                2000, 1, 3000, 7000, false, 60, true);
        DeviceSettings settings = DeviceSettings.of(
                config("cdu.example.com", 0, false, null, "m", null, null, polling));
        assertEquals(Duration.ofSeconds(2), settings.scanFloor());
        assertEquals(1, settings.concurrency());
        assertFalse(settings.useExpand());
        assertTrue(settings.writesEnabled());
        assertEquals(Duration.ofSeconds(60), settings.discoveryRetry());
    }

    @Test
    void serviceRootIsNormalizedAndChecked() {
        RedfishDeviceConfig config = new RedfishDeviceConfig(
                new RedfishDeviceConfig.Connection("cdu.example.com", 0, "/redfish/v1", false),
                new RedfishDeviceConfig.Security(null, "m", null, null, null), null);
        assertEquals("/redfish/v1/", DeviceSettings.of(config).serviceRoot());
        RedfishDeviceConfig escape = new RedfishDeviceConfig(
                new RedfishDeviceConfig.Connection("cdu.example.com", 0, "/redfish/../etc", false),
                new RedfishDeviceConfig.Security(null, "m", null, null, null), null);
        assertFalse(DeviceSettings.validate(escape).isEmpty());
    }
}
