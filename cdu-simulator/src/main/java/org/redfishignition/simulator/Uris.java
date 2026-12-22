package org.redfishignition.simulator;

/**
 * The simulator's fixed tree shape, matching the synthetic fixture in
 * {@code fixtures/cdu-synthetic}. Tests may count requests against these;
 * client code under test should still discover everything by links, which
 * is the point of the exercise.
 */
public final class Uris {

    public static final String ROOT = "/redfish/v1";
    public static final String THERMAL = ROOT + "/ThermalEquipment";
    public static final String CDUS = THERMAL + "/CDUs";
    public static final String UNIT = CDUS + "/1";
    public static final String PRIMARY_CONNECTORS = UNIT + "/PrimaryCoolantConnectors";
    public static final String PRIMARY = PRIMARY_CONNECTORS + "/1";
    public static final String SECONDARY_CONNECTORS = UNIT + "/SecondaryCoolantConnectors";
    public static final String SECONDARY = SECONDARY_CONNECTORS + "/1";
    public static final String PUMPS = UNIT + "/Pumps";
    public static final String FILTERS = UNIT + "/Filters";
    public static final String FILTER = FILTERS + "/1";
    public static final String RESERVOIRS = UNIT + "/Reservoirs";
    public static final String RESERVOIR = RESERVOIRS + "/1";
    public static final String LEAK_DETECTION = UNIT + "/LeakDetection";
    /** Detector collection in the pre-2024.4 layout only. */
    public static final String LEAK_DETECTORS_OLD = LEAK_DETECTION + "/LeakDetectors";
    public static final String UNIT_ENVIRONMENT = UNIT + "/EnvironmentMetrics";

    public static final String CHASSIS_COLLECTION = ROOT + "/Chassis";
    public static final String CHASSIS = CHASSIS_COLLECTION + "/CDU1";
    public static final String SENSORS = CHASSIS + "/Sensors";
    /** Detector collection in the current layout only. */
    public static final String LEAK_DETECTORS = CHASSIS + "/LeakDetectors";
    public static final String CHASSIS_ENVIRONMENT = CHASSIS + "/EnvironmentMetrics";

    public static final String MANAGERS = ROOT + "/Managers";
    public static final String MANAGER = MANAGERS + "/CDU1";
    public static final String SESSION_SERVICE = ROOT + "/SessionService";
    public static final String SESSIONS = SESSION_SERVICE + "/Sessions";

    public static String pump(int id) {
        return PUMPS + "/" + id;
    }

    public static String sensor(String id) {
        return SENSORS + "/" + id;
    }

    public static String session(String id) {
        return SESSIONS + "/" + id;
    }

    private Uris() {
    }
}
