package org.redfishignition.simulator;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.redfishignition.simulator.PowerPhysics.Branch;
import org.redfishignition.simulator.PowerPhysics.Outlet;
import org.redfishignition.simulator.PowerPhysics.Source;
import org.redfishignition.simulator.PowerSimulatorConfig.Kind;
import org.redfishignition.simulator.PowerSimulatorConfig.MainsLayout;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.DoubleSupplier;
import java.util.function.Supplier;

import static org.redfishignition.simulator.Resources.JSON;
import static org.redfishignition.simulator.Resources.base;
import static org.redfishignition.simulator.Resources.collection;
import static org.redfishignition.simulator.Resources.link;
import static org.redfishignition.simulator.Resources.round;
import static org.redfishignition.simulator.Resources.status;

/**
 * Builds the power JSON tree from {@link PowerPhysics}. Property names,
 * excerpt shapes and enum values follow docs/SCHEMA-NOTES-POWER.md, checked
 * against the published DMTF schemas; the operating point matches the
 * synthetic fixtures, so static and live describe the same imaginary gear.
 *
 * <p>Readings are inline sensor excerpts on the circuit/outlet that owns
 * them. The optional sensor-resource mode additionally publishes each
 * electrical reading as a {@code Sensor} resource and points the excerpt's
 * {@code DataSourceUri} at it — same numbers, two vendor shapes.
 */
final class PowerResources {

    static final String ROOT = "/redfish/v1";
    static final String EQUIPMENT = ROOT + "/PowerEquipment";
    static final String CHASSIS_COLLECTION = ROOT + "/Chassis";
    static final String MANAGERS = ROOT + "/Managers";
    static final String SESSION_SERVICE = ROOT + "/SessionService";
    static final String SESSIONS = SESSION_SERVICE + "/Sessions";
    static final List<String> ENV_SENSORS = List.of("InletTemperature", "InletHumidity", "DewPoint");

    private final PowerSimulator sim;
    private final PowerPhysics p;
    private final boolean pdu;

    PowerResources(PowerSimulator sim) {
        this.sim = sim;
        this.p = sim.physics();
        this.pdu = p.kind == Kind.RACK_PDU;
    }

    String collectionUri() { return EQUIPMENT + (pdu ? "/RackPDUs" : "/TransferSwitches"); }
    String unit() { return collectionUri() + "/1"; }
    String chassis() { return CHASSIS_COLLECTION + (pdu ? "/PDU1" : "/ATS1"); }
    String manager() { return MANAGERS + (pdu ? "/PDU1" : "/ATS1"); }
    String mains(String id) { return unit() + "/Mains/" + id; }
    String branchUri(String id) { return unit() + "/Branches/" + id; }
    String outletUri(int id) { return unit() + "/Outlets/" + id; }
    String groupUri(String id) { return unit() + "/OutletGroups/" + id; }
    String sensorUri(String id) { return chassis() + "/Sensors/" + id; }

    List<String> mainsIds() {
        if (!pdu) {
            return p.sources.stream().map(s -> s.id).toList();
        }
        return sim.config().mainsLayout() == MainsLayout.PER_PHASE
                ? List.of("L1", "L2", "L3") : List.of("AC1");
    }

    record GroupDef(String id, String name, int from, int to) { }

    List<GroupDef> groups() {
        return pdu
                ? List.of(new GroupDef("Compute", "Compute", 1, 18),
                          new GroupDef("Storage", "Storage", 19, 36))
                : List.of(new GroupDef("Network", "Network", 1, 6),
                          new GroupDef("Compute", "Compute", 7, 12));
    }

    /** One electrical reading, for the sensor-resource mode. */
    record ElectricalSensor(String id, String name, String type, String units,
                            int decimals, DoubleSupplier value) { }

