package org.redfishignition.gateway;

import com.inductiveautomation.ignition.common.BundleUtil;
import com.inductiveautomation.ignition.gateway.dataroutes.RouteGroup;
import com.inductiveautomation.ignition.gateway.model.GatewayContext;
import com.inductiveautomation.ignition.gateway.opcua.server.api.AbstractDeviceModuleHook;
import com.inductiveautomation.ignition.gateway.opcua.server.api.DeviceExtensionPoint;

import java.util.List;

/**
 * Gateway hook for the general Redfish Driver. Cooling (CDU) is the
 * first device type — today the only entry in the extension-point list;
 * a future type slots in beside it (docs/DECISIONS.md D-23). One bundle,
 * one shared runtime, and the module's permission-gated routes
 * (diagnostics page and JSON, CSV provisioning) — and no migration
 * strategy, because this module has no 8.1 past to migrate from.
 */
public final class RedfishModuleHook extends AbstractDeviceModuleHook {

    private final RedfishDeviceExtensionPoint extensionPoint = new RedfishDeviceExtensionPoint();
    private GatewayContext context;

    @Override
    public void setup(GatewayContext context) {
        super.setup(context);
        this.context = context;
        BundleUtil.get().addBundle(RedfishDevice.class);
    }

    @Override
    public void shutdown() {
        super.shutdown();
        BundleUtil.get().removeBundle(RedfishDevice.class);
        RedfishDeviceRegistry.clear();
        RedfishRuntime.shutdownShared();
    }

    @Override
    public void mountRouteHandlers(RouteGroup routes) {
        new RedfishRoutes(context != null ? context : getContext(), extensionPoint).mount(routes);
    }

    @Override
    protected List<DeviceExtensionPoint<?>> getDeviceExtensionPoints() {
        return List.of(extensionPoint);
    }
}
