package org.redfishignition.simulator;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Builds the Redfish JSON tree from a {@link PhysicsSnapshot} plus fault
 * state. Property names, excerpt shapes and enum values follow
 * {@code docs/SCHEMA-NOTES.md} (checked against the published DMTF schemas);
 * the operating point matches the synthetic fixture. Built fresh per
 * request — a CDU controller with delusions of grandeur this is not, but
 * 48 small objects is nothing.
 */
final class Resources {

    static final ObjectMapper JSON = new ObjectMapper();

    record SensorDef(String id, String name, String readingType, String units,
                     String physicalContext, int decimals,
                     Function<PhysicsSnapshot, Double> value) {
    }

    record DetectorDef(String id, String name, String type) {
    }

    static final List<DetectorDef> DETECTORS = List.of(
            new DetectorDef("DripTray", "Drip Tray Moisture", "Moisture"),
            new DetectorDef("Overflow", "Reservoir Overflow", "FloatSwitch"));

    static final List<SensorDef> SENSORS = List.of(
            new SensorDef("SecondaryFlow", "Secondary Flow", "LiquidFlowLPM", "L/min", "Chassis", 1,
                    PhysicsSnapshot::secondaryFlowLitersPerMinute),
            new SensorDef("SecondarySupplyTemp", "Secondary Supply Temperature", "Temperature", "Cel",
                    "LiquidOutlet", 2, PhysicsSnapshot::secondarySupplyCelsius),
            new SensorDef("SecondaryReturnTemp", "Secondary Return Temperature", "Temperature", "Cel",
                    "LiquidInlet", 2, PhysicsSnapshot::secondaryReturnCelsius),
            new SensorDef("SecondaryDeltaTemp", "Secondary Delta Temperature", "Temperature", "Cel",
                    "Chassis", 2, PhysicsSnapshot::secondaryDeltaCelsius),
            new SensorDef("SecondarySupplyPressure", "Secondary Supply Pressure", "PressurekPa", "kPa",
                    "LiquidOutlet", 1, PhysicsSnapshot::secondarySupplyKpa),
            new SensorDef("SecondaryReturnPressure", "Secondary Return Pressure", "PressurekPa", "kPa",
                    "LiquidInlet", 1, PhysicsSnapshot::secondaryReturnKpa),
            new SensorDef("SecondaryDeltaPressure", "Secondary Delta Pressure", "PressurekPa", "kPa",
                    "Chassis", 1, PhysicsSnapshot::secondaryDeltaKpa),
            new SensorDef("SecondaryHeatLoad", "Secondary Heat Load", "Heat", "kW", "Chassis", 1,
                    PhysicsSnapshot::secondaryHeatRemovedKw),
            new SensorDef("PrimaryFlow", "Primary Flow", "LiquidFlowLPM", "L/min", "Chassis", 1,
                    PhysicsSnapshot::primaryFlowLitersPerMinute),
            new SensorDef("PrimarySupplyTemp", "Primary Supply Temperature", "Temperature", "Cel",
                    "LiquidInlet", 2, PhysicsSnapshot::primarySupplyCelsius),
            new SensorDef("PrimaryReturnTemp", "Primary Return Temperature", "Temperature", "Cel",
                    "LiquidOutlet", 2, PhysicsSnapshot::primaryReturnCelsius),
            new SensorDef("PrimaryDeltaTemp", "Primary Delta Temperature", "Temperature", "Cel",
                    "Chassis", 2, PhysicsSnapshot::primaryDeltaCelsius),
            new SensorDef("PrimarySupplyPressure", "Primary Supply Pressure", "PressurekPa", "kPa",
                    "LiquidInlet", 1, PhysicsSnapshot::primarySupplyKpa),
            new SensorDef("PrimaryReturnPressure", "Primary Return Pressure", "PressurekPa", "kPa",
                    "LiquidOutlet", 1, PhysicsSnapshot::primaryReturnKpa),
            new SensorDef("PrimaryDeltaPressure", "Primary Delta Pressure", "PressurekPa", "kPa",
                    "Chassis", 1, PhysicsSnapshot::primaryDeltaKpa),
            new SensorDef("PrimaryHeatLoad", "Primary Heat Load", "Heat", "kW", "Chassis", 1,
                    PhysicsSnapshot::primaryHeatRemovedKw),
            new SensorDef("FilterDeltaPressure", "Filter Delta Pressure", "PressurekPa", "kPa",
                    "Chassis", 1, PhysicsSnapshot::filterDeltaKpa),
            new SensorDef("ReservoirLevel", "Reservoir Level", "LiquidLevel", "%", "Chassis", 1,
                    PhysicsSnapshot::reservoirLevelPercent),
            new SensorDef("AmbientTemp", "Ambient Temperature", "Temperature", "Cel", "Chassis", 2,
                    PhysicsSnapshot::ambientCelsius),
            new SensorDef("AmbientHumidity", "Ambient Humidity", "Humidity", "%", "Chassis", 1,
                    PhysicsSnapshot::humidityPercent));