    List<ElectricalSensor> electricalSensors() {
        List<ElectricalSensor> out = new ArrayList<>();
        for (Outlet o : p.outlets) {
            out.add(new ElectricalSensor("Outlet" + o.id + "Power", "Outlet " + o.id + " Power",
                    "Power", "W", 1, () -> p.outletWatts(o)));
            out.add(new ElectricalSensor("Outlet" + o.id + "Current", "Outlet " + o.id + " Current",
                    "Current", "A", 2, () -> p.outletAmps(o)));
            out.add(new ElectricalSensor("Outlet" + o.id + "Energy", "Outlet " + o.id + " Energy",
                    "EnergykWh", "kW.h", 3, () -> o.energyKwh));
        }
        for (Branch b : p.branches) {
            out.add(new ElectricalSensor(b.id() + "Power", b.id() + " Power",
                    "Power", "W", 1, () -> p.branchWatts(b)));
            out.add(new ElectricalSensor(b.id() + "Current", b.id() + " Current",
                    "Current", "A", 2, () -> p.branchAmps(b)));
            out.add(new ElectricalSensor(b.id() + "Energy", b.id() + " Energy",
                    "EnergykWh", "kW.h", 3, () -> p.branchKwh(b)));
        }
        out.add(new ElectricalSensor("TotalPower", "Total Power", "Power", "W", 1, p::totalWatts));
        out.add(new ElectricalSensor("TotalEnergy", "Total Energy", "EnergykWh", "kW.h", 3, p::totalKwh));
        return out;
    }

    Map<String, Supplier<ObjectNode>> routes() {
        Map<String, Supplier<ObjectNode>> r = new LinkedHashMap<>();
        r.put(ROOT, this::serviceRoot);
        r.put(EQUIPMENT, this::equipment);
        r.put(collectionUri(), () -> collection(
                "#PowerDistributionCollection.PowerDistributionCollection",
                pdu ? "RackPDUs" : "TransferSwitches", pdu ? "Rack PDUs" : "Transfer Switches",
                collectionUri(), List.of(unit())));
        r.put(unit(), this::unitNode);
        r.put(unit() + "/Mains", () -> collection("#CircuitCollection.CircuitCollection",
                "Mains", "Mains", unit() + "/Mains", mainsIds().stream().map(this::mains).toList()));
        for (String id : mainsIds()) {
            r.put(mains(id), () -> mainsNode(id));
        }
        r.put(unit() + "/Branches", () -> collection("#CircuitCollection.CircuitCollection",
                "Branches", "Branches", unit() + "/Branches",
                p.branches.stream().map(b -> branchUri(b.id())).toList()));
        for (Branch b : p.branches) {
            r.put(branchUri(b.id()), () -> branchNode(b));
        }
        r.put(unit() + "/Outlets", () -> collection("#OutletCollection.OutletCollection",
                "Outlets", "Outlets", unit() + "/Outlets",
                p.outlets.stream().map(o -> outletUri(o.id)).toList()));
        for (Outlet o : p.outlets) {
            r.put(outletUri(o.id), () -> outletNode(o));
        }
        r.put(unit() + "/OutletGroups", () -> collection(
                "#OutletGroupCollection.OutletGroupCollection", "OutletGroups", "Outlet Groups",
                unit() + "/OutletGroups", groups().stream().map(g -> groupUri(g.id())).toList()));
        for (GroupDef g : groups()) {
            r.put(groupUri(g.id()), () -> groupNode(g));
        }
        r.put(unit() + "/Metrics", this::metrics);
        r.put(CHASSIS_COLLECTION, () -> collection("#ChassisCollection.ChassisCollection",
                "Chassis", "Chassis", CHASSIS_COLLECTION, List.of(chassis())));
        r.put(chassis(), this::chassisNode);
        // Electrical sensor resources hang off the Chassis, DMTF-mockup style;
        // the schema also allows PowerDistribution.Sensors, and a client
        // following DataSourceUri should not care which it got.
        List<ElectricalSensor> electrical =
                sim.config().sensorResources() ? electricalSensors() : List.of();
        List<String> sensorUris = new ArrayList<>(
                ENV_SENSORS.stream().map(id -> chassis() + "/Sensors/" + id).toList());
        electrical.forEach(s -> sensorUris.add(sensorUri(s.id())));
        r.put(chassis() + "/Sensors", () -> collection("#SensorCollection.SensorCollection",
                "Sensors", "Sensors", chassis() + "/Sensors", sensorUris));
        for (String id : ENV_SENSORS) {
            r.put(chassis() + "/Sensors/" + id, () -> envSensor(id));
        }
        for (ElectricalSensor s : electrical) {
            r.put(sensorUri(s.id()), () -> electricalSensor(s));
        }
        r.put(chassis() + "/EnvironmentMetrics", this::environmentMetrics);
        r.put(MANAGERS, () -> collection("#ManagerCollection.ManagerCollection",
                "Managers", "Managers", MANAGERS, List.of(manager())));
        r.put(manager(), this::managerNode);
        r.put(SESSION_SERVICE, this::sessionService);
        r.put(SESSIONS, () -> collection("#SessionCollection.SessionCollection",
                "Sessions", "Sessions", SESSIONS,
                sim.sessionIds().stream().map(id -> SESSIONS + "/" + id).toList()));
        for (String id : sim.sessionIds()) {
            r.put(SESSIONS + "/" + id, () -> sim.sessionNodeFor(id));
        }
        return r;
    }

