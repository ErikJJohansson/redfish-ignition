package org.redfishignition.core.model;

/**
 * The power write path, in full: it refuses, by name.
 *
 * <p>Outlet switching, breaker control, shunt trip, transfer control and
 * power-restore policy are all one HTTP action away in the schema, and every
 * one of them can drop a rack. Metering earns trust first; writes are
 * deferred until their semantics — opt-in shape, allowlist, confirmation,
 * audit — are decided, not merely implemented (docs/POWER-WRITES.md, which
 * records the candidate design and states plainly that it is not approved).
 *
 * <p>This class exists so the refusal is a named, tested behaviour the
 * module can bind to, rather than an absence a future chunk might fill in
 * casually. There is no flag that turns it on, and {@code writesEnabled} in
 * {@link ModelConfig} does not reach it: a config field borrowed from
 * cooling setpoints must never be able to switch an outlet.
 */
public final class PowerWrites {

    /** The write classes the schema offers and this driver declines. */
    public enum Action {
        OUTLET_POWER_CONTROL("outlet switching (#Outlet.PowerControl)"),
        OUTLET_GROUP_POWER_CONTROL("outlet-group switching (#OutletGroup.PowerControl)"),
        CIRCUIT_POWER_CONTROL("circuit power control (#Circuit.PowerControl)"),
        BREAKER_CONTROL("breaker control / shunt trip (#Circuit.BreakerControl)"),
        TRANSFER_CONTROL("transfer control (#PowerDistribution.TransferControl)"),
        UNIT_POWER_CONTROL("unit power control (#PowerDistribution.PowerControl)"),
        POWER_RESTORE_POLICY("power restore policy"),
        RESET_METRICS("metrics reset"),
        CONFIGURATION("configuration writes (labels, delays, criteria)");

        private final String label;

        Action(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    /** A refusal with its reason, shaped like the cooling writer's result. */
    public record Result(boolean refused, String detail) {
    }

    private PowerWrites() {
    }

    /**
     * Refuse one write, naming the action and the gate. Every power write
     * route in the module lands here until docs/POWER-WRITES.md is approved
     * and superseded by a decision entry.
     */
    public static Result refuse(Action action, String target) {
        return new Result(true, action.label() + " is deferred and disabled in this driver: "
                + "rack power is read-only metering until the write semantics in "
                + "docs/POWER-WRITES.md are decided and approved. Nothing was sent"
                + (target == null || target.isBlank() ? "." : " to " + target + "."));
    }

    /** Refuse a tag write by path: no power tag is writable, whatever it names. */
    public static Result refuseTagWrite(String tagPath) {
        return new Result(true, "power tags are read-only: " + tagPath
                + " cannot be written. Outlet switching and every other power write are "
                + "deferred (docs/POWER-WRITES.md). Nothing was sent.");
    }
}