    private final CduSimulator sim;
    private final PhysicsSnapshot s;
    private final Faults faults;

    Resources(CduSimulator sim, PhysicsSnapshot snapshot) {
        this.sim = sim;
        this.s = snapshot;
        this.faults = sim.faults();
    }

    /** Every GET-able URI in the current layout, as lazy builders. */
    Map<String, Supplier<ObjectNode>> routes() {
        Map<String, Supplier<ObjectNode>> routes = new LinkedHashMap<>();
        Layout layout = sim.layout();
        routes.put(Uris.ROOT, this::serviceRoot);
        routes.put(Uris.CHASSIS_COLLECTION, () -> collection(
                "#ChassisCollection.ChassisCollection", "Chassis", "Chassis",
                Uris.CHASSIS_COLLECTION, List.of(Uris.CHASSIS)));
        routes.put(Uris.CHASSIS, this::chassis);
        routes.put(Uris.SENSORS, () -> collection(
                "#SensorCollection.SensorCollection", "Sensors", "Sensors", Uris.SENSORS,
                SENSORS.stream().map(d -> Uris.sensor(d.id())).toList()));
        for (SensorDef def : SENSORS) {
            routes.put(Uris.sensor(def.id()), () -> sensor(def));
        }
        routes.put(Uris.CHASSIS_ENVIRONMENT, () -> environmentMetrics(Uris.CHASSIS_ENVIRONMENT));
        routes.put(Uris.MANAGERS, () -> collection(
                "#ManagerCollection.ManagerCollection", "Managers", "Managers",
                Uris.MANAGERS, List.of(Uris.MANAGER)));
        routes.put(Uris.MANAGER, this::manager);
        routes.put(Uris.SESSION_SERVICE, this::sessionService);
        routes.put(Uris.SESSIONS, () -> collection(
                "#SessionCollection.SessionCollection", "Sessions", "Sessions", Uris.SESSIONS,
                sim.sessionIds().stream().map(Uris::session).toList()));
        for (String sessionId : sim.sessionIds()) {
            routes.put(Uris.session(sessionId), () -> sim.sessionNodeFor(sessionId));
        }

        if (layout == Layout.CURRENT || layout == Layout.CHASSIS_ONLY) {
            routes.put(Uris.LEAK_DETECTORS, () -> collection(
                    "#LeakDetectorCollection.LeakDetectorCollection", "LeakDetectors",
                    "Leak Detectors", Uris.LEAK_DETECTORS,
                    DETECTORS.stream().map(d -> Uris.LEAK_DETECTORS + "/" + d.id()).toList()));
            for (DetectorDef def : DETECTORS) {
                routes.put(Uris.LEAK_DETECTORS + "/" + def.id(),
                        () -> leakDetector(def, Uris.LEAK_DETECTORS + "/" + def.id()));
            }
        }

        if (layout != Layout.CHASSIS_ONLY) {
            routes.put(Uris.THERMAL, this::thermalEquipment);
            routes.put(Uris.CDUS, () -> collection(
                    "#CoolingUnitCollection.CoolingUnitCollection", "CDUs", "CDUs",
                    Uris.CDUS, List.of(Uris.UNIT)));
            routes.put(Uris.UNIT, this::coolingUnit);
            routes.put(Uris.PRIMARY_CONNECTORS, () -> collection(
                    "#CoolantConnectorCollection.CoolantConnectorCollection",
                    "PrimaryCoolantConnectors", "Primary Coolant Connectors",
                    Uris.PRIMARY_CONNECTORS, List.of(Uris.PRIMARY)));
            routes.put(Uris.PRIMARY, this::primaryConnector);
            routes.put(Uris.SECONDARY_CONNECTORS, () -> collection(
                    "#CoolantConnectorCollection.CoolantConnectorCollection",
                    "SecondaryCoolantConnectors", "Secondary Coolant Connectors",
                    Uris.SECONDARY_CONNECTORS, List.of(Uris.SECONDARY)));
            routes.put(Uris.SECONDARY, this::secondaryConnector);
            routes.put(Uris.PUMPS, () -> collection(
                    "#PumpCollection.PumpCollection", "Pumps", "Pumps", Uris.PUMPS,
                    s.pumps().stream().map(p -> Uris.pump(p.id())).toList()));
            for (PhysicsSnapshot.PumpSnapshot pump : s.pumps()) {
                routes.put(Uris.pump(pump.id()), () -> pump(pump));
            }
            routes.put(Uris.FILTERS, () -> collection(
                    "#FilterCollection.FilterCollection", "Filters", "Filters",
                    Uris.FILTERS, List.of(Uris.FILTER)));
            routes.put(Uris.FILTER, this::filter);
            routes.put(Uris.RESERVOIRS, () -> collection(
                    "#ReservoirCollection.ReservoirCollection", "Reservoirs", "Reservoirs",
                    Uris.RESERVOIRS, List.of(Uris.RESERVOIR)));
            routes.put(Uris.RESERVOIR, this::reservoir);
            routes.put(Uris.LEAK_DETECTION, this::leakDetection);
            routes.put(Uris.UNIT_ENVIRONMENT, () -> environmentMetrics(Uris.UNIT_ENVIRONMENT));
            if (layout == Layout.PRE_2024_4) {
                routes.put(Uris.LEAK_DETECTORS_OLD, () -> collection(
                        "#LeakDetectorCollection.LeakDetectorCollection", "LeakDetectors",
                        "Leak Detectors", Uris.LEAK_DETECTORS_OLD,
                        DETECTORS.stream().map(d -> Uris.LEAK_DETECTORS_OLD + "/" + d.id()).toList()));
                for (DetectorDef def : DETECTORS) {
                    routes.put(Uris.LEAK_DETECTORS_OLD + "/" + def.id(),
                            () -> leakDetector(def, Uris.LEAK_DETECTORS_OLD + "/" + def.id()));
                }
            }
        }
        return routes;
    }

