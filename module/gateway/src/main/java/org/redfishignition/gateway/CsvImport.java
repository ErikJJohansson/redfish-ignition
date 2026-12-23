package org.redfishignition.gateway;

import com.inductiveautomation.ignition.common.util.ResourceUtil;
import org.redfishignition.core.model.CsvProvisioning;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Applying a provisioning CSV (docs/DESIGN.md section 10): validate the
 * whole file first, then apply row by row, with a per-row report. A bad
 * row fails that row, not the fleet, and never half-applies a device.
 *
 * <p>Rules, in the open:
 * <ul>
 *   <li><b>Create-only.</b> A name that already exists on the gateway is
 *       skipped by name, never overwritten. Re-running yesterday's fleet
 *       spreadsheet must not silently reconfigure running devices; edits
 *       belong in the config UI (or a future, separately gated update
 *       mode).</li>
 *   <li><b>Dry run is the same code path</b> minus the store write, so what
 *       it reports is what applying would do, including name collisions.</li>
 *   <li>Parse errors, mapping refusals (secret reference without a
 *       provider, device rulebook), illegal resource names and store
 *       failures are all rows in the report with their reasons. Only a
 *       file-level refusal (password column, unknown column, no header)
 *       refuses the whole import, and that comes from core's parser.</li>
 * </ul>
 *
 * <p>The store is an interface so every rule above tests without a
 * gateway; {@link GatewayCsvDeviceStore} is the platform half.
 */
public final class CsvImport {

    /** Where devices go. The gateway implementation pushes config resources. */
    public interface DeviceStore {
        boolean exists(String name);

        void create(CsvDeviceMapping.MappedDevice device) throws Exception;
    }

    public enum Outcome {
        CREATED,
        WOULD_CREATE,
        SKIPPED_EXISTS,
        REFUSED,
        FAILED
    }

    public record Row(String name, Outcome outcome, String detail) {
    }

    public record Report(boolean dryRun, List<Row> rows) {
        public long count(Outcome outcome) {
            return rows.stream().filter(r -> r.outcome() == outcome).count();
        }
    }

    private final DeviceStore store;

    public CsvImport(DeviceStore store) {
        this.store = Objects.requireNonNull(store, "store");
    }

    /**
     * @throws CsvProvisioning.CsvException when the file itself is unusable
     *                                      (password-shaped column, unknown
     *                                      column, missing header)
     */
    public Report importCsv(String csv, boolean dryRun) {
        CsvProvisioning.Result parsed = CsvProvisioning.parse(csv);
        List<Row> rows = new ArrayList<>();
        parsed.errors().forEach(error -> rows.add(new Row(
                error.name() == null || error.name().isBlank() ? "(line " + error.line() + ")"
                        : error.name(),
                Outcome.REFUSED,
                "line " + error.line() + ": " + String.join("; ", error.errors()))));

        // Validate-then-apply: every row maps (or refuses) before the
        // first device is created, so a mapping bug cannot leave a fleet
        // half-provisioned in file order.
        List<CsvDeviceMapping.MappedDevice> mapped = new ArrayList<>();
        for (CsvProvisioning.DeviceProvision row : parsed.devices()) {
            if (!ResourceUtil.isLegalName(row.name())) {
                rows.add(new Row(row.name(), Outcome.REFUSED,
                        "not a legal gateway resource name"));
                continue;
            }
            try {
                mapped.add(CsvDeviceMapping.map(row));
            } catch (IllegalArgumentException e) {
                rows.add(new Row(row.name(), Outcome.REFUSED, e.getMessage()));
            }
        }
        for (CsvDeviceMapping.MappedDevice device : mapped) {
            if (store.exists(device.name())) {
                rows.add(new Row(device.name(), Outcome.SKIPPED_EXISTS,
                        "a device with this name already exists; import is create-only, so this "
                                + device.deviceType().name().toLowerCase(java.util.Locale.ROOT)
                                + " row was not applied and the existing device's type and "
                                + "settings stand, whatever they are"));
                continue;
            }
            if (dryRun) {
                rows.add(new Row(device.name(), Outcome.WOULD_CREATE,
                        device.deviceType().name().toLowerCase(java.util.Locale.ROOT)
                                + " " + device.config().connection().address()));
                continue;
            }
            try {
                store.create(device);
                rows.add(new Row(device.name(), Outcome.CREATED,
                        device.deviceType().name().toLowerCase(java.util.Locale.ROOT)
                                + " " + device.config().connection().address()));
            } catch (Exception e) {
                rows.add(new Row(device.name(), Outcome.FAILED,
                        e.getMessage() == null ? e.toString() : e.getMessage()));
            }
        }
        return new Report(dryRun, List.copyOf(rows));
    }
}
