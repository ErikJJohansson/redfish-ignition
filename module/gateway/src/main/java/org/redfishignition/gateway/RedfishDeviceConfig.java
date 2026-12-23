package org.redfishignition.gateway;

import com.inductiveautomation.ignition.gateway.dataroutes.openapi.annotations.DefaultValue;
import com.inductiveautomation.ignition.gateway.dataroutes.openapi.annotations.Description;
import com.inductiveautomation.ignition.gateway.dataroutes.openapi.annotations.FormCategory;
import com.inductiveautomation.ignition.gateway.dataroutes.openapi.annotations.FormChoices;
import com.inductiveautomation.ignition.gateway.dataroutes.openapi.annotations.FormField;
import com.inductiveautomation.ignition.gateway.dataroutes.openapi.annotations.Label;
import com.inductiveautomation.ignition.gateway.dataroutes.openapi.annotations.Required;
import com.inductiveautomation.ignition.gateway.secrets.SecretConfig;
import com.inductiveautomation.ignition.gateway.web.nav.FormFieldType;
import org.redfishignition.core.transport.AuthMode;
import org.redfishignition.core.transport.TlsMode;

/**
 * What the gateway config form edits: one Redfish service per device
 * (docs/DESIGN.md section 4). This record is the form's shape only —
 * {@link DeviceSettings} turns it into validated runtime settings, applies
 * defaults for fields a hand-written config file left out, and is the one
 * place the rules live, so the form, a REST-created device and a test all
 * get the same answers.
 *
 * <p>The password is a {@link SecretConfig}, never a string: embedded
 * (encrypted by the gateway) or referenced from a secret provider, fetched
 * on demand each time core asks for it, never logged and never written to
 * diagnostics. No {@code @DefaultValue} on it on purpose — a default secret
 * is not a thing, and the platform parses that annotation as JSON.
 */
public record RedfishDeviceConfig(Connection connection, Security security, Polling polling) {

    public record Connection(
            @FormCategory("CONNECTION")
            @Label("Address *")
            @FormField(FormFieldType.TEXT)
            @Required
            @Description("Hostname or IP of the Redfish service, or a full base URI "
                    + "such as https://device-a1.example.com:443. A bare address uses HTTPS "
                    + "and the port below; a URI's own scheme and port win.")
            String address,

            @FormCategory("CONNECTION")
            @Label("Port")
            @FormField(FormFieldType.NUMBER)
            @DefaultValue("443")
            @Description("Used only when the address is not a full URI with a port. 0 means the scheme default.")
            int port,

            @FormCategory("CONNECTION")
            @Label("Service Root")
            @FormField(FormFieldType.TEXT)
            @DefaultValue("/redfish/v1/")
            @Description("Redfish service root path. The standard is /redfish/v1/; change it only for a service that says otherwise.")
            String serviceRoot,

            @FormCategory("CONNECTION")
            @Label("Allow Plain HTTP (lab only)")
            @FormField(FormFieldType.CHECKBOX)
            @DefaultValue("false")
            @Description("Lab devices exist; silent downgrade does not. Plain HTTP sends credentials "
                    + "in cleartext and is refused unless this is explicitly on.")
            boolean allowPlainHttp) {
    }

    public record Security(
            @FormCategory("SECURITY")
            @Label("Authentication")
            @FormField(FormFieldType.SELECT)
            @FormChoices(
                    ids = {"SESSION", "BASIC", "NONE"},
                    labels = {"Session (recommended)", "HTTP Basic", "None (anonymous)"})
            @DefaultValue("SESSION")
            @Description("Session auth per DSP0266, falling back to Basic only when the service "
                    + "publishes no sessions collection. One session per device, reused.")
            AuthMode authMode,

            @FormCategory("SECURITY")
            @Label("Username")
            @FormField(FormFieldType.TEXT)
            @Description("Redfish account name. A read-only monitoring account is the right account.")
            String username,

            @FormCategory("SECURITY")
            @Label("Password")
            @FormField(FormFieldType.SECRET)
            @Description("Gateway secret, embedded or referenced from a secret provider. Never stored or logged in plaintext.")
            SecretConfig password,

            @FormCategory("SECURITY")
            @Label("TLS Verification")
            @FormField(FormFieldType.SELECT)
            @FormChoices(
                    ids = {"TOFU", "PINNED", "SYSTEM", "INSECURE_BENCH"},
                    labels = {"Trust on first use (pin fingerprint)", "Pinned fingerprint",
                            "System trust store (PKI)", "Off (bench only)"})
            @DefaultValue("TOFU")
            @Description("Embedded Redfish controllers mostly present self-signed certificates. TOFU records the "
                    + "leaf SHA-256 fingerprint on first connection, shows it in diagnostics, and "
                    + "refuses the connection if it ever changes until an operator re-pins.")
            TlsMode tlsMode,

            @FormCategory("SECURITY")
            @Label("Pinned Fingerprint")
            @FormField(FormFieldType.TEXT)
            @Description("SHA-256 leaf fingerprint for Pinned mode (colons and case do not matter). "
                    + "Also the explicit re-pin path after a certificate rotation.")
            String pinnedFingerprint) {
    }

    public record Polling(
            @FormCategory("POLLING")
            @Label("Scan Floor (ms)")
            @FormField(FormFieldType.NUMBER)
            @DefaultValue("1000")
            @Description("Fastest poll period this device will actually be asked for. Tag groups "
                    + "faster than the floor are coalesced to it, and diagnostics say so: honest "
                    + "rates over flattering ones. Embedded controllers rarely update faster.")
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
                    + "response, abandoned stickily if the stack ignores or refuses it. Per-resource "
                    + "GETs are always the reference path.")
            Boolean useExpand,

            @FormCategory("POLLING")
            @Label("Discovery Retry (s)")
            @FormField(FormFieldType.NUMBER)
            @DefaultValue("30")
            @Description("How often a device that has not discovered yet (unreachable, auth or TLS fault) tries again. Discovery itself is never a silent background crawl once it has succeeded.")
            int discoveryRetrySeconds,

            @FormCategory("WRITES")
            @Label("Enable Setpoint Writes")
            @FormField(FormFieldType.CHECKBOX)
            @DefaultValue("false")
            @Description("Read-only is the default and stays the default. Even enabled, only the five "
                    + "allowlisted secondary-loop setpoints exist: range-checked, mode-checked, read "
                    + "back, refused by name. No actions, no raw PATCH.")
            boolean writesEnabled) {
    }
}