    // --- root and infrastructure ---------------------------------------------

    private ObjectNode serviceRoot() {
        SimulatorConfig config = sim.config();
        ObjectNode root = base("#ServiceRoot.v1_22_0.ServiceRoot", "RootService",
                "CDU Redfish Service", Uris.ROOT);
        root.put("RedfishVersion", sim.layout() == Layout.PRE_2024_4 ? "1.15.0" : "1.20.0");
        root.put("UUID", "3f2504e0-4f89-41d3-9a0c-0305e82c3301");
        root.put("Vendor", "Example Cooling");
        root.put("Product", "CDU-1500");

        ObjectNode features = root.putObject("ProtocolFeaturesSupported");
        features.put("FilterQuery", false);
        features.put("SelectQuery", config.selectSupported());
        features.put("ExcerptQuery", config.excerptSupported());
        features.put("OnlyMemberQuery", config.onlyMemberSupported());
        if (sim.expandAdvertised()) {
            ObjectNode expand = features.putObject("ExpandQuery");
            expand.put("Links", true);
            expand.put("NoLinks", true);
            expand.put("ExpandAll", true);
            expand.put("Levels", true);
            expand.put("MaxLevels", 4);
        }
        if (sim.layout() != Layout.CHASSIS_ONLY) {
            link(root, "ThermalEquipment", Uris.THERMAL);
        }
        link(root, "Chassis", Uris.CHASSIS_COLLECTION);
        link(root, "Managers", Uris.MANAGERS);
        link(root, "SessionService", Uris.SESSION_SERVICE);
        link(root.putObject("Links"), "Sessions", Uris.SESSIONS);
        return root;
    }

    private ObjectNode manager() {
        ObjectNode node = base("#Manager.v1_25_0.Manager", "CDU1", "CDU Controller", Uris.MANAGER);
        node.put("ManagerType", "ManagementController");
        node.put("FirmwareVersion", firmware());
        node.put("Model", "CDU-1500");
        node.set("Status", status("Enabled", "OK"));
        ArrayNode forChassis = node.putObject("Links").putArray("ManagerForChassis");
        forChassis.addObject().put("@odata.id", Uris.CHASSIS);
        return node;
    }

