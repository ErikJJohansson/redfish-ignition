package org.redfishignition.simulator;

import java.util.List;

/**
 * One consistent set of published readings. Derived values (delta-T, delta-P,
 * heat removed) are computed from the same noisy flow/temperature readings
 * the sensors publish, so the energy balance a client checks closes the way
 * it would on a controller that computes heat from its own sensors.
 */
public record PhysicsSnapshot(
        double elapsedSeconds,
        double heatLoadKw,

        double secondaryFlowLitersPerMinute,
        double secondarySupplyCelsius,
        double secondaryReturnCelsius,
        double secondaryDeltaCelsius,
        double secondarySupplyKpa,
        double secondaryReturnKpa,
        double secondaryDeltaKpa,
        double secondaryHeatRemovedKw,
        double supplySetpointCelsius,
        double flowSetpointLitersPerMinute,
        double deltaPressureSetpointKpa,
        double deltaTemperatureSetpointCelsius,
        double returnTemperatureSetpointCelsius,

        double primaryFlowLitersPerMinute,
        double primarySupplyCelsius,
        double primaryReturnCelsius,
        double primaryDeltaCelsius,
        double primarySupplyKpa,
        double primaryReturnKpa,
        double primaryDeltaKpa,
        double primaryHeatRemovedKw,
        double primaryValvePercent,

        List<PumpSnapshot> pumps,
        double filterDeltaKpa,
        double filterServiceHours,
        double reservoirLevelPercent,
        double reservoirInternalKpa,
        double ambientCelsius,
        double humidityPercent,
        double dewPointCelsius,
        double powerWatts,
        double energyKwh,
        double coolantServiceHours) {

    public record PumpSnapshot(
            int id,
            double speedPercent,
            double speedRpm,
            boolean failed,
            boolean running,
            double serviceHours) {

        /** A healthy pump that is not commanded to run is the spare. */
        public boolean standby() {
            return !failed && !running;
        }
    }

    public PumpSnapshot pump(int id) {
        for (PumpSnapshot pump : pumps) {
            if (pump.id() == id) {
                return pump;
            }
        }
        throw new IllegalArgumentException("no pump " + id);
    }

    public boolean anyPumpFailed() {
        return pumps.stream().anyMatch(PumpSnapshot::failed);
    }
}
