package org.redfishignition.gateway;

import com.codahale.metrics.health.HealthCheck;
import com.inductiveautomation.ignition.gateway.config.ValidationErrors;
import com.inductiveautomation.ignition.gateway.dataroutes.openapi.SchemaUtil;
import com.inductiveautomation.ignition.gateway.opcua.server.api.Device;
import com.inductiveautomation.ignition.gateway.opcua.server.api.DeviceContext;
import com.inductiveautomation.ignition.gateway.opcua.server.api.DeviceExtensionPoint;
import com.inductiveautomation.ignition.gateway.opcua.server.api.DeviceProfileConfig;
import com.inductiveautomation.ignition.gateway.web.nav.ExtensionPointResourceForm;
import com.inductiveautomation.ignition.gateway.web.nav.WebUiComponent;

import java.util.Optional;
import java.util.Set;

/**
 * The second device type (D-24): rack power, metering first. One type for
 * rack PDUs and rack transfer switches both, deliberately — they are the
 * same schema ({@code PowerDistribution}), a service may publish both, and
 * discovery already classifies each unit by the collection that linked it.
 * A picker asking the operator to declare which one is on the wire would
 * be a second source of truth that can disagree with the service; the
 * service wins, as it does for {@code EquipmentType} in core. Floor PDUs,
 * switchgear, power shelves and buses are named as unclaimed in
 * diagnostics, never walked.
 *
 * <p>The form is {@link RedfishPowerDeviceConfig}, whose polling section
 * has no writes field: switching is deferred (docs/POWER-WRITES.md), and
 * the absence is the honest UI for that.
 */
public final class RedfishPowerDeviceExtensionPoint
        extends DeviceExtensionPoint<RedfishPowerDeviceConfig> {

    /** Stable forever: stored in every device config anyone creates. */
    public static final String TYPE_ID = "org.redfishignition.RedfishPower";

    public RedfishPowerDeviceExtensionPoint() {
        super(TYPE_ID,
                "RedfishDevice.Meta.PowerDisplayName",
                "RedfishDevice.Meta.PowerDescription",
                RedfishPowerDeviceConfig.class);
    }

    @Override
    protected Device createDevice(DeviceContext context, DeviceProfileConfig profileConfig,
                                  RedfishPowerDeviceConfig deviceConfig) {
        return new RedfishDevice(context,
                deviceConfig == null ? null : deviceConfig.toDeviceConfig(),
                RedfishDeviceKind.POWER);
    }

    @Override
    public Optional<WebUiComponent> getWebUiComponent(ComponentType type) {
        return Optional.of(new ExtensionPointResourceForm(
                DeviceExtensionPoint.DEVICE_RESOURCE_TYPE,
                "Device Connection",
                TYPE_ID,
                SchemaUtil.fromType(DeviceProfileConfig.class),
                SchemaUtil.fromType(RedfishPowerDeviceConfig.class),
                Set.of()));
    }

    @Override
    protected void validate(RedfishPowerDeviceConfig config, ValidationErrors.Builder errors) {
        // One rulebook: the same words the device itself would fault with.
        DeviceSettings.validate(config == null ? null : config.toDeviceConfig())
                .forEach(errors::addMessage);
    }

    @Override
    public HealthCheck.Result healthCheck(Device device, String deviceName) {
        if (device instanceof RedfishDevice redfish) {
            return redfish.healthy()
                    ? HealthCheck.Result.healthy(redfish.getStatus())
                    : HealthCheck.Result.unhealthy(redfish.getStatus());
        }
        return super.healthCheck(device, deviceName);
    }
}