    private ObjectNode sessionService() {
        ObjectNode node = base("#SessionService.v1_2_0.SessionService", "SessionService",
                "Session Service", Uris.SESSION_SERVICE);
        node.set("Status", status("Enabled", "OK"));
        node.put("ServiceEnabled", true);
        node.put("SessionTimeout", sim.sessionTtl().toSeconds());
        link(node, "Sessions", Uris.SESSIONS);
        return node;
    }

    // --- cooling unit -----------------------------------------------------------

    private ObjectNode thermalEquipment() {
        ObjectNode node = base("#ThermalEquipment.v1_2_0.ThermalEquipment", "ThermalEquipment",
                "Thermal Equipment", Uris.THERMAL);
        node.set("Status", status("Enabled", unitHealth()));
        link(node, "CDUs", Uris.CDUS);
        return node;
    }

    private ObjectNode coolingUnit() {
        ObjectNode node = base("#CoolingUnit.v1_6_0.CoolingUnit", "1", "Row CDU 1", Uris.UNIT);
        node.put("EquipmentType", "CDU");
        node.put("Manufacturer", "Example Cooling");
        node.put("Model", "CDU-1500");
        node.put("SerialNumber", "SYN-CDU-0001");
        node.put("PartNumber", "CDU1500-A");
        node.put("FirmwareVersion", firmware());
        node.put("Version", "A2");
        node.put("CoolingCapacityWatts", 1500000);
        node.put("RatedThermalLossToAirWatts", 18000);
        ObjectNode status = status("Enabled", unitHealth());
        status.put("HealthRollup", unitHealth());
        node.set("Status", status);
        node.set("Coolant", pg25Coolant());
        link(node, "PrimaryCoolantConnectors", Uris.PRIMARY_CONNECTORS);
        link(node, "SecondaryCoolantConnectors", Uris.SECONDARY_CONNECTORS);
        link(node, "Pumps", Uris.PUMPS);
        link(node, "Filters", Uris.FILTERS);
        link(node, "Reservoirs", Uris.RESERVOIRS);
        link(node, "LeakDetection", Uris.LEAK_DETECTION);
        link(node, "EnvironmentMetrics", Uris.UNIT_ENVIRONMENT);
        ObjectNode links = node.putObject("Links");
        links.putArray("Chassis").addObject().put("@odata.id", Uris.CHASSIS);
        links.putArray("ManagedBy").addObject().put("@odata.id", Uris.MANAGER);
        node.putObject("Actions").putObject("#CoolingUnit.SetMode")
                .put("target", Uris.UNIT + "/Actions/CoolingUnit.SetMode");
        return node;
    }

    private ObjectNode secondaryConnector() {
        boolean offline = faults.secondaryOffline;
        ObjectNode node = base("#CoolantConnector.v1_5_0.CoolantConnector", "1",
                "Technology (secondary) connection", Uris.SECONDARY);
        node.set("Status", offline
                ? status("UnavailableOffline", "Critical")
                : status("Enabled", s.anyPumpFailed() ? "Warning" : "OK"));
        node.put("CoolantConnectorType", "Pair");
        node.set("Coolant", pg25Coolant());
        node.put("CoolingLoopName", "Technology loop");
        node.put("RatedFlowLitersPerMinute", 1800);
        node.put("RatedPressurekPa", 900);
        node.set("FlowLitersPerMinute", excerpt(s.secondaryFlowLitersPerMinute(), 1, "SecondaryFlow", offline));
        node.set("SupplyTemperatureCelsius", excerpt(s.secondarySupplyCelsius(), 2, "SecondarySupplyTemp", offline));
        node.set("ReturnTemperatureCelsius", excerpt(s.secondaryReturnCelsius(), 2, "SecondaryReturnTemp", offline));
        node.set("DeltaTemperatureCelsius", excerpt(s.secondaryDeltaCelsius(), 2, "SecondaryDeltaTemp", offline));
        node.set("SupplyPressurekPa", excerpt(s.secondarySupplyKpa(), 1, "SecondarySupplyPressure", offline));
        node.set("ReturnPressurekPa", excerpt(s.secondaryReturnKpa(), 1, "SecondaryReturnPressure", offline));
        node.set("DeltaPressurekPa", excerpt(s.secondaryDeltaKpa(), 1, "SecondaryDeltaPressure", offline));
        node.set("HeatRemovedkW", excerpt(s.secondaryHeatRemovedKw(), 1, "SecondaryHeatLoad", offline));

        // This CDU regulates on supply temperature and flow. The other
        // loops exist in the schema and on the wire, Disabled, with stale
        // setpoints a client must not mistake for active control.
        node.set("SupplyTemperatureControlCelsius", control(
                s.supplySetpointCelsius(), offline ? null : round(s.secondarySupplyCelsius(), 2),
                20, 40, "Automatic"));
        node.set("FlowControlLitersPerMinute", control(
                s.flowSetpointLitersPerMinute(), offline ? null : round(s.secondaryFlowLitersPerMinute(), 1),
                300, 1800, "Automatic"));
        node.set("DeltaPressureControlkPa", control(
                s.deltaPressureSetpointKpa(), null, 80, 350, "Disabled"));
        node.set("DeltaTemperatureControlCelsius", control(
                s.deltaTemperatureSetpointCelsius(), null, 5, 18, "Disabled"));
        node.set("ReturnTemperatureControlCelsius", control(
                s.returnTemperatureSetpointCelsius(), null, 25, 55, "Disabled"));
        return node;
    }

