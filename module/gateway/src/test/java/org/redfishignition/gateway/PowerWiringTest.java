package org.redfishignition.gateway;

import com.inductiveautomation.ignition.common.resourcecollection.Resource;
import com.inductiveautomation.ignition.gateway.config.DecodedResource;
import com.inductiveautomation.ignition.gateway.config.ExtensionPointConfig;
import com.inductiveautomation.ignition.gateway.opcua.server.api.DeviceProfileConfig;
import org.junit.jupiter.api.Test;
import org.redfishignition.core.model.CsvProvisioning;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The power type's gateway wiring, as far as it can be proven without a
 * gateway: the form has no writes field to tick, the type id is its own,
 * a CSV power row encodes as a power device through the platform codec
 * (never a cooling device with a flag off), and the shared rulebook
 * refuses the same bad configs in the same words. The live browse of a
 * power device is its own gate, named in the module README.
 */
class PowerWiringTest {

    @Test
    void powerFormHasNoWritesFieldAtAll() {
        assertTrue(Arrays.stream(RedfishPowerDeviceConfig.Polling.class.getRecordComponents())
                .noneMatch(c -> c.getName().toLowerCase().contains("write")),
                "switching is deferred: no toggle, disabled or otherwise");
        assertTrue(Arrays.stream(RedfishPowerDeviceConfig.class.getRecordComponents())
                .noneMatch(c -> c.getName().toLowerCase().contains("write")));
        // And the conversion cannot invent one set to true.
        RedfishPowerDeviceConfig config = new RedfishPowerDeviceConfig(
                new RedfishDeviceConfig.Connection("192.0.2.21", 443, null, false),
                null,
                new RedfishPowerDeviceConfig.Polling(1000, 2, 0, 0, null, 0));
        assertFalse(config.toDeviceConfig().polling().writesEnabled());
        assertEquals("org.redfishignition.RedfishPower",
                RedfishPowerDeviceExtensionPoint.TYPE_ID);
        assertFalse(RedfishPowerDeviceExtensionPoint.TYPE_ID
                .equals(RedfishDeviceExtensionPoint.TYPE_ID));
    }

    @Test
    void powerConfigGetsTheOneRulebook() {
        RedfishPowerDeviceConfig bad = new RedfishPowerDeviceConfig(
                new RedfishDeviceConfig.Connection("http://192.0.2.21", 80, null, false),
                null,
                new RedfishPowerDeviceConfig.Polling(10, 9, 0, 0, null, 0));
        var errors = DeviceSettings.validate(bad.toDeviceConfig());
        assertTrue(errors.stream().anyMatch(e -> e.contains("plain HTTP refused")), errors.toString());
        assertTrue(errors.stream().anyMatch(e -> e.contains("scan floor")), errors.toString());
        assertTrue(errors.stream().anyMatch(e -> e.contains("concurrent")), errors.toString());
    }

    @Test
    void csvPowerRowEncodesAsAPowerDeviceThroughThePlatformCodec() throws Exception {
        String csv = "name,address,port,tls_mode,username,secret_ref,scan_floor_ms,"
                + "concurrency,writes_enabled,description,device_type\n"
                + "pdu-a7,192.0.2.21,443,tofu,monitor,vault:pdu-monitor,1000,2,false,Row A rack 7,power\n"
                + "cdu-a1,192.0.2.11,443,tofu,monitor,vault:cdu-monitor,1000,2,false,Row A,cooling\n";
        CsvProvisioning.Result parsed = CsvProvisioning.parse(csv);
        assertTrue(parsed.clean(), parsed.errors().toString());
        var cooling = new RedfishDeviceExtensionPoint();
        var power = new RedfishPowerDeviceExtensionPoint();

        CsvDeviceMapping.MappedDevice mapped = CsvDeviceMapping.map(parsed.devices().get(0));
        assertEquals(CsvProvisioning.DeviceType.POWER, mapped.deviceType());
        Resource resource = GatewayCsvDeviceStore.buildResource(mapped, cooling, power);
        String json = resource.getData(Resource.DEFAULT_JSON_KEY)
                .map(b -> new String(b.getBytes(), StandardCharsets.UTF_8)).orElse("");
        assertFalse(json.contains("writesEnabled"), "no writes field on the wire either: " + json);
        assertFalse(json.contains("hunter"), json);

        DecodedResource<ExtensionPointConfig<DeviceProfileConfig, ?>> decoded =
                GatewayCsvDeviceStore.codec(cooling, power).decode(resource);
        assertEquals(RedfishPowerDeviceExtensionPoint.TYPE_ID, decoded.config().profile().type());
        RedfishPowerDeviceConfig settings =
                (RedfishPowerDeviceConfig) decoded.config().settings().orElseThrow();
        assertEquals("192.0.2.21", settings.connection().address());
        assertEquals("monitor", settings.security().username());
        assertTrue(settings.security().password().isReferenced());
        assertFalse(settings.toDeviceConfig().polling().writesEnabled());

        // The cooling row beside it still encodes as cooling: one sheet, one fleet.
        Resource cdu = GatewayCsvDeviceStore.buildResource(
                CsvDeviceMapping.map(parsed.devices().get(1)), cooling, power);
        assertEquals(RedfishDeviceExtensionPoint.TYPE_ID,
                GatewayCsvDeviceStore.codec(cooling, power).decode(cdu).config().profile().type());
    }

    @Test
    void diagnosticsNameTheTypeAndTheUnclaimed() {
        assertTrue(DriverDiagnostics.TAGS.stream()
                .anyMatch(t -> t.name().equals("DeviceType")));
        assertTrue(DriverDiagnostics.TAGS.stream()
                .anyMatch(t -> t.name().equals("UnclaimedCollections")
                        && t.description().contains("floor PDUs")));
        assertTrue(DriverDiagnostics.TAGS.stream()
                .anyMatch(t -> t.name().equals("WritesEnabled")
                        && t.description().contains("power has no writes setting")));
    }
}
