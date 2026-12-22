package org.redfishignition.simulator;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * The thermal/hydraulic behaviour of one row CDU, with no HTTP or Redfish in
 * sight so it can be unit-tested directly.
 *
 * <p>Model, in one paragraph: the rack load (base + optional slow sine) goes
 * into the secondary (technology) loop, PG25 glycol. A duty pump under flow
 * control sets secondary flow; secondary supply temperature is regulated
 * toward its setpoint with a first-order lag, losing the argument when the
 * load exceeds capacity or flow collapses. Return temperature is supply
 * plus {@code load / (mass flow * cp)}, clamped when flow nearly stops, so
 * heat removed computed from the published readings is honest about a
 * stalled loop. The primary (facility) side moves the same heat plus a
 * little pump energy at a wider, valve-controlled flow. Pressures follow
 * flow squared; filter delta-P creeps up with run hours; the reservoir
 * drifts down slowly and faster during a leak.
 *
 * <p>This is plausible, not calibrated. Constants match the synthetic
 * fixture's operating point (32/44 C, 1472 L/min, 1180 kW secondary) so the
 * simulator and the static fixture describe the same imaginary CDU. Time
 * only moves through {@link #advance(Duration)}; sensor noise comes from a
 * seeded {@link Random}, so a fixed seed and tick sequence reproduce a run
 * exactly.
 */
public final class CduPhysics {

    // PG25 secondary coolant and facility water, as published in the tree.
    public static final double SECONDARY_DENSITY_KG_M3 = 1042.0;
    public static final double SECONDARY_CP_KJ_KG_K = 3.85;
    public static final double PRIMARY_DENSITY_KG_M3 = 998.0;
    public static final double PRIMARY_CP_KJ_KG_K = 4.18;

    public static final double CAPACITY_KW = 1500.0;
    public static final double SECONDARY_RATED_FLOW_LPM = 1800.0;
    public static final double PRIMARY_RATED_FLOW_LPM = 2600.0;

    /** Flow one pump delivers at 100% speed; 1472 L/min lands at ~78%. */
    private static final double PUMP_MAX_FLOW_LPM = 1887.0;
    private static final double PUMP_MAX_RPM = 3475.0;
    /** Duty-point secondary delta-P and filter delta-P at 1472 L/min, clean. */
    private static final double SECONDARY_DP_AT_DUTY_KPA = 240.0;
    private static final double FILTER_DP_AT_DUTY_KPA = 28.0;
    private static final double DUTY_FLOW_LPM = 1472.0;
    private static final double PRIMARY_DP_AT_DUTY_KPA = 130.0;
    private static final double PRIMARY_DUTY_FLOW_LPM = 2118.0;
    private static final double PRIMARY_SUPPLY_CELSIUS = 21.0;
    private static final double PRIMARY_TARGET_DELTA_K = 8.0;

    private static final double SUPPLY_TAU_SECONDS = 120.0;
    private static final double PUMP_RAMP_TAU_SECONDS = 8.0;
    private static final double PUMP_COAST_TAU_SECONDS = 2.0;
    private static final double PRIMARY_FLOW_TAU_SECONDS = 30.0;
    private static final double FAILOVER_DELAY_SECONDS = 5.0;
    /** No loop really holds a 90 K delta; past this the load simply is not removed. */
    private static final double MAX_DELTA_K = 30.0;

    private static final class Pump {
        final int id;
        double speedPercent;
        boolean failed;
        boolean running;
        double serviceHours;

        Pump(int id, double serviceHours) {
            this.id = id;
            this.serviceHours = serviceHours;
        }
    }

    private final Random noise;
    private final double noiseFraction;
    private final List<Pump> pumps = new ArrayList<>();

    private double elapsedSeconds;
    private double baseLoadKw;
    private double sineAmplitudeKw;
    private double sinePeriodSeconds;
    private double supplySetpointCelsius;
    private double flowSetpointLpm;
    private double deltaPressureSetpointKpa = 240.0;
    private double deltaTemperatureSetpointCelsius = 12.0;
    private double returnTemperatureSetpointCelsius = 44.0;

    private double supplyCelsius;
    private double primaryFlowLpm;
    private double filterDirtiness = 1.0;
    private double filterServiceHours = 2210.0;
    private double coolantServiceHours = 8210.0;
    private double reservoirLevelPercent = 72.0;
    private boolean leakActive;
    private double energyKwh = 198420.5;
    private double failoverInSeconds = -1.0;

    // Noise factors, redrawn once per advance() so repeated reads at the
    // same simulated instant agree with each other.
    private double nSecondaryFlow;
    private double nPrimaryFlow;
    private double nSupplyTempC;
    private double nPrimarySupplyTempC;
    private double nSecondaryPressure;
    private double nPrimaryPressure;
    private double nFilter;
    private double nLevel;
    private double nAmbientC;
    private double nHumidity;

    public CduPhysics(SimulatorConfig config) {
        this.noise = new Random(config.seed());
        this.noiseFraction = config.noisePercent() / 100.0;
        this.baseLoadKw = config.initialLoadKw();
        this.supplySetpointCelsius = config.supplySetpointCelsius();
        this.flowSetpointLpm = config.flowSetpointLitersPerMinute();
        this.supplyCelsius = supplySetpointCelsius;
        for (int i = 1; i <= config.pumpCount(); i++) {
            pumps.add(new Pump(i, 8210.0 - (i - 1) * 250.0));
        }
        Pump duty = pumps.get(0);
        duty.running = true;
        duty.speedPercent = speedForFlow(flowSetpointLpm);
        this.primaryFlowLpm = primaryFlowFor(baseLoadKw);
        redrawNoise();
    }

    // --- operator / test controls -------------------------------------------

    public synchronized void setHeatLoadKw(double kw) {
        if (kw < 0) {
            throw new IllegalArgumentException("heat load must not be negative");
        }
        baseLoadKw = kw;
    }

    /** Slow sinusoidal load swing around the base load; amplitude 0 turns it off. */
    public synchronized void setSineProfile(double amplitudeKw, Duration period) {
        if (amplitudeKw < 0) {
            throw new IllegalArgumentException("amplitude must not be negative");
        }
        if (amplitudeKw > 0 && (period == null || period.isZero() || period.isNegative())) {
            throw new IllegalArgumentException("sine profile needs a positive period");
        }
        sineAmplitudeKw = amplitudeKw;
        sinePeriodSeconds = period == null ? 0 : period.toMillis() / 1000.0;
    }

    public synchronized void setSupplySetpointCelsius(double celsius) {
        supplySetpointCelsius = celsius;
    }

    public synchronized void setFlowSetpointLitersPerMinute(double lpm) {
        flowSetpointLpm = lpm;
    }

    public synchronized void setDeltaPressureSetpointKpa(double kpa) {
        deltaPressureSetpointKpa = kpa;
    }

    public synchronized void setDeltaTemperatureSetpointCelsius(double celsius) {
        deltaTemperatureSetpointCelsius = celsius;
    }

    public synchronized void setReturnTemperatureSetpointCelsius(double celsius) {
        returnTemperatureSetpointCelsius = celsius;
    }

    /**
     * Trip a pump. If it was the duty pump, flow collapses, then a healthy
     * spare starts after a short failover delay and ramps flow back.
     */
    public synchronized void failPump(int id) {
        Pump pump = pumpById(id);
        boolean wasRunning = pump.running;
        pump.failed = true;
        pump.running = false;
        if (wasRunning && pumps.stream().anyMatch(p -> !p.failed && !p.running)) {
            failoverInSeconds = FAILOVER_DELAY_SECONDS;
        }
    }

    /** Return a pump to service as the spare; it does not steal duty back. */
    public synchronized void restorePump(int id) {
        Pump pump = pumpById(id);
        pump.failed = false;
        pump.running = false;
        if (pumps.stream().noneMatch(p -> p.running)) {
            pump.running = true;
        }
    }

    public synchronized void setLeakActive(boolean active) {
        leakActive = active;
    }

    /** Foul the filter now (delta-P roughly triples), or fit a clean one. */
    public synchronized void setFilterDirty(boolean dirty) {
        filterDirtiness = dirty ? 3.2 : 1.0;
        if (!dirty) {
            filterServiceHours = 0.0;
        }
    }

    public synchronized void setReservoirLevelPercent(double percent) {
        reservoirLevelPercent = clamp(percent, 0.0, 100.0);
    }

    // --- time ----------------------------------------------------------------

    /**
     * Move simulated time forward. First-order lags are integrated exactly
     * ({@code exp(-dt/tau)}), so a 30-day jump is stable and fast; substeps
     * only exist so failover delays and the sine profile stay honest.
     */
    public synchronized void advance(Duration duration) {
        double remaining = duration.toMillis() / 1000.0;
        if (remaining < 0) {
            throw new IllegalArgumentException("physics does not run backwards");
        }
        if (remaining == 0) {
            return;
        }
        double maxStep = remaining <= 7200.0 ? 5.0 : 60.0;
        while (remaining > 0) {
            double dt = Math.min(maxStep, remaining);
            step(dt);
            remaining -= dt;
        }
        redrawNoise();
    }

    private void step(double dt) {
        elapsedSeconds += dt;

        if (failoverInSeconds >= 0) {
            failoverInSeconds -= dt;
            if (failoverInSeconds <= 0) {
                failoverInSeconds = -1.0;
                pumps.stream().filter(p -> !p.failed && !p.running).findFirst()
                        .ifPresent(p -> p.running = true);
            }
        }

        for (Pump pump : pumps) {
            double target = pump.running ? speedForFlow(flowSetpointLpm) : 0.0;
            double tau = pump.failed ? PUMP_COAST_TAU_SECONDS : PUMP_RAMP_TAU_SECONDS;
            pump.speedPercent += (target - pump.speedPercent) * (1.0 - Math.exp(-dt / tau));
            if (pump.speedPercent > 1.0) {
                pump.serviceHours += dt / 3600.0;
            }
        }

        double loadKw = currentLoadKw();
        double flow = trueSecondaryFlowLpm();
        // Supply temperature: regulated, but overload and a collapsed loop
        // both push the equilibrium above setpoint.
        double equilibrium = supplySetpointCelsius
                + Math.max(0.0, loadKw - CAPACITY_KW) * 0.01
                + (flowSetpointLpm > 0
                        ? Math.max(0.0, (flowSetpointLpm - flow) / flowSetpointLpm) * 4.0
                        : 0.0);
        supplyCelsius += (equilibrium - supplyCelsius) * (1.0 - Math.exp(-dt / SUPPLY_TAU_SECONDS));

        double primaryTarget = primaryFlowFor(loadKw);
        primaryFlowLpm += (primaryTarget - primaryFlowLpm)
                * (1.0 - Math.exp(-dt / PRIMARY_FLOW_TAU_SECONDS));

        // Slow wear: filter fouls, hours accumulate, reservoir drifts.
        filterDirtiness += 0.001 * dt / 3600.0;
        filterServiceHours += dt / 3600.0;
        coolantServiceHours += dt / 3600.0;
        reservoirLevelPercent = clamp(
                reservoirLevelPercent - (leakActive ? 2.0 : 0.01) * dt / 3600.0, 0.0, 100.0);
        energyKwh += powerWatts() / 1000.0 * dt / 3600.0;
    }

    // --- readings --------------------------------------------------------------

    public synchronized PhysicsSnapshot snapshot() {
        double loadKw = currentLoadKw();

        double flow = Math.max(0.0, trueSecondaryFlowLpm() * (1.0 + nSecondaryFlow));
        double supply = supplyCelsius + nSupplyTempC;
        double delta = deltaFor(loadKw, flow, SECONDARY_DENSITY_KG_M3, SECONDARY_CP_KJ_KG_K);
        double heatKw = heatFor(flow, delta, SECONDARY_DENSITY_KG_M3, SECONDARY_CP_KJ_KG_K);
        double secondaryDp = SECONDARY_DP_AT_DUTY_KPA * square(flow / DUTY_FLOW_LPM)
                * (1.0 + nSecondaryPressure);
        double secondaryReturnKpa = 380.0 + 20.0 * (flow / DUTY_FLOW_LPM - 1.0);

        // Facility side carries the removed heat plus a slice of pump energy.
        double pumpKw = (powerWatts() - 2000.0) / 1000.0;
        double primaryHeatKw = heatKw + Math.max(0.0, pumpKw) * 0.15;
        double primaryFlow = Math.max(0.0, primaryFlowLpm * (1.0 + nPrimaryFlow));
        double primarySupply = PRIMARY_SUPPLY_CELSIUS + nPrimarySupplyTempC
                + 0.5 * Math.sin(2.0 * Math.PI * elapsedSeconds / 86400.0);
        double primaryDelta = deltaFor(primaryHeatKw, primaryFlow,
                PRIMARY_DENSITY_KG_M3, PRIMARY_CP_KJ_KG_K);
        double primaryHeatPublished = heatFor(primaryFlow, primaryDelta,
                PRIMARY_DENSITY_KG_M3, PRIMARY_CP_KJ_KG_K);
        double primaryDp = PRIMARY_DP_AT_DUTY_KPA * square(primaryFlow / PRIMARY_DUTY_FLOW_LPM)
                * (1.0 + nPrimaryPressure);
        double primaryReturnKpa = 650.0;

        double filterDp = FILTER_DP_AT_DUTY_KPA * filterDirtiness * square(flow / DUTY_FLOW_LPM)
                * (1.0 + nFilter);
        double ambient = 26.5 + nAmbientC
                + 1.5 * Math.sin(2.0 * Math.PI * elapsedSeconds / 86400.0 - 1.0);
        double humidity = clamp(38.0 + nHumidity - (ambient - 26.5) * 1.5, 5.0, 95.0);
        double level = clamp(reservoirLevelPercent * (1.0 + nLevel), 0.0, 100.0);

        List<PhysicsSnapshot.PumpSnapshot> pumpSnapshots = new ArrayList<>();
        for (Pump pump : pumps) {
            pumpSnapshots.add(new PhysicsSnapshot.PumpSnapshot(
                    pump.id,
                    pump.speedPercent,
                    pump.speedPercent / 100.0 * PUMP_MAX_RPM,
                    pump.failed,
                    pump.running,
                    pump.serviceHours));
        }

        return new PhysicsSnapshot(
                elapsedSeconds, loadKw,
                flow, supply, supply + delta, delta,
                secondaryReturnKpa + secondaryDp, secondaryReturnKpa, secondaryDp,
                heatKw, supplySetpointCelsius, flowSetpointLpm,
                deltaPressureSetpointKpa, deltaTemperatureSetpointCelsius,
                returnTemperatureSetpointCelsius,
                primaryFlow, primarySupply, primarySupply + primaryDelta, primaryDelta,
                primaryReturnKpa + primaryDp, primaryReturnKpa, primaryDp,
                primaryHeatPublished,
                clamp(primaryFlow / PRIMARY_RATED_FLOW_LPM * 79.0, 0.0, 100.0),
                List.copyOf(pumpSnapshots),
                filterDp, filterServiceHours,
                level, 120.0 + level * 0.4,
                ambient, humidity, dewPoint(ambient, humidity),
                powerWatts(), energyKwh, coolantServiceHours);
    }

    /** kW carried by a flow at a delta-T: m_dot * cp * dT. */
    public static double heatFor(double flowLpm, double deltaK, double densityKgM3, double cpKjKgK) {
        double kgPerSecond = flowLpm * (densityKgM3 / 1000.0) / 60.0;
        return kgPerSecond * cpKjKgK * deltaK;
    }

    private static double deltaFor(double loadKw, double flowLpm, double density, double cp) {
        if (flowLpm < 1.0) {
            return loadKw > 0 ? MAX_DELTA_K : 0.0;
        }
        return clamp(loadKw / heatFor(flowLpm, 1.0, density, cp), 0.0, MAX_DELTA_K);
    }

    private double currentLoadKw() {
        double load = baseLoadKw;
        if (sineAmplitudeKw > 0 && sinePeriodSeconds > 0) {
            load += sineAmplitudeKw * Math.sin(2.0 * Math.PI * elapsedSeconds / sinePeriodSeconds);
        }
        return Math.max(0.0, load);
    }

    private double trueSecondaryFlowLpm() {
        double total = 0.0;
        for (Pump pump : pumps) {
            total += pump.speedPercent / 100.0 * PUMP_MAX_FLOW_LPM;
        }
        // Two pumps in parallel do not deliver twice the flow into one loop.
        return Math.min(total, SECONDARY_RATED_FLOW_LPM * 1.1);
    }

    private double primaryFlowFor(double loadKw) {
        double flow = loadKw / heatFor(1.0, PRIMARY_TARGET_DELTA_K,
                PRIMARY_DENSITY_KG_M3, PRIMARY_CP_KJ_KG_K);
        return clamp(flow, 0.0, PRIMARY_RATED_FLOW_LPM);
    }

    private static double speedForFlow(double flowLpm) {
        return clamp(flowLpm / PUMP_MAX_FLOW_LPM * 100.0, 0.0, 100.0);
    }

    /** Controller draw plus pump cube law: ~28.4 kW at the duty point. */
    private double powerWatts() {
        double watts = 2000.0;
        for (Pump pump : pumps) {
            double s = pump.speedPercent / 100.0;
            watts += 55600.0 * s * s * s;
        }
        return watts;
    }

    /** Magnus approximation; the simulator may compute what a driver must not. */
    private static double dewPoint(double tempCelsius, double humidityPercent) {
        double a = 17.27;
        double b = 237.7;
        double alpha = a * tempCelsius / (b + tempCelsius) + Math.log(humidityPercent / 100.0);
        return b * alpha / (a - alpha);
    }

    private void redrawNoise() {
        nSecondaryFlow = gauss() * noiseFraction;
        nPrimaryFlow = gauss() * noiseFraction;
        nSupplyTempC = gauss() * noiseFraction * 25.0;        // 0.2% -> ~0.05 C sigma
        nPrimarySupplyTempC = gauss() * noiseFraction * 25.0;
        nSecondaryPressure = gauss() * noiseFraction;
        nPrimaryPressure = gauss() * noiseFraction;
        nFilter = gauss() * noiseFraction * 2.0;
        nLevel = gauss() * noiseFraction * 0.5;
        nAmbientC = gauss() * noiseFraction * 25.0;
        nHumidity = gauss() * noiseFraction * 100.0;
    }

    private double gauss() {
        return noiseFraction == 0 ? 0.0 : noise.nextGaussian();
    }

    private Pump pumpById(int id) {
        for (Pump pump : pumps) {
            if (pump.id == id) {
                return pump;
            }
        }
        throw new IllegalArgumentException("no pump " + id);
    }

    private static double square(double x) {
        return x * x;
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }
}
