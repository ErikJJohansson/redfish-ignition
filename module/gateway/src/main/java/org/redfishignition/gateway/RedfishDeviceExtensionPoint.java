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
 * The first device type (D-23): one Redfish cooling service. The config page is the
 * platform's extension-point form generated from {@link RedfishDeviceConfig}
 * — no custom web UI in this phase, and none needed to configure a device
 * honestly. Diagnostics live as tags ({@code Diagnostics/Driver/}) and in
 * the device status, where screens and alarms can use them; a bespoke
 * diagnostics page is a later chunk, named in the module README.
 *
 * <p>{@code getSamplingMetrics} is deliberately not overridden yet: the
 * platform type wants per-sampling-group histograms, and this driver's
 * honest numbers (latency percentiles, coalescing, backoff, overload)
 * already exist as tags. Inventing histogram shapes to fill a page would
 * be worse than the empty optional.
 */
public final class RedfishDeviceExtensionPoint extends DeviceExtensionPoint<RedfishDeviceConfig> {

    /** Stable forever: stored in every device config anyone creates. */
    public static final String TYPE_ID = "org.redfishignition.RedfishCooling";

    public RedfishDeviceExtensionPoint() {
        super(TYPE_ID,
                "RedfishDevice.Meta.DisplayName",
                "RedfishDevice.Meta.Description",
                RedfishDeviceConfig.class);
    }

    @Override
    protected Device createDevice(DeviceContext context, DeviceProfileConfig profileConfig,
                                  RedfishDeviceConfig deviceConfig) {
        return new RedfishDevice(context, deviceConfig);
    }

    @Override
    public Optional<WebUiComponent> getWebUiComponent(ComponentType type) {
        return Optional.of(new ExtensionPointResourceForm(
                DeviceExtensionPoint.DEVICE_RESOURCE_TYPE,
                "Device Connection",
                TYPE_ID,
                SchemaUtil.fromType(DeviceProfileConfig.class),
                SchemaUtil.fromType(RedfishDeviceConfig.class),
                Set.of()));
    }

    @Override
    protected void validate(RedfishDeviceConfig config, ValidationErrors.Builder errors) {
        // One rulebook: the same words the device itself would fault with.
        DeviceSettings.validate(config).forEach(errors::addMessage);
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