    private ObjectNode primaryConnector() {
        boolean offline = faults.primaryOffline;
        ObjectNode node = base("#CoolantConnector.v1_5_0.CoolantConnector", "1",
                "Facility (primary) connection", Uris.PRIMARY);
        node.set("Status", offline ? status("UnavailableOffline", "Critical") : status("Enabled", "OK"));
        node.put("CoolantConnectorType", "Pair");
        ObjectNode coolant = node.putObject("Coolant");
        coolant.put("CoolantType", "Water");
        coolant.put("AdditivePercent", 0);
        coolant.put("SpecificHeatkJoulesPerKgK", CduPhysics.PRIMARY_CP_KJ_KG_K);
        coolant.put("DensityKgPerCubicMeter", CduPhysics.PRIMARY_DENSITY_KG_M3);
        node.put("CoolingLoopName", "Facility loop");
        node.put("RatedFlowLitersPerMinute", 2600);
        node.put("RatedPressurekPa", 1000);
        node.set("FlowLitersPerMinute", excerpt(s.primaryFlowLitersPerMinute(), 1, "PrimaryFlow", offline));
        node.set("SupplyTemperatureCelsius", excerpt(s.primarySupplyCelsius(), 2, "PrimarySupplyTemp", offline));
        node.set("ReturnTemperatureCelsius", excerpt(s.primaryReturnCelsius(), 2, "PrimaryReturnTemp", offline));
        node.set("DeltaTemperatureCelsius", excerpt(s.primaryDeltaCelsius(), 2, "PrimaryDeltaTemp", offline));
        node.set("SupplyPressurekPa", excerpt(s.primarySupplyKpa(), 1, "PrimarySupplyPressure", offline));
        node.set("ReturnPressurekPa", excerpt(s.primaryReturnKpa(), 1, "PrimaryReturnPressure", offline));
        node.set("DeltaPressurekPa", excerpt(s.primaryDeltaKpa(), 1, "PrimaryDeltaPressure", offline));
        node.set("HeatRemovedkW", excerpt(s.primaryHeatRemovedKw(), 1, "PrimaryHeatLoad", offline));
        ObjectNode valve = node.putObject("ValvePositionPercent");
        if (offline) {
            valve.putNull("Reading");
        } else {
            valve.put("Reading", round(s.primaryValvePercent(), 1));
        }
        return node;
    }

    private ObjectNode pump(PhysicsSnapshot.PumpSnapshot pump) {
        ObjectNode node = base("#Pump.v1_2_0.Pump", String.valueOf(pump.id()),
                "Secondary Pump " + pump.id(), Uris.pump(pump.id()));
        node.put("PumpType", "Liquid");
        if (pump.failed()) {
            ObjectNode status = status("UnavailableOffline", "Critical");
            ArrayNode conditions = status.putArray("Conditions");
            ObjectNode condition = conditions.addObject();
            condition.put("MessageId", "CDU.1.0.PumpFault");
            condition.put("Message", "Pump " + pump.id() + " drive fault; spare pump in service");
            condition.put("Severity", "Critical");
            condition.putObject("OriginOfCondition").put("@odata.id", Uris.pump(pump.id()));
            node.set("Status", status);
        } else if (pump.standby()) {
            node.set("Status", status("StandbySpare", "OK"));
        } else {
            node.set("Status", status("Enabled", "OK"));
        }
        node.put("ServiceHours", round(pump.serviceHours(), 1));
        ObjectNode speed = node.putObject("PumpSpeedPercent");
        speed.put("Reading", round(pump.speedPercent(), 1));
        speed.put("SpeedRPM", round(pump.speedRpm(), 0));
        node.set("SpeedControlPercent", control(
                pump.running() ? round(pump.speedPercent(), 1) : 0.0,
                round(pump.speedPercent(), 1), 0, 100, "Automatic"));
        node.set("InletPressurekPa",
                excerpt(s.secondaryReturnKpa(), 1, "SecondaryReturnPressure", faults.secondaryOffline));
        node.putObject("Actions").putObject("#Pump.SetMode")
                .put("target", Uris.pump(pump.id()) + "/Actions/Pump.SetMode");
        return node;
    }