    // --- root and unit ------------------------------------------------------------

    private ObjectNode serviceRoot() {
        ObjectNode root = base("#ServiceRoot.v1_22_0.ServiceRoot", "RootService",
                (pdu ? "Rack PDU" : "Rack ATS") + " Redfish Service", ROOT);
        root.put("RedfishVersion", "1.20.0");
        root.put("UUID", pdu ? "3f2504e0-4f89-41d3-9a0c-0305e82c3402"
                             : "3f2504e0-4f89-41d3-9a0c-0305e82c3403");
        root.put("Vendor", "Example Power");
        root.put("Product", pdu ? "PDU-40032" : "ATS-23032");
        ObjectNode features = root.putObject("ProtocolFeaturesSupported");
        features.put("FilterQuery", false);
        features.put("SelectQuery", true);
        features.put("ExcerptQuery", true);
        features.put("OnlyMemberQuery", true);
        if (sim.expandMode() != ExpandMode.NOT_SUPPORTED_501) {
            ObjectNode expand = features.putObject("ExpandQuery");
            expand.put("Links", true);
            expand.put("NoLinks", true);
            expand.put("ExpandAll", true);
            expand.put("Levels", true);
            expand.put("MaxLevels", 4);
        }
        link(root, "PowerEquipment", EQUIPMENT);
        link(root, "Chassis", CHASSIS_COLLECTION);
        link(root, "Managers", MANAGERS);
        link(root, "SessionService", SESSION_SERVICE);
        link(root.putObject("Links"), "Sessions", SESSIONS);
        return root;
    }

    private ObjectNode equipment() {
        ObjectNode node = base("#PowerEquipment.v1_2_3.PowerEquipment", "PowerEquipment",
                "Power Equipment", EQUIPMENT);
        node.set("Status", status("Enabled", unitHealth()));
        link(node, pdu ? "RackPDUs" : "TransferSwitches", collectionUri());
        return node;
    }

    private ObjectNode unitNode() {
        ObjectNode node = base("#PowerDistribution.v1_7_0.PowerDistribution", "1",
                pdu ? "Rack PDU 1" : "Rack ATS 1", unit());
        node.put("EquipmentType", pdu ? "RackPDU" : "AutomaticTransferSwitch");
        node.put("Manufacturer", "Example Power");
        node.put("Model", pdu ? "PDU-40032-36" : "ATS-23032-12");
        node.put("SerialNumber", pdu ? "SYN-PDU-0001" : "SYN-ATS-0001");
        node.put("PartNumber", pdu ? "PDU40032-A" : "ATS23032-A");
        node.put("FirmwareVersion", "3.1.0");
        node.put("Version", "B1");
        node.put("PowerCapacityVA", (long) p.capacityVa());
        ObjectNode st = status("Enabled", unitHealth());
        st.put("HealthRollup", unitHealth());
        ArrayNode conditions = conditions();
        if (!conditions.isEmpty()) {
            st.set("Conditions", conditions);
        }
        node.set("Status", st);
        link(node, "Mains", unit() + "/Mains");
        link(node, "Branches", unit() + "/Branches");
        link(node, "Outlets", unit() + "/Outlets");
        link(node, "OutletGroups", unit() + "/OutletGroups");
        link(node, "Metrics", unit() + "/Metrics");
        if (!pdu) {
            ObjectNode redundancy = node.putObject("MainsRedundancy");
            redundancy.put("RedundancyType", "Failover");
            redundancy.put("MinNeededInGroup", 1);
            redundancy.put("MaxSupportedInGroup", 2);
            ArrayNode group = redundancy.putArray("RedundancyGroup");
            p.sources.forEach(s -> group.addObject().put("@odata.id", mains(s.id)));
            redundancy.set("Status", status("Enabled", redundancyHealth()));
            ObjectNode transfer = node.putObject("TransferConfiguration");
            if (p.activeSourceId() == null) {
                transfer.putNull("ActiveMainsId");
            } else {
                transfer.put("ActiveMainsId", p.activeSourceId());
            }
            transfer.put("PreferredMainsId", p.preferredSourceId());
            transfer.put("AutoTransferEnabled", p.autoTransferEnabled);
            transfer.put("RetransferEnabled", p.retransferEnabled);
            transfer.put("RetransferDelaySeconds",
                    (long) sim.config().retransferDelay().toSeconds());
            transfer.put("ClosedTransitionAllowed", false);
            transfer.put("TransferInhibit", false);
        }
        ObjectNode links = node.putObject("Links");
        links.putArray("Chassis").addObject().put("@odata.id", chassis());
        links.putArray("ManagedBy").addObject().put("@odata.id", manager());
        return node;
    }

