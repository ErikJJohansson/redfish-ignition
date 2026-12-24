package org.redfishignition.core.testutil;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Original vendor-shaped rack-power trees, built from the shapes recorded in
 * docs/SCHEMA-NOTES-POWER.md ("Vendor reality") and from nothing else: no
 * guide text, example payload or value is reproduced, and every number is
 * invented here and made to add up where the shape allows it. The point is
 * the opposite of {@link PowerFixture}'s schema-clean tree: these are the
 * trees documented firmware actually publishes, quirks included, so the
 * driver is measured against them before anyone claims it handles them.
 *
 * <ul>
 *   <li>{@link #vertiv()} — old schema versions (PowerDistribution 1.2.1,
 *       Circuit 1.5.0, Outlet 1.4.0, Metrics 1.3.0, Sensor 1.5.0), an
 *       OpenBMC OEM object, sessions, no {@code $expand} advertised, and
 *       mains as many circuits in one collection: {@code Phase_A} style
 *       phase circuits (polyphase power/voltage keyed by context),
 *       {@code Line_A} style line circuits whose {@code CurrentAmps} is the
 *       documented non-standard object keyed by context name, and on the
 *       transfer switch {@code Source_A}/{@code Source_B} with
 *       Enabled/StandbySpare states. {@code BreakerState} is Normal or Off
 *       only, outlet {@code PowerEnabled} means "has measurements", an Off
 *       outlet conflates relay, breaker and error, health is OK even on the
 *       branch that lost its load, the ATS carries
 *       {@code TransferConfiguration}, {@code MainsRedundancy} and a
 *       non-standard residual-current property, and environmental sensors
 *       sit under the chassis with serial-built Ids. Two spellings the notes
 *       do not record are placeholders and are labelled as such where they
 *       appear: the residual-current property name and the OEM object's
 *       contents. They exist to prove those shapes stay Raw-only, not to
 *       claim the names.</li>
 *   <li>{@link #cpi()} — several PDUs behind one management address,
 *       selected by MAC-derived numeric Ids, each with one {@code AC1}-style
 *       mains carrying {@code PolyPhaseCurrentAmps}, {@code CB{n}} branches
 *       and outlets, and no Metrics, OutletGroups, chassis sensors or
 *       {@code $expand}. Schema-clean, because the guide is evidence of
 *       URIs and existence, never of payload shape; schema versions are not
 *       recorded in the notes, so current ones are used and not claimed.</li>
 *   <li>{@link #cpiHostile()} — the same tree carrying the guide's own
 *       documented defects (string readings, non-enum power and breaker
 *       states, a non-schema {@code Sensors} object inside a circuit, an
 *       implausible current) plus the usual field damage (a dangling
 *       collection member, duplicate outlet Ids). If real firmware ships
 *       any of this, the driver must degrade by name, never lie or crash.</li>
 * </ul>
 *
 * <p>Accounting closes in the clean trees: outlet watts and energy sum to
 * their branch, branches to their phase, phases to the unit, with two
 * stated exceptions a real tree would also have — the Vertiv PDU's two
 * unmetered outlets carry no load in this fixture (a loaded unmetered
 * outlet is exactly why a driver must never assert conservation), and
 * currents are rounded published values, not a second accounting system.
 */
public final class VendorFixture {

    public static final String ROOT = "/redfish/v1";
    public static final String SESSIONS = ROOT + "/SessionService/Sessions";

    // Vertiv
    public static final String V_POWER = ROOT + "/PowerEquipment";
    public static final String V_PDU = V_POWER + "/RackPDUs/1";
    public static final String V_ATS = V_POWER + "/TransferSwitches/1";
    public static final String V_PDU_CHASSIS = ROOT + "/Chassis/PDU";
    public static final String V_ATS_CHASSIS = ROOT + "/Chassis/ATS";
    public static final int V_OUTLETS = 24;
    public static final int V_BRANCHES = 6;
    public static final int V_ATS_OUTLETS = 12;

    // CPI: MAC-derived numeric selectors, opaque on purpose. Invented values.
    public static final List<String> CPI_SELECTORS =
            List.of("281474976710657", "281474976710658", "281474976710659");
    public static final String C_POWER = ROOT + "/PowerEquipment";
    public static final int C_OUTLETS = 12;
    public static final int C_BRANCHES = 4;

    public static String cpiPdu(int i) {
        return C_POWER + "/RackPDUs/" + CPI_SELECTORS.get(i);
    }

    private final Map<String, JsonNode> tree = new LinkedHashMap<>();

    private VendorFixture() {
    }

    public static Map<String, JsonNode> vertiv() {
        VendorFixture f = new VendorFixture();
        f.root();
        ObjectNode power = f.resource(V_POWER, "#PowerEquipment.v1_0_0.PowerEquipment",
                "PowerEquipment", "Power Equipment");
        power.set("RackPDUs", link(V_POWER + "/RackPDUs"));
        power.set("TransferSwitches", link(V_POWER + "/TransferSwitches"));
        f.collection(V_POWER + "/RackPDUs", List.of(V_PDU));
        f.collection(V_POWER + "/TransferSwitches", List.of(V_ATS));
        f.vertivPdu();
        f.vertivAts();
        return f.tree;
    }

    public static Map<String, JsonNode> cpi() {
        VendorFixture f = new VendorFixture();
        f.root();
        ObjectNode power = f.resource(C_POWER, "#PowerEquipment.v1_2_0.PowerEquipment",
                "PowerEquipment", "Power Equipment");
        power.set("RackPDUs", link(C_POWER + "/RackPDUs"));
        List<String> pdus = new ArrayList<>();
        for (int i = 0; i < CPI_SELECTORS.size(); i++) {
            pdus.add(cpiPdu(i));
            f.cpiPduUnit(i);
        }
        f.collection(C_POWER + "/RackPDUs", pdus);
        return f.tree;
    }

    /**
     * The CPI tree with the guide's defects and field damage applied to the
     * first PDU. Defect inventory, so a scorecard can be checked against it:
     * two string readings on outlet 1, a string-with-units current and a
     * non-enum power state on outlet 3, a non-enum power state on outlet 2,
     * a non-enum breaker state on CB2, a stray {@code Sensors} object inside
     * CB1, a string phase current on the mains, an implausible 9999 A on
     * outlet 4, a null current on outlet 5, two outlets publishing Id
     * {@code 7}, and one collection member that does not exist.
     */
    public static Map<String, JsonNode> cpiHostile() {
        Map<String, JsonNode> tree = cpi();
        String pdu = cpiPdu(0);
        ObjectNode outlet1 = (ObjectNode) tree.get(pdu + "/Outlets/1");
        ((ObjectNode) outlet1.get("CurrentAmps")).put("Reading", "2.50");
        ((ObjectNode) outlet1.get("PowerWatts")).put("Reading", "300");
        ((ObjectNode) tree.get(pdu + "/Outlets/2")).put("PowerState", "ON");
        ObjectNode outlet3 = (ObjectNode) tree.get(pdu + "/Outlets/3");
        outlet3.put("PowerState", "Powered");
        ((ObjectNode) outlet3.get("CurrentAmps")).put("Reading", "2.5 A");
        ObjectNode outlet4 = (ObjectNode) tree.get(pdu + "/Outlets/4");
        ((ObjectNode) outlet4.get("CurrentAmps")).put("Reading", 9999.0);
        ObjectNode outlet5 = (ObjectNode) tree.get(pdu + "/Outlets/5");
        ((ObjectNode) outlet5.get("CurrentAmps")).putNull("Reading");
        // A second outlet claiming Id 7: copy-paste identity, distinct URI.
        ((ObjectNode) tree.get(pdu + "/Outlets/8")).put("Id", "7");
        ObjectNode cb1 = (ObjectNode) tree.get(pdu + "/Branches/CB1");
        ObjectNode stray = cb1.putObject("Sensors");
        stray.putObject("Current").put("Reading", 9.9);
        stray.putObject("Voltage").put("Reading", 119.0);
        ((ObjectNode) tree.get(pdu + "/Branches/CB2")).put("BreakerState", "Closed");
        ObjectNode mains = (ObjectNode) tree.get(pdu + "/Mains/AC1");
        ((ObjectNode) mains.get("PolyPhaseCurrentAmps").get("Line1")).put("Reading", "14.8");
        // One dangling member: published, never answers.
        ObjectNode outlets = (ObjectNode) tree.get(pdu + "/Outlets");
        ((ArrayNode) outlets.get("Members")).add(link(pdu + "/Outlets/99"));
        outlets.put("Members@odata.count", C_OUTLETS + 1);
        return tree;
    }

    // ---- Vertiv ---------------------------------------------------------------

    private void vertivPdu() {
        ObjectNode pdu = vertivUnit(V_PDU, "1", "RackPDU", "Rack PDU");
        pdu.set("Mains", link(V_PDU + "/Mains"));
        pdu.set("Branches", link(V_PDU + "/Branches"));
        pdu.set("Outlets", link(V_PDU + "/Outlets"));
        pdu.set("Metrics", link(V_PDU + "/Metrics"));
        pdu.putObject("Links").putArray("Chassis").add(link(V_PDU_CHASSIS));

        // Outlet loads first; everything above them is their sum.
        // Branch 6 lost its load (BreakerState Off, health still OK);
        // outlet 3 is relay-off; outlets 19-20 are unmetered and unloaded.
        double[] watts = new double[V_OUTLETS + 1];
        double[] kwh = new double[V_OUTLETS + 1];
        for (int o = 1; o <= V_OUTLETS; o++) {
            kwh[o] = 400.0 + o * 17.5;
            watts[o] = (o > 20 || o == 3 || o == 19 || o == 20) ? 0.0 : 180.0 + (o % 5) * 60.0;
        }
        List<String> outlets = new ArrayList<>();
        for (int o = 1; o <= V_OUTLETS; o++) {
            String uri = V_PDU + "/Outlets/" + o;
            outlets.add(uri);
            ObjectNode outlet = resource(uri, "#Outlet.v1_4_0.Outlet",
                    String.valueOf(o), "Outlet " + o);
            boolean unmetered = o == 19 || o == 20;
            // Off conflates relay off (3), parent breaker open (21-24) and
            // error; the payload does not say which, and neither may we.
            outlet.put("PowerState", (o == 3 || o > 20) ? "Off" : "On");
            outlet.put("PowerEnabled", !unmetered); // "has measurements" here
            outlet.put("RatedCurrentAmps", 16.0);
            outlet.put("ElectricalContext", "Line" + (((o - 1) / 8) + 1) + "ToNeutral");
            status(outlet, "Enabled", "OK");
            outlet.putObject("Links").set("BranchCircuit",
                    link(V_PDU + "/Branches/Branch_" + ((o - 1) / 4 + 1)));
            if (!unmetered) {
                excerpt(outlet, "Voltage", o > 20 ? 0.0 : 120.2);
                excerpt(outlet, "CurrentAmps", round2(watts[o] / 120.2));
                excerpt(outlet, "PowerWatts", watts[o]);
                excerpt(outlet, "EnergykWh", kwh[o]);
            }
        }
        collection(V_PDU + "/Outlets", outlets);

        double[] branchWatts = new double[V_BRANCHES + 1];
        double[] branchKwh = new double[V_BRANCHES + 1];
        List<String> branches = new ArrayList<>();
        for (int b = 1; b <= V_BRANCHES; b++) {
            for (int o = (b - 1) * 4 + 1; o <= b * 4; o++) {
                branchWatts[b] += watts[o];
                branchKwh[b] += kwh[o];
            }
            String uri = V_PDU + "/Branches/Branch_" + b;
            branches.add(uri);
            ObjectNode branch = vertivCircuit(uri, "Branch_" + b, "Branch");
            // Normal or Off only: a trip and a switched-off branch are the
            // same word, and health stays OK on the branch that lost load.
            branch.put("BreakerState", b == 6 ? "Off" : "Normal");
            branch.put("PowerState", b == 6 ? "Off" : "On");
            branch.put("RatedCurrentAmps", 20.0);
            branch.put("ElectricalContext", "Line" + (((b - 1) / 2) + 1) + "ToNeutral");
            excerpt(branch, "Voltage", b == 6 ? 0.0 : 120.2);
            excerpt(branch, "CurrentAmps", round2(branchWatts[b] / 120.2));
            excerpt(branch, "PowerWatts", branchWatts[b]);
            excerpt(branch, "EnergykWh", branchKwh[b]);
        }
        collection(V_PDU + "/Branches", branches);

        List<String> mains = new ArrayList<>();
        double totalWatts = 0;
        double totalKwh = 0;
        String[] letters = {"A", "B", "C"};
        for (int p = 0; p < 3; p++) {
            double phaseWatts = branchWatts[p * 2 + 1] + branchWatts[p * 2 + 2];
            double phaseKwh = branchKwh[p * 2 + 1] + branchKwh[p * 2 + 2];
            totalWatts += phaseWatts;
            totalKwh += phaseKwh;
            String context = "Line" + (p + 1) + "ToNeutral";

            String phaseUri = V_PDU + "/Mains/Phase_" + letters[p];
            mains.add(phaseUri);
            ObjectNode phase = vertivCircuit(phaseUri, "Phase_" + letters[p], "Mains");
            phase.put("ElectricalContext", context);
            phase.put("PhaseWiringType", "ThreePhase5Wire");
            excerpt(phase.putObject("PolyPhaseVoltage"), context, 120.2);
            excerpt(phase.putObject("PolyPhasePowerWatts"), context, phaseWatts);
            excerpt(phase, "EnergykWh", phaseKwh);
            excerpt(phase, "FrequencyHz", 60.0);

            String lineUri = V_PDU + "/Mains/Line_" + letters[p];
            mains.add(lineUri);
            ObjectNode line = vertivCircuit(lineUri, "Line_" + letters[p], "Mains");
            line.put("ElectricalContext", "Line" + (p + 1));
            // The documented non-standard shape: CurrentAmps keyed by
            // context name, values holding Reading. No flat Reading.
            ObjectNode current = line.putObject("CurrentAmps");
            current.putObject("Line" + (p + 1))
                    .put("Reading", round2(phaseWatts / 120.2));
            excerpt(line, "FrequencyHz", 60.0);
        }
        collection(V_PDU + "/Mains", mains);

        ObjectNode metrics = resource(V_PDU + "/Metrics",
                "#PowerDistributionMetrics.v1_3_0.PowerDistributionMetrics",
                "Metrics", "Metrics");
        excerpt(metrics, "PowerWatts", totalWatts);
        excerpt(metrics, "EnergykWh", totalKwh);

        chassis(V_PDU_CHASSIS, "PDU", List.of(
                new String[]{"SN7F3A_TEMP", "Temperature", "23.6", "Cel"},
                new String[]{"SN7F3A_HUM", "Humidity", "41.0", "%"},
                new String[]{"SN7F3A_DEW", "Temperature", "9.8", "Cel"},
                new String[]{"SN7F3A_FLOW", "AirFlow", "385.0", "[ft_i]3/min"}),
                "#Sensor.v1_5_0.Sensor");
    }

    private void vertivAts() {
        ObjectNode ats = vertivUnit(V_ATS, "1", "AutomaticTransferSwitch", "Transfer Switch");
        ats.set("Mains", link(V_ATS + "/Mains"));
        ats.set("Branches", link(V_ATS + "/Branches"));
        ats.set("Outlets", link(V_ATS + "/Outlets"));
        ats.set("Metrics", link(V_ATS + "/Metrics"));
        ats.putObject("Links").putArray("Chassis").add(link(V_ATS_CHASSIS));
        ObjectNode cfg = ats.putObject("TransferConfiguration");
        cfg.put("ActiveMainsId", "Source_A");
        cfg.put("PreferredMainsId", "Source_A");
        cfg.put("AutoTransferEnabled", true);
        cfg.put("RetransferEnabled", true);
        cfg.put("RetransferDelaySeconds", 300);
        // Health from source qualification: both sources qualified, so OK.
        ObjectNode redundancy = ats.putObject("MainsRedundancy");
        redundancy.put("RedundancyEnabled", true);
        status(redundancy, "Enabled", "OK");
        // Non-standard residual-current property. The notes record that one
        // exists, not its spelling; this name is a placeholder proving the
        // shape stays Raw-only, never a claim about the wire.
        ats.putObject("ResidualCurrentAmps").put("Reading", 0.012);

        double[] watts = new double[V_ATS_OUTLETS + 1];
        double[] kwh = new double[V_ATS_OUTLETS + 1];
        List<String> outlets = new ArrayList<>();
        for (int o = 1; o <= V_ATS_OUTLETS; o++) {
            watts[o] = 150.0;
            kwh[o] = 900.0 + o * 10.0;
            String uri = V_ATS + "/Outlets/" + o;
            outlets.add(uri);
            ObjectNode outlet = resource(uri, "#Outlet.v1_4_0.Outlet",
                    String.valueOf(o), "Outlet " + o);
            outlet.put("PowerState", "On");
            outlet.put("PowerEnabled", true);
            status(outlet, "Enabled", "OK");
            excerpt(outlet, "Voltage", 120.0);
            excerpt(outlet, "CurrentAmps", 1.25);
            excerpt(outlet, "PowerWatts", watts[o]);
            excerpt(outlet, "EnergykWh", kwh[o]);
        }
        collection(V_ATS + "/Outlets", outlets);

        List<String> branches = new ArrayList<>();
        double totalWatts = 0;
        double totalKwh = 0;
        for (int b = 1; b <= 3; b++) {
            double branchWatts = 0;
            double branchKwh = 0;
            for (int o = (b - 1) * 4 + 1; o <= b * 4; o++) {
                branchWatts += watts[o];
                branchKwh += kwh[o];
            }
            totalWatts += branchWatts;
            totalKwh += branchKwh;
            String uri = V_ATS + "/Branches/Branch_" + b;
            branches.add(uri);
            ObjectNode branch = vertivCircuit(uri, "Branch_" + b, "Branch");
            branch.put("BreakerState", "Normal");
            branch.put("PowerState", "On");
            excerpt(branch, "CurrentAmps", round2(branchWatts / 120.0));
            excerpt(branch, "PowerWatts", branchWatts);
            excerpt(branch, "EnergykWh", branchKwh);
        }
        collection(V_ATS + "/Branches", branches);

        List<String> mains = new ArrayList<>();
        // Sources: A carrying, B qualified and standing by.
        for (String[] source : List.of(
                new String[]{"Source_A", "Enabled", "208.1", "8.65"},
                new String[]{"Source_B", "StandbySpare", "207.4", "0.0"})) {
            String uri = V_ATS + "/Mains/" + source[0];
            mains.add(uri);
            ObjectNode node = resource(uri, "#Circuit.v1_5_0.Circuit", source[0], source[0]);
            node.put("CircuitType", "Mains");
            node.put("VoltageType", "AC");
            status(node, source[1], "OK");
            excerpt(node, "Voltage", Double.parseDouble(source[2]));
            excerpt(node, "CurrentAmps", Double.parseDouble(source[3]));
            excerpt(node, "FrequencyHz", 60.0);
        }
        String[] letters = {"A", "B", "C"};
        for (int p = 0; p < 3; p++) {
            String context = "Line" + (p + 1) + "ToNeutral";
            String phaseUri = V_ATS + "/Mains/Phase_" + letters[p];
            mains.add(phaseUri);
            ObjectNode phase = vertivCircuit(phaseUri, "Phase_" + letters[p], "Mains");
            phase.put("ElectricalContext", context);
            excerpt(phase.putObject("PolyPhaseVoltage"), context, 120.0);
            excerpt(phase.putObject("PolyPhasePowerWatts"), context, totalWatts / 3);
            excerpt(phase, "FrequencyHz", 60.0);

            String lineUri = V_ATS + "/Mains/Line_" + letters[p];
            mains.add(lineUri);
            ObjectNode line = vertivCircuit(lineUri, "Line_" + letters[p], "Mains");
            line.put("ElectricalContext", "Line" + (p + 1));
            line.putObject("CurrentAmps").putObject("Line" + (p + 1))
                    .put("Reading", 5.0);
            excerpt(line, "FrequencyHz", 60.0);
        }
        collection(V_ATS + "/Mains", mains);

        ObjectNode metrics = resource(V_ATS + "/Metrics",
                "#PowerDistributionMetrics.v1_3_0.PowerDistributionMetrics",
                "Metrics", "Metrics");
        excerpt(metrics, "PowerWatts", totalWatts);
        excerpt(metrics, "EnergykWh", totalKwh);

        chassis(V_ATS_CHASSIS, "ATS", List.<String[]>of(
                new String[]{"SN91C2_TEMP", "Temperature", "24.1", "Cel"}),
                "#Sensor.v1_5_0.Sensor");
    }

    private ObjectNode vertivUnit(String uri, String id, String equipmentType, String name) {
        ObjectNode unit = resource(uri, "#PowerDistribution.v1_2_1.PowerDistribution", id, name);
        unit.put("EquipmentType", equipmentType);
        unit.put("Manufacturer", "Example Vertiv-shaped");
        unit.put("FirmwareVersion", "7.1.0");
        status(unit, "Enabled", "OK");
        // OpenBMC OEM object; contents invented, shape is the point.
        unit.putObject("Oem").putObject("OpenBMC").put("ExampleOemState", "Ready");
        return unit;
    }

    private ObjectNode vertivCircuit(String uri, String id, String type) {
        ObjectNode node = resource(uri, "#Circuit.v1_5_0.Circuit", id, id);
        node.put("CircuitType", type);
        node.put("VoltageType", "AC");
        status(node, "Enabled", "OK");
        return node;
    }

    // ---- CPI ------------------------------------------------------------------

    private void cpiPduUnit(int index) {
        String pdu = cpiPdu(index);
        ObjectNode unit = resource(pdu, "#PowerDistribution.v1_7_0.PowerDistribution",
                CPI_SELECTORS.get(index), "eConnect-shaped PDU " + (index + 1));
        unit.put("EquipmentType", "RackPDU");
        unit.put("Manufacturer", "Example CPI-shaped");
        status(unit, "Enabled", "OK");
        unit.set("Mains", link(pdu + "/Mains"));
        unit.set("Branches", link(pdu + "/Branches"));
        unit.set("Outlets", link(pdu + "/Outlets"));
        // No Metrics, OutletGroups, chassis link or sensors: not documented.

        double base = 200.0 + index * 50.0;
        double[] watts = new double[C_OUTLETS + 1];
        double[] kwh = new double[C_OUTLETS + 1];
        List<String> outlets = new ArrayList<>();
        for (int o = 1; o <= C_OUTLETS; o++) {
            watts[o] = base + (o % 4) * 25.0;
            kwh[o] = 500.0 + index * 1000.0 + o * 12.0;
            String uri = pdu + "/Outlets/" + o;
            outlets.add(uri);
            ObjectNode outlet = resource(uri, "#Outlet.v1_5_0.Outlet",
                    String.valueOf(o), "Outlet " + o);
            outlet.put("PowerState", "On");
            outlet.put("PowerEnabled", true);
            outlet.put("RatedCurrentAmps", 15.0);
            status(outlet, "Enabled", "OK");
            outlet.putObject("Links").set("BranchCircuit",
                    link(pdu + "/Branches/CB" + ((o - 1) / 3 + 1)));
            excerpt(outlet, "Voltage", 120.0);
            excerpt(outlet, "CurrentAmps", round2(watts[o] / 120.0));
            excerpt(outlet, "PowerWatts", watts[o]);
            excerpt(outlet, "EnergykWh", kwh[o]);
        }
        collection(pdu + "/Outlets", outlets);

        List<String> branches = new ArrayList<>();
        double totalWatts = 0;
        double totalKwh = 0;
        for (int b = 1; b <= C_BRANCHES; b++) {
            double branchWatts = 0;
            double branchKwh = 0;
            for (int o = (b - 1) * 3 + 1; o <= b * 3; o++) {
                branchWatts += watts[o];
                branchKwh += kwh[o];
            }
            totalWatts += branchWatts;
            totalKwh += branchKwh;
            String uri = pdu + "/Branches/CB" + b;
            branches.add(uri);
            ObjectNode branch = resource(uri, "#Circuit.v1_10_0.Circuit", "CB" + b, "CB" + b);
            branch.put("CircuitType", "Branch");
            branch.put("VoltageType", "AC");
            branch.put("BreakerState", "Normal");
            branch.put("PowerState", "On");
            status(branch, "Enabled", "OK");
            excerpt(branch, "CurrentAmps", round2(branchWatts / 120.0));
            excerpt(branch, "PowerWatts", branchWatts);
            excerpt(branch, "EnergykWh", branchKwh);
        }
        collection(pdu + "/Branches", branches);

        collection(pdu + "/Mains", List.of(pdu + "/Mains/AC1"));
        ObjectNode mains = resource(pdu + "/Mains/AC1", "#Circuit.v1_10_0.Circuit",
                "AC1", "AC1");
        mains.put("CircuitType", "Mains");
        mains.put("VoltageType", "AC");
        mains.put("PhaseWiringType", "ThreePhase5Wire");
        mains.put("RatedCurrentAmps", 30.0);
        status(mains, "Enabled", "OK");
        ObjectNode currents = mains.putObject("PolyPhaseCurrentAmps");
        for (int p = 1; p <= 3; p++) {
            excerpt(currents, "Line" + p, round2(totalWatts / 3 / 120.0));
        }
        excerpt(mains, "PowerWatts", totalWatts);
        excerpt(mains, "EnergykWh", totalKwh);
        excerpt(mains, "FrequencyHz", 60.0);
    }

    // ---- shared helpers ---------------------------------------------------------

    private void root() {
        ObjectNode root = resource(ROOT, "#ServiceRoot.v1_6_0.ServiceRoot", "Root", "Root");
        root.put("RedfishVersion", "1.6.0");
        root.set("PowerEquipment", link(ROOT + "/PowerEquipment"));
        root.putObject("Links").set("Sessions", link(SESSIONS));
        // No ProtocolFeaturesSupported at all: $expand is not advertised by
        // either guide, and assuming it is how a poll plan learns to lie.
    }

    private void chassis(String uri, String id, List<String[]> sensors, String sensorType) {
        ObjectNode chassis = resource(uri, "#Chassis.v1_10_0.Chassis", id, id);
        chassis.set("Sensors", link(uri + "/Sensors"));
        status(chassis, "Enabled", "OK");
        List<String> members = new ArrayList<>();
        for (String[] s : sensors) {
            String sensorUri = uri + "/Sensors/" + s[0];
            members.add(sensorUri);
            ObjectNode sensor = resource(sensorUri, sensorType, s[0], s[0]);
            sensor.put("ReadingType", s[1]);
            sensor.put("Reading", Double.parseDouble(s[2]));
            sensor.put("ReadingUnits", s[3]);
            sensor.put("PhysicalContext", "Chassis");
            status(sensor, "Enabled", "OK");
        }
        collection(uri + "/Sensors", members);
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

    private static void excerpt(ObjectNode parent, String property, double reading) {
        parent.putObject(property).put("Reading", reading);
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
