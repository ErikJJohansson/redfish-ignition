package org.redfishignition.simulator;

/**
 * Which generation of Redfish tree the simulator publishes.
 *
 * <p>Real CDU firmware differs mostly in where leak detectors live, so the
 * client has to follow links and probe both locations. The third layout is
 * the uncomfortable possibility that a vendor never implemented
 * {@code ThermalEquipment} at all.
 */
public enum Layout {

    /** Current model: detectors under {@code Chassis.LeakDetectors} (2024.4+),
     *  {@code LeakDetection} carries detector groups as a rollup. */
    CURRENT,

    /** Pre-2024.4 firmware: no {@code Chassis.LeakDetectors}; the detector
     *  collection hangs off {@code CoolingUnit.LeakDetection} and the
     *  groups array is absent, so the collection is the only enumeration. */
    PRE_2024_4,

    /**
     * No {@code ThermalEquipment} at all: a chassis with sensors, leak
     * detectors and environment metrics, and nothing that calls itself a
     * cooling unit. The sensor set is the same one the full tree publishes,
     * which is a guess about what such firmware would expose — no real
     * chassis-only CDU has been seen yet. It exists so discovery can be
     * tested for "reports no thermal equipment cleanly", not as a claim
     * about any vendor's shape.
     */
    CHASSIS_ONLY
}
