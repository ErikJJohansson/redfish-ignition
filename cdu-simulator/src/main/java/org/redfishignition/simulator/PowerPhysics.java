package org.redfishignition.simulator;

import org.redfishignition.simulator.PowerSimulatorConfig.Kind;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The electrical state behind {@link PowerSimulator}: loads that add up.
 *
 * <p>Accounting, stated once so tests can hold it to it: an outlet's current
 * is {@code P / (V * PF)} at its phase voltage; a branch is the plain sum of
 * its outlets (same phase, power factors within a few degrees — the vector
 * error is below metering accuracy and this is not a protection relay); a
 * phase is the sum of its branches; mains total is the outlets plus an 18 W
 * controller on L1. Energy integrates the same numbers, so kWh differences
 * over an interval close against the watts that were published. Initial
 * energy counters are sums too, not independent inventions.
 *
 * <p>Simplifications, also stated: loads are constant-power (a voltage sag
 * raises current, as a server PSU does); breaker tripping is a threshold,
 * not an I2t curve — above 130% of rating at a sync point it trips, 85-130%
 * is a Warning and stays on; transfer dead time is configurable simulated
 * time, not milliseconds of relay physics.
 */
final class PowerPhysics {

    static final double CONTROLLER_WATTS = 18.0;
    static final double NOMINAL_VOLTS = 230.0;

    record Branch(String id, int phase, double ratedAmps) { }

    static final class Outlet {
        final int id;
        final String branchId;
        final int phase;
        final double baseWatts;
        final double powerFactor;
        final String receptacle;
        final boolean empty;
        final double periodSeconds;
        final double phaseAngle;
        volatile boolean relayOn = true;
        volatile Double forcedWatts;
        double energyKwh;

        Outlet(int id, String branchId, int phase, double baseWatts, double pf,
               String receptacle, boolean empty) {
            this.id = id; this.branchId = branchId; this.phase = phase;
            this.baseWatts = baseWatts; this.powerFactor = pf;
            this.receptacle = receptacle; this.empty = empty;
            this.periodSeconds = 420.0 + (id * 137 % 960);
            this.phaseAngle = id * 1.7;
            // ~75 days of history at roughly the present load, varied per outlet.
            this.energyKwh = empty ? 0.0 : baseWatts * (1500.0 + (id * 61 % 700)) / 1000.0;
        }
    }

    /** One inlet. A PDU has one three-phase inlet; an ATS has two single-phase sources. */
    static final class Source {
        final String id;
        final double voltageOffset;
        final double frequencyHz;
        volatile boolean present = true;
        volatile double voltageFactor = 1.0;

        Source(String id, double voltageOffset, double frequencyHz) {
            this.id = id; this.voltageOffset = voltageOffset; this.frequencyHz = frequencyHz;
        }
    }

    final Kind kind;
    final List<Branch> branches = new ArrayList<>();
    final List<Outlet> outlets = new ArrayList<>();
    final List<Source> sources = new ArrayList<>();
    /** Branch Id -> BreakerState when not Normal (Tripped or Off). */
    final Map<String, String> breakerStates = new ConcurrentHashMap<>();
    final Set<String> nullSensors = ConcurrentHashMap.newKeySet();
    final Set<String> absentSensors = ConcurrentHashMap.newKeySet();

    private final Duration transferTime;
    private final Duration retransferDelay;
    private double elapsedSeconds;
    private double controllerKwh = CONTROLLER_WATTS * 1800.0 / 1000.0;
    private volatile double loadScale = 1.0;

    // ATS state. activeSourceId is null during the transfer dead time.
    private String activeSourceId;
    private String pendingSourceId;
    private double transferAtSeconds = Double.NaN;
    private double preferredBackAtSeconds = Double.NaN;
    volatile boolean retransferEnabled = true;
    volatile boolean autoTransferEnabled = true;
    private int transferCount;

