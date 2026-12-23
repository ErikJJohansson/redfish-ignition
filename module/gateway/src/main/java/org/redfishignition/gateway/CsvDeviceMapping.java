package org.redfishignition.gateway;

import com.inductiveautomation.ignition.gateway.secrets.SecretConfig;
import org.redfishignition.core.model.CsvProvisioning;
import org.redfishignition.core.transport.AuthMode;

import java.util.List;

/**
 * Core's validated CSV rows to gateway device configs (docs/DESIGN.md
 * section 10). The mapping half of provisioning; {@link CsvImport} and
 * {@link GatewayCsvDeviceStore} apply it, create-only and dry-run first,
 * because a half-applied fleet is worse than a spreadsheet that waits.
 *
 * <p>{@code secret_ref} is {@code provider:secret-name}, naming a secret
 * the gateway already holds. A reference without a provider refuses by
 * name: guessing which provider a fleet's passwords live in is not a
 * guess this driver makes. Rows with neither username nor secret are
 * anonymous lab stacks, and say so in the config rather than defaulting
 * into session auth with no account.
 */
public final class CsvDeviceMapping {

    /**
     * One device ready to create: profile facts beside the driver config.
     * {@code config} is the shared runtime shape for both types (a power
     * row's writes flag was already refused by core's parser if set, and
     * the store converts it to the power form shape, which has no such
     * field, before anything is encoded).
     */
    public record MappedDevice(String name, String description,
                               CsvProvisioning.DeviceType deviceType,
                               RedfishDeviceConfig config) {
    }

    private CsvDeviceMapping() {
    }

    /**
     * @throws IllegalArgumentException with the row's name and every reason
     *                                  it cannot become a device
     */
    public static MappedDevice map(CsvProvisioning.DeviceProvision row) {
        SecretConfig referenced = null;
        AuthMode auth = AuthMode.NONE;
        if (row.username() != null) {
            auth = AuthMode.SESSION;
            String ref = row.secretRef();
            int colon = ref == null ? -1 : ref.indexOf(':');
            if (colon <= 0 || colon == ref.length() - 1) {
                throw new IllegalArgumentException("device " + row.name()
                        + ": secret_ref must be provider:secret-name (a secret the gateway "
                        + "already holds), not '" + ref + "'");
            }
            referenced = SecretConfig.referenced(ref.substring(0, colon), ref.substring(colon + 1));
        }
        if (row.scanFloorMs() > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("device " + row.name() + ": scan_floor_ms is absurd: "
                    + row.scanFloorMs());
        }
        RedfishDeviceConfig config = new RedfishDeviceConfig(
                new RedfishDeviceConfig.Connection(row.address(), row.port(),
                        null, false),
                new RedfishDeviceConfig.Security(auth, row.username(), referenced,
                        row.tlsMode(), row.fingerprint()),
                new RedfishDeviceConfig.Polling((int) row.scanFloorMs(), row.concurrency(),
                        0, 0, null, 0, row.writesEnabled()));
        // The CSV parser and the device rulebook must agree; if they ever
        // drift, the row fails here with the device's words, not later.
        List<String> errors = DeviceSettings.validate(config);
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException("device " + row.name() + ": "
                    + String.join("; ", errors));
        }
        return new MappedDevice(row.name(), row.description(), row.deviceType(), config);
    }
}