    private ArrayNode conditions() {
        ArrayNode out = JSON.createArrayNode();
        p.breakerStates.forEach((id, state) -> {
            ObjectNode c = out.addObject();
            c.put("MessageId", "Power.1.0.Breaker" + state);
            c.put("Message", "Breaker " + id + " is " + state.toLowerCase());
            c.put("Severity", "Tripped".equals(state) ? "Critical" : "Warning");
            c.putObject("OriginOfCondition").put("@odata.id", branchUri(id));
        });
        for (Source s : p.sources) {
            if (!s.present) {
                ObjectNode c = out.addObject();
                c.put("MessageId", "Power.1.0.SourceLost");
                c.put("Message", "Source " + s.id + " is not present");
                c.put("Severity", p.powered() ? "Warning" : "Critical");
                c.putObject("OriginOfCondition").put("@odata.id",
                        pdu ? mains(mainsIds().get(0)) : mains(s.id));
            }
        }
        return out;
    }

    // --- circuits -------------------------------------------------------------------

    private ObjectNode mainsNode(String id) {
        if (!pdu) {
            return sourceNode(p.source(id));
        }
        return sim.config().mainsLayout() == MainsLayout.PER_PHASE
                ? phaseNode(id) : polyphaseNode();
    }

    private ObjectNode polyphaseNode() {
        ObjectNode node = circuitBase("AC1", "Mains AC1", mains("AC1"), "Mains");
        node.put("ElectricalContext", "Total");
        node.put("PhaseWiringType", "ThreePhase5Wire");
        node.put("NominalVoltage", "AC400V");
        node.put("PlugType", "IEC_60309_532P6");
        node.put("RatedCurrentAmps", p.ratedMainsAmps());
        node.put("NominalFrequencyHz", 50.0);
        commonCircuit(node, p.powered());
        node.set("PowerWatts", powerExcerpt(p.totalWatts(), p.totalPowerFactor(), "TotalPower"));
        node.set("EnergykWh", excerpt(p.totalKwh(), 3, "TotalEnergy"));
        node.set("FrequencyHz", excerpt(p.frequencyHz(), 2, null));
        double maxAmps = 0, minAmps = Double.MAX_VALUE, sum = 0;
        ObjectNode currents = node.putObject("PolyPhaseCurrentAmps");
        ObjectNode voltages = node.putObject("PolyPhaseVoltage");
        ObjectNode powers = node.putObject("PolyPhasePowerWatts");
        ObjectNode energies = node.putObject("PolyPhaseEnergykWh");
        for (int phase = 0; phase < 3; phase++) {
            double amps = p.phaseAmps(phase);
            maxAmps = Math.max(maxAmps, amps);
            minAmps = Math.min(minAmps, amps);
            sum += amps;
            currents.set("Line" + (phase + 1), excerpt(amps, 2, null));
            voltages.set("Line" + (phase + 1) + "ToNeutral",
                    excerpt(p.phaseVolts(phase), 1, null));
            powers.set("Line" + (phase + 1) + "ToNeutral",
                    excerpt(p.phaseWatts(phase), 1, null));
            energies.set("Line" + (phase + 1) + "ToNeutral",
                    excerpt(p.phaseKwh(phase), 3, null));
        }
        String[] pairs = {"Line1ToLine2", "Line2ToLine3", "Line3ToLine1"};
        for (int i = 0; i < 3; i++) {
            double a = p.phaseVolts(i), b = p.phaseVolts((i + 1) % 3);
            // 120 degrees apart: |Va - Vb| with the angle, not a guessed 400.
            voltages.set(pairs[i], excerpt(Math.sqrt(a * a + b * b + a * b), 1, null));
        }
        node.set("PowerLoadPercent", excerpt(maxAmps / p.ratedMainsAmps() * 100.0, 1, null));
        node.set("UnbalancedCurrentPercent",
                excerpt(sum <= 0 ? 0.0 : (maxAmps - minAmps) / (sum / 3.0) * 100.0, 1, null));
        node.set("Status", status(p.powered() ? "Enabled" : "UnavailableOffline",
                p.powered() ? "OK" : "Critical"));
        return node;
    }

