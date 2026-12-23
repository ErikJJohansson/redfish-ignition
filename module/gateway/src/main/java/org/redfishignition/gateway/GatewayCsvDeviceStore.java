package org.redfishignition.gateway;

import com.inductiveautomation.ignition.common.resourcecollection.ChangeOperation;
import com.inductiveautomation.ignition.common.resourcecollection.Resource;
import com.inductiveautomation.ignition.common.resourcecollection.ResourceBuilder;
import com.inductiveautomation.ignition.common.util.ResourceUtil;
import com.inductiveautomation.ignition.gateway.config.ConfigurationManager;
import com.inductiveautomation.ignition.gateway.config.ExtensionPointConfig;
import com.inductiveautomation.ignition.gateway.config.ExtensionPointResourceCodec;
import com.inductiveautomation.ignition.gateway.config.ImmutableExtensionPointCollection;
import com.inductiveautomation.ignition.gateway.config.JsonResourceCodec;
import com.inductiveautomation.ignition.gateway.model.GatewayContext;
import com.inductiveautomation.ignition.gateway.opcua.server.api.DeviceExtensionPoint;
import com.inductiveautomation.ignition.gateway.opcua.server.api.DeviceProfileConfig;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * The platform half of CSV provisioning: one device config resource per
 * row, pushed through the gateway's {@link ConfigurationManager} — the
 * same config-resource route the admin UI writes, not a file dropped
 * behind the gateway's back.
 *
 * <p>Encoding is the platform's own {@link ExtensionPointResourceCodec}
 * over this module's extension point, so the JSON shape (profile +
 * settings, secret references included) is whatever the platform itself
 * reads back, never a hand-guessed copy of it. The codec round-trip is
 * unit-tested; what a live gateway still has to confirm is named in the
 * module README (collection choice, device startup on push), which is
 * why the import route dry-runs by default.
 *
 * <p>Devices are created enabled, in the core collection, with no browse
 * path override and no role mappings — the same defaults a config-UI
 * device gets until an operator says otherwise. The CSV description
 * becomes the resource documentation.
 *
 * <p>Known seam (D-23): rows are cooling devices, so the cooling type id
 * is referenced directly. A second device type would give the CSV a type
 * column here; not pre-built.
 */
public final class GatewayCsvDeviceStore implements CsvImport.DeviceStore {

    private final GatewayContext context;
    private final RedfishDeviceExtensionPoint extensionPoint;

    public GatewayCsvDeviceStore(GatewayContext context,
                                 RedfishDeviceExtensionPoint extensionPoint) {
        this.context = context;
        this.extensionPoint = extensionPoint;
    }

    @Override
    public boolean exists(String name) {
        return context.getConfigurationManager()
                .getNamedResource(DeviceExtensionPoint.DEVICE_RESOURCE_TYPE, name)
                .isPresent();
    }

    @Override
    public void create(CsvDeviceMapping.MappedDevice device) throws Exception {
        Resource resource = buildResource(device, extensionPoint);
        context.getConfigurationManager()
                .push(List.of(ChangeOperation.newCreateOp(resource)))
                .get(30, TimeUnit.SECONDS);
    }

    /** One mapped row as a platform config resource. Testable without a gateway. */
    static Resource buildResource(CsvDeviceMapping.MappedDevice device,
                                  RedfishDeviceExtensionPoint extensionPoint) {
        ExtensionPointConfig<DeviceProfileConfig, RedfishDeviceConfig> config =
                new ExtensionPointConfig<>(
                        new DeviceProfileConfig(RedfishDeviceExtensionPoint.TYPE_ID,
                                null, List.of()),
                        device.config());
        ResourceBuilder builder = Resource.newBuilder()
                .setResourceCollectionName(ConfigurationManager.CORE)
                .setResourcePath(DeviceExtensionPoint.DEVICE_RESOURCE_TYPE
                        .childPath(device.name()))
                .setDocumentation(device.description() == null ? "" : device.description())
                .putAttribute(ResourceUtil.ENABLED_KEY, true);
        codec(extensionPoint).encode(config, builder);
        return builder.build();
    }

    static ExtensionPointResourceCodec<DeviceProfileConfig> codec(
            RedfishDeviceExtensionPoint extensionPoint) {
        return new ExtensionPointResourceCodec<>(
                DeviceProfileConfig.class,
                ImmutableExtensionPointCollection.build(extensionPoint),
                JsonResourceCodec.buildGson(gson -> { }),
                profile -> Optional.empty());
    }
}