    private ObjectNode filter() {
        ObjectNode node = base("#Filter.v1_1_1.Filter", "1", "Secondary Side Filter", Uris.FILTER);
        node.set("Status", status("Enabled", filterHealth()));
        node.put("ServiceHours", round(s.filterServiceHours(), 1));
        node.put("RatedServiceHours", 8760);
        node.put("ServicedDate", "2026-09-01T00:00:00Z");
        node.put("Replaceable", true);
        node.put("HotPluggable", false);
        node.set("DeltaLiquidPressurekPa",
                excerpt(s.filterDeltaKpa(), 1, "FilterDeltaPressure", faults.secondaryOffline));
        return node;
    }

    private ObjectNode reservoir() {
        ObjectNode node = base("#Reservoir.v1_0_2.Reservoir", "1", "Expansion Reservoir", Uris.RESERVOIR);
        node.put("ReservoirType", "Reserve");
        node.set("Status", status("Enabled", reservoirHealth()));
        node.put("CapacityLiters", 240);
        node.set("FluidLevelPercent", excerpt(s.reservoirLevelPercent(), 1, "ReservoirLevel", false));
        node.put("FluidLevelStatus", reservoirHealth());
        node.putObject("InternalPressurekPa").put("Reading", round(s.reservoirInternalKpa(), 1));
        node.set("Coolant", pg25Coolant());
        return node;
    }

    // --- leak detection -----------------------------------------------------------

    private ObjectNode leakDetection() {
        ObjectNode node = base(
                sim.layout() == Layout.PRE_2024_4
                        ? "#LeakDetection.v1_1_0.LeakDetection"
                        : "#LeakDetection.v1_2_0.LeakDetection",
                "LeakDetection", "Leak Detection", Uris.LEAK_DETECTION);
        node.set("Status", status("Enabled", leakHealth()));
        if (sim.layout() == Layout.PRE_2024_4) {
            // Old firmware: no groups rollup, just the deprecated collection.
            link(node, "LeakDetectors", Uris.LEAK_DETECTORS_OLD);
        } else {
            ArrayNode groups = node.putArray("LeakDetectorGroups");
            ObjectNode group = groups.addObject();
            group.put("GroupName", "CDU internal");
            group.putObject("Status").put("Health", leakHealth());
            group.set("HumidityPercent", excerpt(s.humidityPercent(), 1, "AmbientHumidity", false));
            ArrayNode detectors = group.putArray("Detectors");
            for (DetectorDef def : DETECTORS) {
                ObjectNode detector = detectors.addObject();
                detector.put("DataSourceUri", Uris.LEAK_DETECTORS + "/" + def.id());
                detector.put("DeviceName", def.name());
                detector.put("DetectorState", faults.detectorState(def.id()));
                detector.put("PhysicalContext", "Chassis");
            }
        }
        return node;
    }

    private ObjectNode leakDetector(DetectorDef def, String uri) {
        String state = faults.detectorState(def.id());
        ObjectNode node = base(
                sim.layout() == Layout.PRE_2024_4
                        ? "#LeakDetector.v1_2_0.LeakDetector"
                        : "#LeakDetector.v1_6_1.LeakDetector",
                def.id(), def.name(), uri);
        node.put("LeakDetectorType", def.type());
        node.put("DetectorState", state);
        node.put("Enabled", true);
        node.set("Status", switch (state) {
            case "Critical" -> status("Enabled", "Critical");
            case "Warning" -> status("Enabled", "Warning");
            case "Absent" -> status("Absent", "Critical");
            case "Unavailable" -> status("UnavailableOffline", "Critical");
            default -> status("Enabled", "OK");
        });
        node.put("PhysicalContext", "Chassis");
        node.put("WarningReactionType", "None");
        node.put("CriticalReactionType", "None");
        node.put("ReactionDelaySeconds", 30);
        return node;
    }