    private ObjectNode phaseNode(String id) {
        int phase = Integer.parseInt(id.substring(1)) - 1;
        ObjectNode node = circuitBase(id, "Mains " + id, mains(id), "Mains");
        node.put("ElectricalContext", "Line" + (phase + 1) + "ToNeutral");
        node.put("PhaseWiringType", "ThreePhase5Wire");
        node.put("NominalVoltage", "AC400V");
        node.put("RatedCurrentAmps", p.ratedMainsAmps());
        node.put("NominalFrequencyHz", 50.0);
        commonCircuit(node, p.powered());
        node.set("CurrentAmps", excerpt(p.phaseAmps(phase), 2, null));
        node.set("Voltage", excerpt(p.phaseVolts(phase), 1, null));
        node.set("PowerWatts", excerpt(p.phaseWatts(phase), 1, null));
        node.set("EnergykWh", excerpt(p.phaseKwh(phase), 3, null));
        node.set("FrequencyHz", excerpt(p.frequencyHz(), 2, null));
        node.set("PowerLoadPercent",
                excerpt(p.phaseAmps(phase) / p.ratedMainsAmps() * 100.0, 1, null));
        node.set("Status", status(p.powered() ? "Enabled" : "UnavailableOffline",
                p.powered() ? "OK" : "Critical"));
        return node;
    }

    private ObjectNode sourceNode(Source s) {
        boolean active = s.id.equals(p.activeSourceId());
        ObjectNode node = circuitBase(s.id, "Mains " + s.id, mains(s.id), "Mains");
        node.put("ElectricalContext", "Line1ToNeutral");
        node.put("PhaseWiringType", "OnePhase3Wire");
        node.put("NominalVoltage", "AC230V");
        node.put("RatedCurrentAmps", p.ratedMainsAmps());
        node.put("NominalFrequencyHz", 50.0);
        node.put("VoltageType", "AC");
        node.put("PowerState", active ? "On" : "Off");
        node.put("PowerEnabled", s.present);
        // Voltage and frequency are the source's own, present or not carrying
        // load; current and power are only nonzero on the source that is.
        node.set("Voltage", excerpt(p.sourceVolts(s), 1, null));
        node.set("FrequencyHz", excerpt(s.present ? s.frequencyHz : 0.0, 2, null));
        node.set("CurrentAmps", excerpt(active ? p.phaseAmps(0) : 0.0, 2, null));
        node.set("PowerWatts", active
                ? powerExcerpt(p.totalWatts(), p.totalPowerFactor(), "TotalPower")
                : excerpt(0.0, 1, null));
        if (active) {
            node.set("EnergykWh", excerpt(p.totalKwh(), 3, "TotalEnergy"));
        }
        node.set("PowerLoadPercent",
                excerpt(active ? p.phaseAmps(0) / p.ratedMainsAmps() * 100.0 : 0.0, 1, null));
        node.set("Status", status(
                !s.present ? "Disabled" : active ? "Enabled" : "StandbySpare",
                s.present ? "OK" : "Warning"));
        return node;
    }