    PowerPhysics(PowerSimulatorConfig config) {
        this.kind = config.kind();
        this.transferTime = config.transferTime();
        this.retransferDelay = config.retransferDelay();
        if (kind == Kind.RACK_PDU) {
            sources.add(new Source("AC1", 0.0, 50.02));
            // CB1..CB6 across L1/L2/L3 twice, six outlets each, the last a C19.
            for (int b = 0; b < 6; b++) {
                branches.add(new Branch("CB" + (b + 1), b % 3, 20.0));
            }
            Set<Integer> empty = Set.of(7, 19, 28, 34);
            for (int i = 1; i <= 36; i++) {
                Branch branch = branches.get((i - 1) / 6);
                boolean c19 = i % 6 == 0;
                double base = c19 ? 800.0 + (i * 37 % 150) : 170.0 + (i * 173 % 400);
                outlets.add(new Outlet(i, branch.id(), branch.phase(), base,
                        0.95 + (i % 5) * 0.01, c19 ? "IEC_60320_C19" : "IEC_60320_C13",
                        empty.contains(i)));
            }
            activeSourceId = "AC1";
        } else {
            sources.add(new Source("SourceA", 0.8, 50.02));
            sources.add(new Source("SourceB", -0.6, 49.98));
            branches.add(new Branch("CB1", 0, 16.0));
            branches.add(new Branch("CB2", 0, 16.0));
            Set<Integer> empty = Set.of(5, 11);
            for (int i = 1; i <= 12; i++) {
                Branch branch = branches.get((i - 1) / 6);
                boolean c19 = i % 6 == 0;
                double base = c19 ? 750.0 + (i * 37 % 150) : 170.0 + (i * 149 % 380);
                outlets.add(new Outlet(i, branch.id(), 0, base,
                        0.95 + (i % 5) * 0.01, c19 ? "IEC_60320_C19" : "IEC_60320_C13",
                        empty.contains(i)));
            }
            activeSourceId = "SourceA";
        }
    }

    // --- time -------------------------------------------------------------------

    synchronized void advance(Duration duration) {
        double seconds = duration.toNanos() / 1e9;
        // Integrate in bounded steps so sine loads and a mid-interval
        // transfer are not smeared into one sample. A day is ~17k steps of
        // cheap arithmetic; a year would be a test bug, but cap anyway.
        double step = Math.max(0.05, Math.min(5.0, seconds / 20000.0));
        double remaining = seconds;
        while (remaining > 1e-9) {
            double dt = Math.min(step, remaining);
            stepStateMachines();
            for (Outlet o : outlets) {
                o.energyKwh += outletWatts(o) * dt / 3_600_000.0;
            }
            if (powered()) {
                controllerKwh += CONTROLLER_WATTS * dt / 3_600_000.0;
            }
            elapsedSeconds += dt;
            remaining -= dt;
        }
        stepStateMachines();
        checkBreakers();
    }

    /** Transfers and retransfers, evaluated on simulated time only. */
    private void stepStateMachines() {
        if (kind != Kind.RACK_ATS) {
            return;
        }
        if (pendingSourceId != null && elapsedSeconds >= transferAtSeconds) {
            Source pending = source(pendingSourceId);
            activeSourceId = pending.present ? pendingSourceId : null;
            if (activeSourceId != null) {
                transferCount++;
            }
            pendingSourceId = null;
            transferAtSeconds = Double.NaN;
        }
        Source preferred = sources.get(0);
        if (activeSourceId != null && !activeSourceId.equals(preferred.id)
                && preferred.present && retransferEnabled && pendingSourceId == null) {
            if (Double.isNaN(preferredBackAtSeconds)) {
                preferredBackAtSeconds = elapsedSeconds;
            } else if (elapsedSeconds - preferredBackAtSeconds
                    >= retransferDelay.toNanos() / 1e9) {
                beginTransfer(preferred.id);
                preferredBackAtSeconds = Double.NaN;
            }
        } else if (!preferred.present) {
            preferredBackAtSeconds = Double.NaN;
        }
    }

