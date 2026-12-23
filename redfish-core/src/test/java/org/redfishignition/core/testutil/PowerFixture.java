package org.redfishignition.core.testutil;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Original, schema-shaped rack-power trees for core tests: a 36-outlet
 * three-phase rack PDU (6 branches, 2 unmetered outlets, environmental
 * accessories, a leak detector, a door contact) and a rack ATS, under
 * deliberately non-default IDs and a relocated PowerEquipment URI, because
 * discovery must follow links rather than recognise a layout. Property names
 * are the verified schema names (docs/POWER.md); values are invented and
 * electrically plausible, not copied from any vendor or mockup.
 *
 * <p>{@link Shape#SENSOR} publishes outlet excerpts as a bare
 * {@code DataSourceUri} with a Sensor resource per reading — the
 * sensor-explosion shape. {@link Shape#INLINE} carries Readings inline and
 * still names the Sensors behind them, as real stacks do.
 */
public final class PowerFixture {

    public enum Shape {INLINE, SENSOR}

    public static final String ROOT = "/redfish/v1";
    public static final String POWER = "/redfish/v1/Power"; // relocated on purpose
    public static final String PDU = POWER + "/RackUnits/pdu-a7";
    public static final String ATS = POWER + "/Transfer/ats-2";
    public static final String CHASSIS = "/redfish/v1/Chassis/pdu-a7";
    public static final int OUTLETS = 36;
    public static final int UNMETERED = 2;
    public static final int BRANCHES = 6;

    private final Map<String, JsonNode> tree = new LinkedHashMap<>();
    private final Shape shape;

    private PowerFixture(Shape shape) {
        this.shape = shape;
    }

    public static Map<String, JsonNode> tree(Shape shape) {
        PowerFixture f = new PowerFixture(shape);
        f.build();
        return f.tree;
    }

    /** A service with power collections this type does not claim, and no others. */
    public static Map<String, JsonNode> floorPduOnly() {
        PowerFixture f = new PowerFixture(Shape.INLINE);
        f.root();
        ObjectNode power = f.resource(POWER, "#PowerEquipment.v1_2_0.PowerEquipment",
                "Power", "Power");
        power.set("FloorPDUs", link(POWER + "/Floor"));
        power.set("PowerShelves", link(POWER + "/Shelves"));
        return f.tree;
    }

    private void build() {
        root();
        ObjectNode power = resource(POWER, "#PowerEquipment.v1_2_0.PowerEquipment", "Power", "Power");
        power.set("RackPDUs", link(POWER + "/RackUnits"));
        power.set("TransferSwitches", link(POWER + "/Transfer"));
        power.set("FloorPDUs", link(POWER + "/Floor"));
        collection(POWER + "/RackUnits", List.of(PDU));
        collection(POWER + "/Transfer", List.of(ATS));
        pdu();
        ats();
        chassis();
    }

    private void root() {
        ObjectNode root = resource(ROOT, "#ServiceRoot.v1_22_0.ServiceRoot", "Root", "Root");
        root.put("RedfishVersion", "1.20.0");
        root.set("PowerEquipment", link(POWER));
        ObjectNode expand = root.putObject("ProtocolFeaturesSupported").putObject("ExpandQuery");
        expand.put("NoLinks", true);
        expand.put("ExpandAll", false);
        expand.put("Levels", true);
        expand.put("MaxLevels", 2);
    }

    private void pdu() {
        ObjectNode pdu = resource(PDU, "#PowerDistribution.v1_7_0.PowerDistribution",
                "pdu-a7", "Rack PDU A7");
        pdu.put("EquipmentType", "RackPDU");
        pdu.put("Manufacturer", "Example Power");
        pdu.put("Model", "RP-3630");
        pdu.put("SerialNumber", "SN-A7-001");
        pdu.put("FirmwareVersion", "4.2.1");
        pdu.put("PowerCapacityVA", 8600);
        pdu.put("UserLabel", "Row A rack 7, B feed");
        status(pdu, "Enabled", "OK");
        pdu.set("Mains", link(PDU + "/Mains"));
        pdu.set("Branches", link(PDU + "/Branches"));
        pdu.set("Outlets", link(PDU + "/Outlets"));
        pdu.set("OutletGroups", link(PDU + "/Groups"));
        pdu.set("Metrics", link(PDU + "/Metrics"));
        pdu.putObject("Links").putArray("Chassis").add(link(CHASSIS));

        collection(PDU + "/Mains", List.of(PDU + "/Mains/in1"));
        ObjectNode mains = circuit(PDU + "/Mains/in1", "in1", "Mains");
        mains.put("PhaseWiringType", "ThreePhase5Wire");
        mains.put("RatedCurrentAmps", 24.0);
        mains.put("NominalVoltage", "AC208V");
        mains.put("BreakerState", "Normal");
        addSensor(CHASSIS + "/Sensors/MainsPower", "MainsPower", "Power", 5120.0, "W");
        excerpt(mains, "PowerWatts", 5120.0, CHASSIS + "/Sensors/MainsPower");
        ObjectNode power = (ObjectNode) mains.get("PowerWatts");
        if (power.has("Reading")) {
            power.put("ApparentVA", 5400.0);
            power.put("PowerFactor", 0.95);
            power.put("ReactiveVAR", 1650.0);
        }
        excerpt(mains, "EnergykWh", 48210.5, null);
        excerpt(mains, "FrequencyHz", 60.0, null);
        excerpt(mains, "PowerLoadPercent", 59.5, null);
        excerpt(mains, "UnbalancedCurrentPercent", 4.2, null);
        ObjectNode currents = mains.putObject("PolyPhaseCurrentAmps");
        excerpt(currents, "Line1", 14.8, null);
        excerpt(currents, "Line2", 15.4, null);
        excerpt(currents, "Line3", 14.1, null);
        excerpt(currents, "Neutral", 1.2, null);
        ObjectNode voltages = mains.putObject("PolyPhaseVoltage");
        excerpt(voltages, "Line1ToLine2", 208.4, null);
        excerpt(voltages, "Line2ToLine3", 207.9, null);
        excerpt(voltages, "Line3ToLine1", 208.1, null);
        excerpt(voltages, "Line1ToNeutral", 120.3, null);

        List<String> branches = new java.util.ArrayList<>();
        for (int b = 1; b <= BRANCHES; b++) {
            String uri = PDU + "/Branches/b" + b;
            branches.add(uri);
            ObjectNode branch = circuit(uri, "b" + b, "Branch");
            branch.put("BreakerState", b == 6 ? "Tripped" : "Normal");
            branch.put("PowerState", b == 6 ? "Off" : "On");
            branch.put("RatedCurrentAmps", 16.0);
            branch.put("CriticalCircuit", b == 1);
            excerpt(branch, "CurrentAmps", b == 6 ? 0.0 : 9.0 + b * 0.4, null);
            excerpt(branch, "Voltage", 120.2, null);
            excerpt(branch, "PowerWatts", b == 6 ? 0.0 : 1100.0 + b * 40, null);
            if (b != 6) {
                excerpt(branch, "PowerLoadPercent", 57.0 + b, null);
            }
        }
        collection(PDU + "/Branches", branches);

        List<String> outlets = new java.util.ArrayList<>();
        for (int o = 1; o <= OUTLETS; o++) {
            String uri = PDU + "/Outlets/" + o;
            outlets.add(uri);
            ObjectNode outlet = resource(uri, "#Outlet.v1_5_0.Outlet",
                    String.valueOf(o), "Outlet " + o);
            outlet.put("PowerState", o == 3 ? "Off" : "On");
            outlet.put("PowerEnabled", true);
            outlet.put("UserLabel", o == 1 ? "switch-a psu2" : "");
            outlet.put("OutletType", "NEMA_5_15R");
            outlet.put("RatedCurrentAmps", 12.0);
            status(outlet, "Enabled", "OK");
            outlet.putObject("Links").set("BranchCircuit",
                    link(PDU + "/Branches/b" + ((o - 1) / 6 + 1)));
            if (o <= OUTLETS - UNMETERED) {
                double amps = o == 3 ? 0.0 : 1.2 + (o % 7) * 0.35;
                excerpt(outlet, "Voltage", 120.1, sensor(uri, o, "Voltage", "Voltage", 120.1, "V"));
                excerpt(outlet, "CurrentAmps", amps, sensor(uri, o, "Current", "Current", amps, "A"));
                excerpt(outlet, "PowerWatts", amps * 114, sensor(uri, o, "Power", "Power", amps * 114, "W"));
                excerpt(outlet, "EnergykWh", 900.0 + o, sensor(uri, o, "Energy", "EnergykWh", 900.0 + o, "kW.h"));
            }
        }
        collection(PDU + "/Outlets", outlets);

        collection(PDU + "/Groups", List.of(PDU + "/Groups/servers"));
        ObjectNode group = resource(PDU + "/Groups/servers", "#OutletGroup.v1_2_0.OutletGroup",
                "servers", "Servers");
        group.put("PowerState", "On");
        excerpt(group, "PowerWatts", 4300.0, null);
        excerpt(group, "EnergykWh", 41000.0, null);
        status(group, "Enabled", "OK");

        ObjectNode metrics = resource(PDU + "/Metrics",
                "#PowerDistributionMetrics.v1_5_0.PowerDistributionMetrics", "Metrics", "Metrics");
        excerpt(metrics, "PowerWatts", 5120.0, null);
        excerpt(metrics, "EnergykWh", 48210.5, null);
        excerpt(metrics, "PowerLoadPercent", 59.5, null);
        excerpt(metrics, "TemperatureCelsius", 27.4, null);
        excerpt(metrics, "HumidityPercent", 41.0, null);
    }

    private void ats() {
        ObjectNode ats = resource(ATS, "#PowerDistribution.v1_7_0.PowerDistribution",
                "ats-2", "Rack ATS 2");
        ats.put("EquipmentType", "AutomaticTransferSwitch");
        ats.put("Manufacturer", "Example Power");
        ats.put("Model", "RTS-16");
        ats.put("FirmwareVersion", "2.9.0");
        status(ats, "Enabled", "OK");
        ats.set("Mains", link(ATS + "/Mains"));
        ats.set("Outlets", link(ATS + "/Outlets"));
        ObjectNode cfg = ats.putObject("TransferConfiguration");
        cfg.put("ActiveMainsId", "B");
        cfg.put("PreferredMainsId", "A");
        cfg.put("AutoTransferEnabled", true);
        cfg.put("RetransferEnabled", true);
        cfg.put("TransferInhibit", false);
        cfg.put("TransferDelaySeconds", 0);
        cfg.put("RetransferDelaySeconds", 300);
        ObjectNode criteria = ats.putObject("TransferCriteria");
        criteria.put("OverVoltageRMSPercentage", 10.0);
        criteria.put("UnderVoltageRMSPercentage", -15.0);
        criteria.put("OverNominalFrequencyHz", 3.0);
        criteria.put("UnderNominalFrequencyHz", 3.0);
        criteria.put("TransferSensitivity", "Medium");

        collection(ATS + "/Mains", List.of(ATS + "/Mains/A", ATS + "/Mains/B"));
        for (String id : List.of("A", "B")) {
            ObjectNode mains = circuit(ATS + "/Mains/" + id, id, "Mains");
            mains.put("ElectricalSourceName", "Feed " + id);
            mains.put("PowerState", id.equals("B") ? "On" : "Off");
            excerpt(mains, "Voltage", id.equals("B") ? 207.6 : 0.0, null);
            excerpt(mains, "CurrentAmps", id.equals("B") ? 11.3 : 0.0, null);
            excerpt(mains, "FrequencyHz", 60.0, null);
        }
        List<String> outlets = new java.util.ArrayList<>();
        for (int o = 1; o <= 8; o++) {
            String uri = ATS + "/Outlets/" + o;
            outlets.add(uri);
            ObjectNode outlet = resource(uri, "#Outlet.v1_5_0.Outlet",
                    String.valueOf(o), "ATS Outlet " + o);
            outlet.put("PowerState", "On");
            status(outlet, "Enabled", "OK");
            excerpt(outlet, "CurrentAmps", 1.4, null);
        }
        collection(ATS + "/Outlets", outlets);
    }

    private void chassis() {
        ObjectNode chassis = resource(CHASSIS, "#Chassis.v1_29_0.Chassis", "pdu-a7", "PDU chassis");
        chassis.set("Sensors", link(CHASSIS + "/Sensors"));
        chassis.set("LeakDetectors", link(CHASSIS + "/LeakDetectors"));
        chassis.putObject("PhysicalSecurity").put("IntrusionSensor", "Normal");
        status(chassis, "Enabled", "OK");

        // Environmental accessories plus the electrical sensors the outlet
        // excerpts already named; collection membership is whatever was built.
        addSensor(CHASSIS + "/Sensors/InletTemp", "InletTemp", "Temperature", 23.8, "Cel");
        addSensor(CHASSIS + "/Sensors/InletHumidity", "InletHumidity", "Humidity", 40.5, "%");
        addSensor(CHASSIS + "/Sensors/Airflow", "Airflow", "AirFlow", 412.0, "[ft_i]3/min");
        List<String> sensors = tree.keySet().stream()
                .filter(u -> u.startsWith(CHASSIS + "/Sensors/")).sorted().toList();
        collection(CHASSIS + "/Sensors", sensors);

        collection(CHASSIS + "/LeakDetectors", List.of(CHASSIS + "/LeakDetectors/Rope"));
        ObjectNode leak = resource(CHASSIS + "/LeakDetectors/Rope",
                "#LeakDetector.v1_6_1.LeakDetector", "Rope", "Under-rack rope");
        leak.put("DetectorState", "OK");
        leak.put("LeakDetectorType", "Moisture");
        status(leak, "Enabled", "OK");
    }

    // ---- helpers --------------------------------------------------------------

    private ObjectNode circuit(String uri, String id, String type) {
        ObjectNode node = resource(uri, "#Circuit.v1_10_0.Circuit", id, type + " " + id);
        node.put("CircuitType", type);
        node.put("VoltageType", "AC");
        status(node, "Enabled", "OK");
        return node;
    }

    /** A Sensor behind an outlet reading; returns its URI. */
    private String sensor(String outletUri, int outlet, String name, String type,
                          double reading, String units) {
        String uri = CHASSIS + "/Sensors/Outlet" + outlet + name;
        addSensor(uri, "Outlet" + outlet + name, type, reading, units);
        return uri;
    }

    private void addSensor(String uri, String id, String type, double reading, String units) {
        ObjectNode sensor = resource(uri, "#Sensor.v1_14_0.Sensor", id, id);
        sensor.put("ReadingType", type);
        sensor.put("Reading", reading);
        sensor.put("ReadingUnits", units);
        status(sensor, "Enabled", "OK");
    }

    /**
     * One excerpt in the fixture's shape. Sensor shape drops the Reading only
     * where a DataSourceUri exists to chase; excerpts with no sensor behind
     * them stay inline in both shapes, as they would on hardware.
     */
    private void excerpt(ObjectNode parent, String property, double reading, String dataSourceUri) {
        ObjectNode excerpt = parent.putObject(property);
        if (shape == Shape.INLINE || dataSourceUri == null) {
            excerpt.put("Reading", reading);
        }
        if (dataSourceUri != null) {
            excerpt.put("DataSourceUri", dataSourceUri);
        }
    }

    private ObjectNode resource(String uri, String type, String id, String name) {
        ObjectNode node = Fixtures.mapper().createObjectNode();
        node.put("@odata.id", uri);
        node.put("@odata.type", type);
        node.put("Id", id);
        node.put("Name", name);
        tree.put(uri, node);
        return node;
    }

    private void collection(String uri, List<String> members) {
        ObjectNode node = resource(uri, "#Collection.v1_0_0.Collection", uri, uri);
        ArrayNode array = node.putArray("Members");
        members.forEach(m -> array.add(link(m)));
        node.put("Members@odata.count", members.size());
    }

    private static ObjectNode link(String uri) {
        return Fixtures.mapper().createObjectNode().put("@odata.id", uri);
    }

    private static void status(ObjectNode node, String state, String health) {
        ObjectNode status = node.putObject("Status");
        status.put("State", state);
        status.put("Health", health);
    }
}