    private ObjectNode branchNode(Branch b) {
        ObjectNode node = circuitBase(b.id(), "Branch " + b.id(), branchUri(b.id()), "Branch");
        node.put("ElectricalContext", "Line" + (b.phase() + 1) + "ToNeutral");
        node.put("PhaseWiringType", pdu ? "ThreePhase5Wire" : "OnePhase3Wire");
        node.put("NominalVoltage", "AC230V");
        node.put("RatedCurrentAmps", b.ratedAmps());
        node.put("BreakerState", p.breakerState(b.id()));
        boolean live = p.powered() && p.breakerNormal(b.id());
        commonCircuit(node, live);
        node.set("CurrentAmps", excerpt(p.branchAmps(b), 2, b.id() + "Current"));
        node.set("Voltage", excerpt(live ? p.phaseVolts(b.phase()) : 0.0, 1, null));
        node.set("PowerWatts", excerpt(p.branchWatts(b), 1, b.id() + "Power"));
        node.set("EnergykWh", excerpt(p.branchKwh(b), 3, b.id() + "Energy"));
        node.set("FrequencyHz", excerpt(live ? p.frequencyHz() : 0.0, 2, null));
        node.set("PowerLoadPercent", excerpt(p.branchAmps(b) / b.ratedAmps() * 100.0, 1, null));
        node.set("Status", status("Off".equals(p.breakerState(b.id())) ? "Disabled" : "Enabled",
                branchHealth(b)));
        ObjectNode actions = node.putObject("Actions");
        action(actions, "#Circuit.BreakerControl", branchUri(b.id()) + "/Actions/Circuit.BreakerControl");
        action(actions, "#Circuit.ResetMetrics", branchUri(b.id()) + "/Actions/Circuit.ResetMetrics");
        ArrayNode outlets = node.putObject("Links").putArray("Outlets");
        p.branchOutlets(b.id()).forEach(o -> outlets.addObject().put("@odata.id", outletUri(o.id)));
        node.withObject("/Links").put("Outlets@odata.count", p.branchOutlets(b.id()).size());
        return node;
    }

    private ObjectNode circuitBase(String id, String name, String uri, String type) {
        ObjectNode node = base("#Circuit.v1_10_0.Circuit", id, name, uri);
        node.put("CircuitType", type);
        return node;
    }

    private void commonCircuit(ObjectNode node, boolean live) {
        node.put("VoltageType", "AC");
        node.put("PowerState", live ? "On" : "Off");
        node.put("PowerEnabled", live);
    }

    // --- outlets, groups, metrics ----------------------------------------------------

    private ObjectNode outletNode(Outlet o) {
        ObjectNode node = base("#Outlet.v1_5_0.Outlet", String.valueOf(o.id),
                "Outlet " + o.id, outletUri(o.id));
        node.put("OutletType", o.receptacle);
        node.put("ElectricalContext", "Line" + (o.phase + 1) + "ToNeutral");
        node.put("PhaseWiringType", pdu ? "ThreePhase5Wire" : "OnePhase3Wire");
        node.put("NominalVoltage", "AC230V");
        node.put("VoltageType", "AC");
        node.put("RatedCurrentAmps", o.receptacle.endsWith("C19") ? 16.0 : 10.0);
        boolean energised = p.outletEnergised(o);
        // PowerState Off conflates relay off, breaker open and source gone,
        // because that is what the schema (and shipping firmware) publishes.
        // BreakerState and the mains are where the cause lives.
        node.put("PowerState", energised && o.relayOn ? "On" : "Off");
        node.put("PowerEnabled", energised);
        node.put("PowerRestorePolicy", "LastState");
        node.put("PowerOnDelaySeconds", 0);
        node.put("PowerOffDelaySeconds", 0);
        node.set("Voltage", excerpt(p.outletVolts(o), 1, null));
        node.set("CurrentAmps", excerpt(p.outletAmps(o), 2, "Outlet" + o.id + "Current"));
        node.set("PowerWatts", powerExcerpt(p.outletWatts(o), o.powerFactor,
                "Outlet" + o.id + "Power"));
        node.set("EnergykWh", excerpt(o.energyKwh, 3, "Outlet" + o.id + "Energy"));
        node.set("FrequencyHz", excerpt(energised && o.relayOn ? p.frequencyHz() : 0.0, 2, null));
        node.set("PowerLoadPercent", excerpt(
                p.outletAmps(o) / (o.receptacle.endsWith("C19") ? 16.0 : 10.0) * 100.0, 1, null));
        node.set("Status", status("Enabled",
                "Tripped".equals(p.breakerState(o.branchId)) ? "Critical" : "OK"));
        ObjectNode actions = node.putObject("Actions");
        action(actions, "#Outlet.PowerControl", outletUri(o.id) + "/Actions/Outlet.PowerControl");
        action(actions, "#Outlet.ResetMetrics", outletUri(o.id) + "/Actions/Outlet.ResetMetrics");
        link(node.putObject("Links"), "BranchCircuit", branchUri(o.branchId));
        return node;
    }