    private void beginTransfer(String toSourceId) {
        activeSourceId = null; // dead time: outlets honestly read 0 V
        pendingSourceId = toSourceId;
        transferAtSeconds = elapsedSeconds + transferTime.toNanos() / 1e9;
    }

    /** Above 130% of breaker rating trips. A threshold, not an I2t curve. */
    private void checkBreakers() {
        for (Branch b : branches) {
            if (breakerNormal(b.id()) && branchAmps(b) > 1.30 * b.ratedAmps()) {
                breakerStates.put(b.id(), "Tripped");
            }
        }
    }

    // --- faults and controls ------------------------------------------------------

    synchronized void setSourcePresent(String id, boolean present) {
        Source s = source(id);
        if (s.present == present) {
            return;
        }
        s.present = present;
        if (kind == Kind.RACK_ATS && !present && id.equals(activeSourceId)) {
            Source other = sources.stream().filter(x -> !x.id.equals(id)).findFirst().orElseThrow();
            if (autoTransferEnabled && other.present) {
                beginTransfer(other.id);
            } else {
                activeSourceId = null; // nowhere to go; load is down, say so
            }
        }
        if (kind == Kind.RACK_ATS && present && activeSourceId == null
                && pendingSourceId == null && autoTransferEnabled) {
            beginTransfer(id); // first source back picks the load up
        }
    }

    synchronized void resetFaults() {
        breakerStates.clear();
        nullSensors.clear();
        absentSensors.clear();
        loadScale = 1.0;
        autoTransferEnabled = true;
        retransferEnabled = true;
        outlets.forEach(o -> { o.relayOn = true; o.forcedWatts = null; });
        sources.forEach(s -> s.voltageFactor = 1.0);
        // Sources come back through the state machine, not by fiat: a reset
        // during a transfer still transfers.
        for (Source s : sources) {
            setSourcePresent(s.id, true);
        }
        if (kind == Kind.RACK_PDU) {
            activeSourceId = "AC1";
        }
    }

    void setLoadScale(double scale) { this.loadScale = scale; }
    int transferCount() { return transferCount; }
    String activeSourceId() { return activeSourceId; }
    String preferredSourceId() { return sources.get(0).id; }
    boolean inTransfer() { return pendingSourceId != null; }
    double elapsedSeconds() { return elapsedSeconds; }

    Source source(String id) {
        return sources.stream().filter(s -> s.id.equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("no source " + id));
    }

    Branch branch(String id) {
        return branches.stream().filter(b -> b.id().equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("no branch " + id));
    }