    // --- chassis ------------------------------------------------------------------

    private ObjectNode chassis() {
        ObjectNode node = base(
                sim.layout() == Layout.PRE_2024_4
                        ? "#Chassis.v1_20_0.Chassis"
                        : "#Chassis.v1_29_0.Chassis",
                "CDU1", "Row CDU 1 Chassis", Uris.CHASSIS);
        node.put("ChassisType", "StandAlone");
        node.put("Manufacturer", "Example Cooling");
        node.put("Model", "CDU-1500");
        node.put("SerialNumber", "SYN-CDU-0001");
        node.set("Status", status("Enabled", unitHealth()));
        link(node, "Sensors", Uris.SENSORS);
        if (sim.layout() != Layout.PRE_2024_4) {
            link(node, "LeakDetectors", Uris.LEAK_DETECTORS);
        }
        link(node, "EnvironmentMetrics", Uris.CHASSIS_ENVIRONMENT);
        ObjectNode links = node.putObject("Links");
        if (sim.layout() != Layout.CHASSIS_ONLY) {
            links.putArray("CoolingUnits").addObject().put("@odata.id", Uris.UNIT);
        }
        links.putArray("ManagedBy").addObject().put("@odata.id", Uris.MANAGER);
        return node;
    }

    private ObjectNode sensor(SensorDef def) {
        ObjectNode node = base("#Sensor.v1_14_0.Sensor", def.id(), def.name(), Uris.sensor(def.id()));
        node.put("ReadingType", def.readingType());
        boolean absent = faults.absentSensors.contains(def.id());
        boolean blind = faults.sensorBlind(def.id()) || connectorOfflineFor(def.id());
        if (blind) {
            node.putNull("Reading");
        } else {
            node.put("Reading", round(def.value().apply(s), def.decimals()));
        }
        node.put("ReadingUnits", def.units());
        node.set("Status", absent
                ? status("Absent", "Critical")
                : blind ? status("Enabled", "Warning") : status("Enabled", "OK"));
        node.put("PhysicalContext", def.physicalContext());
        node.put("SensingInterval", "PT2S");
        node.put("Enabled", true);
        addThresholds(node, def.id());
        return node;
    }

    private void addThresholds(ObjectNode node, String sensorId) {
        switch (sensorId) {
            case "SecondarySupplyTemp" -> {
                ObjectNode t = node.putObject("Thresholds");
                threshold(t, "UpperCaution", 35, "Increasing");
                threshold(t, "UpperCritical", 38, "Increasing");
                threshold(t, "LowerCritical", 18, "Decreasing");
            }
            case "SecondaryFlow" -> threshold(node.putObject("Thresholds"),
                    "LowerCritical", 300, "Decreasing");
            case "FilterDeltaPressure" -> {
                ObjectNode t = node.putObject("Thresholds");
                threshold(t, "UpperCaution", 55, "Increasing");
                threshold(t, "UpperCritical", 110, "Increasing");
            }
            case "ReservoirLevel" -> {
                ObjectNode t = node.putObject("Thresholds");
                threshold(t, "LowerCaution", 25, "Decreasing");
                threshold(t, "LowerCritical", 10, "Decreasing");
            }
            default -> {
                // Most sensors on real controllers publish no thresholds.
            }
        }
    }

    private static void threshold(ObjectNode thresholds, String name, double reading, String activation) {
        ObjectNode t = thresholds.putObject(name);
        t.put("Reading", reading);
        t.put("Activation", activation);
    }

    private ObjectNode environmentMetrics(String uri) {
        ObjectNode node = base("#EnvironmentMetrics.v1_7_0.EnvironmentMetrics",
                "EnvironmentMetrics", "Environment Metrics", uri);
        node.set("TemperatureCelsius", excerpt(s.ambientCelsius(), 2, "AmbientTemp", false));
        node.set("HumidityPercent", excerpt(s.humidityPercent(), 1, "AmbientHumidity", false));
        node.putObject("DewPointCelsius").put("Reading", round(s.dewPointCelsius(), 2));
        node.putObject("PowerWatts").put("Reading", round(s.powerWatts(), 0));
        node.putObject("EnergykWh").put("Reading", round(s.energyKwh(), 1));
        return node;
    }