    private ObjectNode groupNode(GroupDef g) {
        List<Outlet> members = p.outlets.stream()
                .filter(o -> o.id >= g.from() && o.id <= g.to()).toList();
        ObjectNode node = base("#OutletGroup.v1_2_0.OutletGroup", g.id(), g.name(), groupUri(g.id()));
        node.put("OutletGroupType", "UserDefined");
        node.put("PowerState", p.powered() ? "On" : "Off");
        node.put("PowerEnabled", p.powered());
        node.set("PowerWatts", excerpt(
                members.stream().mapToDouble(p::outletWatts).sum(), 1, null));
        node.set("EnergykWh", excerpt(
                members.stream().mapToDouble(o -> o.energyKwh).sum(), 3, null));
        node.set("Status", status("Enabled", unitHealth()));
        ObjectNode links = node.putObject("Links");
        ArrayNode outlets = links.putArray("Outlets");
        members.forEach(o -> outlets.addObject().put("@odata.id", outletUri(o.id)));
        links.put("Outlets@odata.count", members.size());
        return node;
    }

    private ObjectNode metrics() {
        ObjectNode node = base("#PowerDistributionMetrics.v1_5_0.PowerDistributionMetrics",
                "Metrics", "Summary Metrics", unit() + "/Metrics");
        node.set("PowerWatts", powerExcerpt(p.totalWatts(), p.totalPowerFactor(), "TotalPower"));
        node.set("EnergykWh", excerpt(p.totalKwh(), 3, "TotalEnergy"));
        double maxAmps = pdu
                ? Math.max(p.phaseAmps(0), Math.max(p.phaseAmps(1), p.phaseAmps(2)))
                : p.phaseAmps(0);
        node.set("PowerLoadPercent", excerpt(maxAmps / p.ratedMainsAmps() * 100.0, 1, null));
        node.set("TemperatureCelsius", envExcerpt("InletTemperature", p.ambientCelsius(), 2));
        node.set("HumidityPercent", envExcerpt("InletHumidity", p.humidityPercent(), 1));
        return node;
    }

    // --- chassis, sensors, manager ------------------------------------------------------

    private ObjectNode chassisNode() {
        ObjectNode node = base("#Chassis.v1_29_0.Chassis", pdu ? "PDU1" : "ATS1",
                (pdu ? "Rack PDU 1" : "Rack ATS 1") + " Chassis", chassis());
        node.put("ChassisType", "RackMount");
        node.put("Manufacturer", "Example Power");
        node.put("Model", pdu ? "PDU-40032-36" : "ATS-23032-12");
        node.put("SerialNumber", pdu ? "SYN-PDU-0001" : "SYN-ATS-0001");
        node.set("Status", status("Enabled", unitHealth()));
        link(node, "Sensors", chassis() + "/Sensors");
        link(node, "EnvironmentMetrics", chassis() + "/EnvironmentMetrics");
        ObjectNode links = node.putObject("Links");
        links.putArray("ManagedBy").addObject().put("@odata.id", manager());
        return node;
    }

    private ObjectNode envSensor(String id) {
        boolean absent = p.absentSensors.contains(id);
        boolean blind = absent || p.nullSensors.contains(id);
        String type = id.equals("InletHumidity") ? "Humidity" : "Temperature";
        double value = switch (id) {
            case "InletTemperature" -> p.ambientCelsius();
            case "InletHumidity" -> p.humidityPercent();
            default -> p.dewPointCelsius();
        };
        ObjectNode node = base("#Sensor.v1_14_0.Sensor", id,
                id.replaceAll("(?<=[a-z])(?=[A-Z])", " "), chassis() + "/Sensors/" + id);
        node.put("ReadingType", type);
        node.put("ReadingUnits", type.equals("Humidity") ? "%" : "Cel");
        node.put("PhysicalContext", "Chassis");
        if (blind) {
            node.putNull("Reading");
        } else {
            node.put("Reading", round(value, 2));
        }
        node.put("Enabled", !absent);
        if (id.equals("InletTemperature")) {
            ObjectNode thresholds = node.putObject("Thresholds");
            thresholds.putObject("UpperCaution").put("Reading", 32.0).put("Activation", "Increasing");
            thresholds.putObject("UpperCritical").put("Reading", 40.0).put("Activation", "Increasing");
        }
        node.set("Status", status(absent ? "Absent" : "Enabled", blind ? "Warning" : "OK"));
        return node;
    }

