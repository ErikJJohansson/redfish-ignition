package org.redfishignition.gateway;

import com.inductiveautomation.ignition.gateway.dataroutes.openapi.annotations.DefaultValue;
import com.inductiveautomation.ignition.gateway.dataroutes.openapi.annotations.Description;
import com.inductiveautomation.ignition.gateway.dataroutes.openapi.annotations.FormCategory;
import com.inductiveautomation.ignition.gateway.dataroutes.openapi.annotations.FormField;
import com.inductiveautomation.ignition.gateway.dataroutes.openapi.annotations.Label;
import com.inductiveautomation.ignition.gateway.web.nav.FormFieldType;

/**
 * The power device form (D-24): the same connection and security shape as
 * cooling, and a polling section with <b>no writes field at all</b>.
 *
 * <p>That absence is the design, not an omission. Outlet switching,
 * breaker control and transfer control are deferred until their semantics
 * are decided (docs/POWER-WRITES.md); a disabled toggle would still be a
 * promise, and a live one borrowed from cooling setpoints would be a way
 * to drop a rack with a checkbox nobody reviewed for that purpose. When
 * power writes are approved they get their own field, their own words, and
 * their own decision entry. Until then every power tag is read-only and a
 * write refuses by name in core's {@code PowerWrites}.
 *
 * <p>Internally the record converts to the shared {@link RedfishDeviceConfig}
 * with writes hard-off, so {@link DeviceSettings} stays the one rulebook and
 * the device runtime stays one class. The conversion is one-way in spirit:
 * nothing a hand-written power config file can contain turns writes on,
 * because the field does not exist to contain it.
 */
public record RedfishPowerDeviceConfig(
        RedfishDeviceConfig.Connection connection,
        RedfishDeviceConfig.Security security,
        Polling polling) {

    public record Polling(
            @FormCategory("POLLING")
            @Label("Scan Floor (ms)")
            @FormField(FormFieldType.NUMBER)
            @DefaultValue("1000")
            @Description("Fastest poll period this device will actually be asked for. Tag groups "
                    + "faster than the floor are coalesced to it, and diagnostics say so: honest "
                    + "rates over flattering ones. Rack PDU metering rarely updates faster. "
                    + "This device type is read-only metering: outlet switching, breaker and "
                    + "transfer control are deferred and no setting here enables them.")
            int scanFloorMs,

            @FormCategory("POLLING")
            @Label("Max Concurrent Requests")
            @FormField(FormFieldType.NUMBER)
            @DefaultValue("2")
            @Description("1 to 4. The controller is a small computer shared with the equipment's own control; 2 is polite and usually plenty.")
            int concurrency,

            @FormCategory("POLLING")
            @Label("Connect Timeout (ms)")
            @FormField(FormFieldType.NUMBER)
            @DefaultValue("5000")
            int connectTimeoutMs,

            @FormCategory("POLLING")
            @Label("Request Timeout (ms)")
            @FormField(FormFieldType.NUMBER)
            @DefaultValue("10000")
            @Description("A timed-out resource backs off exponentially; its tags go bad on schedule instead of the engine retrying in a tight loop.")
            int requestTimeoutMs,

            @FormCategory("POLLING")
            @Label("Use $expand When Verified")
            @FormField(FormFieldType.CHECKBOX)
            @DefaultValue("true")
            @Description("Negotiated from ProtocolFeaturesSupported, verified against the first real "
                    + "response, abandoned stickily if the stack ignores or refuses it. This is what "
                    + "turns a fully subscribed outlet collection into one GET; per-resource GETs "
                    + "are always the reference path.")
            Boolean useExpand,

            @FormCategory("POLLING")
            @Label("Discovery Retry (s)")
            @FormField(FormFieldType.NUMBER)
            @DefaultValue("30")
            @Description("How often a device that has not discovered yet (unreachable, auth or TLS fault) tries again. Discovery itself is never a silent background crawl once it has succeeded.")
            int discoveryRetrySeconds) {
    }

    /** The shared runtime shape, writes hard-off. See the class note. */
    RedfishDeviceConfig toDeviceConfig() {
        return new RedfishDeviceConfig(connection, security,
                polling == null ? null : new RedfishDeviceConfig.Polling(
                        polling.scanFloorMs(), polling.concurrency(),
                        polling.connectTimeoutMs(), polling.requestTimeoutMs(),
                        polling.useExpand(), polling.discoveryRetrySeconds(),
                        false));
    }

    /**
     * The power form shape of a shared config, for CSV provisioning, whose
     * rows map through the one rulebook first. Core's parser already refused
     * {@code writes_enabled=true} on a power row by name; this drops the
     * field entirely rather than carrying a false around.
     */
    static RedfishPowerDeviceConfig from(RedfishDeviceConfig config) {
        RedfishDeviceConfig.Polling p = config.polling();
        return new RedfishPowerDeviceConfig(config.connection(), config.security(),
                p == null ? null : new Polling(p.scanFloorMs(), p.concurrency(),
                        p.connectTimeoutMs(), p.requestTimeoutMs(), p.useExpand(),
                        p.discoveryRetrySeconds()));
    }
}