    // --- health rollups -------------------------------------------------------------

    private String leakHealth() {
        if (faults.anyLeak("Critical") || faults.anyLeak("Absent") || faults.anyLeak("Unavailable")) {
            return "Critical";
        }
        return faults.anyLeak("Warning") ? "Warning" : "OK";
    }

    private String filterHealth() {
        if (s.filterDeltaKpa() > 110) {
            return "Critical";
        }
        return s.filterDeltaKpa() > 55 ? "Warning" : "OK";
    }

    private String reservoirHealth() {
        if (s.reservoirLevelPercent() < 10) {
            return "Critical";
        }
        return s.reservoirLevelPercent() < 25 ? "Warning" : "OK";
    }

    private String unitHealth() {
        if ("Critical".equals(leakHealth()) || faults.primaryOffline || faults.secondaryOffline
                || "Critical".equals(filterHealth()) || "Critical".equals(reservoirHealth())) {
            return "Critical";
        }
        if (s.anyPumpFailed() || !"OK".equals(leakHealth()) || !"OK".equals(filterHealth())
                || !"OK".equals(reservoirHealth())
                || !faults.nullSensors.isEmpty() || !faults.absentSensors.isEmpty()) {
            return "Warning";
        }
        return "OK";
    }

    private boolean connectorOfflineFor(String sensorId) {
        if (sensorId.startsWith("Secondary") || sensorId.equals("FilterDeltaPressure")) {
            return faults.secondaryOffline;
        }
        return sensorId.startsWith("Primary") && faults.primaryOffline;
    }

    private String firmware() {
        return sim.layout() == Layout.PRE_2024_4 ? "1.9.3" : "2.4.1";
    }

    // --- JSON helpers -----------------------------------------------------------------

    static ObjectNode base(String type, String id, String name, String uri) {
        ObjectNode node = JSON.createObjectNode();
        node.put("@odata.type", type);
        node.put("Id", id);
        node.put("Name", name);
        node.put("@odata.id", uri);
        return node;
    }

    static ObjectNode collection(String type, String id, String name, String uri, List<String> members) {
        ObjectNode node = base(type, id, name, uri);
        ArrayNode array = node.putArray("Members");
        for (String member : members) {
            array.addObject().put("@odata.id", member);
        }
        node.put("Members@odata.count", members.size());
        return node;
    }

    static ObjectNode status(String state, String health) {
        ObjectNode node = JSON.createObjectNode();
        node.put("State", state);
        node.put("Health", health);
        return node;
    }

    static void link(ObjectNode node, String property, String uri) {
        node.putObject(property).put("@odata.id", uri);
    }

    /** SensorExcerpt: Reading (or null when blind/offline) + DataSourceUri. */
    private ObjectNode excerpt(double value, int decimals, String sensorId, boolean offline) {
        ObjectNode node = JSON.createObjectNode();
        if (offline || faults.sensorBlind(sensorId)) {
            node.putNull("Reading");
        } else {
            node.put("Reading", round(value, decimals));
        }
        node.put("DataSourceUri", Uris.sensor(sensorId));
        return node;
    }

    /** ControlSingleLoopExcerpt. No DataSourceUri: no Control resources are simulated. */
    private static ObjectNode control(double setPoint, Double reading,
                                      double min, double max, String mode) {
        ObjectNode node = JSON.createObjectNode();
        node.put("SetPoint", setPoint);
        if (reading != null) {
            node.put("Reading", reading.doubleValue());
        }
        node.put("AllowableMin", min);
        node.put("AllowableMax", max);
        node.put("ControlMode", mode);
        return node;
    }

    private ObjectNode pg25Coolant() {
        ObjectNode coolant = JSON.createObjectNode();
        coolant.put("CoolantType", "Water");
        coolant.put("AdditiveName", "Propylene glycol (PG25)");
        coolant.put("AdditivePercent", 25);
        coolant.put("SpecificHeatkJoulesPerKgK", CduPhysics.SECONDARY_CP_KJ_KG_K);
        coolant.put("DensityKgPerCubicMeter", CduPhysics.SECONDARY_DENSITY_KG_M3);
        coolant.put("ServiceHours", round(s.coolantServiceHours(), 1));
        coolant.put("RatedServiceHours", 43800);
        return coolant;
    }

    static double round(double value, int decimals) {
        double factor = Math.pow(10, decimals);
        return Math.round(value * factor) / factor;
    }
}