    private ObjectNode electricalSensor(ElectricalSensor s) {
        ObjectNode node = base("#Sensor.v1_14_0.Sensor", s.id(), s.name(), sensorUri(s.id()));
        node.put("ReadingType", s.type());
        node.put("ReadingUnits", s.units());
        node.put("Reading", round(s.value().getAsDouble(), s.decimals()));
        node.put("Enabled", true);
        node.set("Status", status("Enabled", "OK"));
        return node;
    }

    private ObjectNode environmentMetrics() {
        ObjectNode node = base("#EnvironmentMetrics.v1_7_0.EnvironmentMetrics",
                "EnvironmentMetrics", "Environment Metrics", chassis() + "/EnvironmentMetrics");
        node.set("TemperatureCelsius", envExcerpt("InletTemperature", p.ambientCelsius(), 2));
        node.set("HumidityPercent", envExcerpt("InletHumidity", p.humidityPercent(), 1));
        node.set("DewPointCelsius", envExcerpt("DewPoint", p.dewPointCelsius(), 2));
        return node;
    }

    private ObjectNode managerNode() {
        ObjectNode node = base("#Manager.v1_25_0.Manager", pdu ? "PDU1" : "ATS1",
                (pdu ? "Rack PDU" : "Rack ATS") + " Controller", manager());
        node.put("ManagerType", "ManagementController");
        node.put("FirmwareVersion", "3.1.0");
        node.set("Status", status("Enabled", "OK"));
        node.putObject("Links").putArray("ManagerForChassis")
                .addObject().put("@odata.id", chassis());
        return node;
    }

    private ObjectNode sessionService() {
        ObjectNode node = base("#SessionService.v1_2_0.SessionService", "SessionService",
                "Session Service", SESSION_SERVICE);
        node.set("Status", status("Enabled", "OK"));
        node.put("ServiceEnabled", true);
        node.put("SessionTimeout", sim.sessionTtl().toSeconds());
        link(node, "Sessions", SESSIONS);
        return node;
    }

    // --- health and JSON helpers ----------------------------------------------------------

    private String branchHealth(Branch b) {
        if ("Tripped".equals(p.breakerState(b.id()))) {
            return "Critical";
        }
        if (!p.breakerNormal(b.id()) || p.branchAmps(b) > 0.85 * b.ratedAmps()) {
            return "Warning";
        }
        return "OK";
    }

    private String redundancyHealth() {
        long present = p.sources.stream().filter(s -> s.present).count();
        return present == 2 ? "OK" : present == 1 ? "Warning" : "Critical";
    }

    String unitHealth() {
        if (!p.powered() || p.breakerStates.containsValue("Tripped")) {
            return "Critical";
        }
        if (p.branches.stream().anyMatch(b -> !"OK".equals(branchHealth(b)))
                || p.sources.stream().anyMatch(s -> !s.present)
                || !p.nullSensors.isEmpty() || !p.absentSensors.isEmpty()) {
            return "Warning";
        }
        return "OK";
    }

    private ObjectNode excerpt(double value, int decimals, String sensorId) {
        ObjectNode node = JSON.createObjectNode();
        node.put("Reading", round(value, decimals));
        if (sensorId != null && sim.config().sensorResources()) {
            node.put("DataSourceUri", sensorUri(sensorId));
        }
        return node;
    }

    private ObjectNode powerExcerpt(double watts, double powerFactor, String sensorId) {
        ObjectNode node = excerpt(watts, 1, sensorId);
        node.put("ApparentVA", round(powerFactor <= 0 ? 0.0 : watts / powerFactor, 1));
        node.put("PowerFactor", round(powerFactor, 3));
        return node;
    }

    private ObjectNode envExcerpt(String sensorId, double value, int decimals) {
        ObjectNode node = JSON.createObjectNode();
        if (p.nullSensors.contains(sensorId) || p.absentSensors.contains(sensorId)) {
            node.putNull("Reading");
        } else {
            node.put("Reading", round(value, decimals));
        }
        node.put("DataSourceUri", chassis() + "/Sensors/" + sensorId);
        return node;
    }

    private static void action(ObjectNode actions, String name, String target) {
        actions.putObject(name).put("target", target);
    }
}