    Outlet outlet(int id) {
        return outlets.stream().filter(o -> o.id == id).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("no outlet " + id));
    }

    boolean breakerNormal(String branchId) { return !breakerStates.containsKey(branchId); }
    String breakerState(String branchId) { return breakerStates.getOrDefault(branchId, "Normal"); }

    /** Load side has a live source (false in transfer dead time or total loss). */
    boolean powered() {
        if (kind == Kind.RACK_PDU) {
            return sources.get(0).present;
        }
        return activeSourceId != null && source(activeSourceId).present;
    }

    // --- readings -------------------------------------------------------------------

    /** Phase voltage on the load side; 0 when nothing is feeding it. */
    double phaseVolts(int phase) {
        if (!powered()) {
            return 0.0;
        }
        Source s = kind == Kind.RACK_PDU ? sources.get(0) : source(activeSourceId);
        double[] offsets = {1.5, -0.8, 0.6};
        double drift = 0.5 * Math.sin(2 * Math.PI * elapsedSeconds / 1800.0 + phase);
        return (NOMINAL_VOLTS + s.voltageOffset
                + (kind == Kind.RACK_PDU ? offsets[phase] : 0.0) + drift) * s.voltageFactor;
    }

    double sourceVolts(Source s) {
        return s.present ? (NOMINAL_VOLTS + s.voltageOffset) * s.voltageFactor : 0.0;
    }

    double frequencyHz() {
        if (!powered()) {
            return 0.0;
        }
        return (kind == Kind.RACK_PDU ? sources.get(0) : source(activeSourceId)).frequencyHz;
    }

    boolean outletEnergised(Outlet o) {
        return powered() && breakerNormal(o.branchId);
    }

    double outletWatts(Outlet o) {
        if (!outletEnergised(o) || !o.relayOn) {
            return 0.0;
        }
        if (o.forcedWatts != null) {
            return o.forcedWatts;
        }
        if (o.empty) {
            return 0.0;
        }
        double sine = 1.0 + 0.10 * Math.sin(
                2 * Math.PI * elapsedSeconds / o.periodSeconds + o.phaseAngle);
        return o.baseWatts * sine * loadScale;
    }

    double outletAmps(Outlet o) {
        double v = phaseVolts(o.phase);
        return v <= 0 ? 0.0 : outletWatts(o) / (v * o.powerFactor);
    }

    double outletVolts(Outlet o) {
        return outletEnergised(o) && o.relayOn ? phaseVolts(o.phase) : 0.0;
    }

    List<Outlet> branchOutlets(String branchId) {
        return outlets.stream().filter(o -> o.branchId.equals(branchId)).toList();
    }

    double branchWatts(Branch b) {
        return branchOutlets(b.id()).stream().mapToDouble(this::outletWatts).sum();
    }

    double branchAmps(Branch b) {
        return branchOutlets(b.id()).stream().mapToDouble(this::outletAmps).sum();
    }

    double branchKwh(Branch b) {
        return branchOutlets(b.id()).stream().mapToDouble(o -> o.energyKwh).sum();
    }

    double phaseWatts(int phase) {
        double w = branches.stream().filter(b -> b.phase() == phase)
                .mapToDouble(this::branchWatts).sum();
        return phase == 0 && powered() ? w + CONTROLLER_WATTS : w;
    }

    double phaseAmps(int phase) {
        double a = branches.stream().filter(b -> b.phase() == phase)
                .mapToDouble(this::branchAmps).sum();
        double v = phaseVolts(phase);
        return phase == 0 && v > 0 ? a + CONTROLLER_WATTS / v : a;
    }

    double phaseKwh(int phase) {
        double k = branches.stream().filter(b -> b.phase() == phase)
                .mapToDouble(this::branchKwh).sum();
        return phase == 0 ? k + controllerKwh : k;
    }

    double totalWatts() {
        return outlets.stream().mapToDouble(this::outletWatts).sum()
                + (powered() ? CONTROLLER_WATTS : 0.0);
    }

    double totalKwh() {
        return outlets.stream().mapToDouble(o -> o.energyKwh).sum() + controllerKwh;
    }

    /** Weighted power factor of what is actually drawing; 1.0 at no load. */
    double totalPowerFactor() {
        double w = 0, va = 0;
        for (Outlet o : outlets) {
            double p = outletWatts(o);
            w += p; va += p / o.powerFactor;
        }
        return va <= 0 ? 1.0 : w / va;
    }

    double capacityVa() { return kind == Kind.RACK_PDU ? 22170.0 : 7360.0; }
    double ratedMainsAmps() { return kind == Kind.RACK_PDU ? 32.0 : 32.0; }

    // Environment: a rack inlet that breathes a little over half an hour.
    double ambientCelsius() {
        return 24.0 + 1.2 * Math.sin(2 * Math.PI * elapsedSeconds / 1800.0);
    }

    double humidityPercent() {
        return 42.0 - 3.0 * Math.sin(2 * Math.PI * elapsedSeconds / 1800.0);
    }

    /** Magnus approximation; a sensor would compute the same lie. */
    double dewPointCelsius() {
        double t = ambientCelsius(), rh = humidityPercent();
        double a = Math.log(rh / 100.0) + 17.625 * t / (243.04 + t);
        return 243.04 * a / (17.625 - a);
    }
}
