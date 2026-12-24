package org.redfishignition.core.model;

import com.fasterxml.jackson.databind.JsonNode;
import org.redfishignition.core.discovery.DiscoveredPower;
import org.redfishignition.core.discovery.DiscoveredPower.DiscoveredChassis;
import org.redfishignition.core.discovery.DiscoveredPower.DiscoveredUnit;
import org.redfishignition.core.discovery.ResourceRef;
import org.redfishignition.core.model.CduModelBuilder.Segments;
import org.redfishignition.core.model.TagNode.RateClass;
import org.redfishignition.core.transport.RedfishJson;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Builds the curated rack-power browse tree (docs/POWER.md): mains, branches,
 * outlets, outlet groups, unit metrics, attached environmental sensors, and
 * transfer-switch state — metering first, everything read-only. Property
 * names were checked against the published DMTF schemas (Circuit v1_10_0,
 * Outlet v1_5_0, OutletGroup v1_2_0, PowerDistribution v1_7_0,
 * PowerDistributionMetrics v1_5_0, PowerEquipment v1_2_0; docs/POWER.md
 * records the check). A property not published at discovery is not a tag,
 * and nothing is recomputed (D-05): {@code LoadPercent} exists only where
 * the schema's {@code PowerLoadPercent} excerpt was published — current over
 * rating is arithmetic an engineer can own in Ignition, with the de-rating
 * assumption visible, and the driver will not make it for them. Units are
 * the schema's (W, VA, A, kWh), never rescaled to kW/kVA behind the scenes.
 *
 * <p><b>The sensor-explosion problem, and the two shapes.</b> A PDU may
 * publish a {@code Sensor} resource per reading (DMTF's mockup: 117 of 199
 * resources), and polling those one GET each is the HTTP storm this driver
 * exists to avoid. Two shapes occur, handled per excerpt, not per device:
 * <ul>
 *   <li><b>Inline</b> — the excerpt carries {@code Reading} (with or without
 *       a {@code DataSourceUri} naming the Sensor behind it). The tag reads
 *       the circuit/outlet resource; the Sensor is never polled. A whole
 *       outlet is one GET however many tags subscribe, and a fully
 *       subscribed Outlets collection can be one verified {@code $expand}
 *       GET.</li>
 *   <li><b>Sensor-resource</b> — the excerpt names a {@code DataSourceUri}
 *       but carries no {@code Reading}. The tag's source is that Sensor
 *       resource, so coalescing is per sensor (one reading, honestly one
 *       resource) and the Sensors collection is registered for the same
 *       verified-{@code $expand} treatment: fully subscribed, one GET;
 *       a stack that lies about {@code $expand} falls back stickily inside
 *       the engine, per-resource, and the GET count says so.</li>
 * </ul>
 * An excerpt with a null {@code Reading} stays inline and reports no value:
 * the device published the excerpt and said null, and chasing its Sensor
 * for a better answer would be picking which of the device's statements to
 * believe. Sensors no excerpt references and no environmental type claims
 * are not crawled into tags — an unlinked electrical sensor cannot be
 * honestly attributed to an outlet, and guessing by Id is how a screen ends
 * up metering the wrong rack.
 *
 * <p>Writes: none exist in this tree, at any config. {@code writesEnabled}
 * is ignored here by design; see {@link PowerWrites} and docs/POWER-WRITES.md.
 */
public final class PowerModelBuilder {

    private record ExcerptDef(String tag, String property, String units, String description) {
    }

    /** Electrical excerpts shared by Circuit and Outlet, schema names exact. */
    private static final List<ExcerptDef> CIRCUIT_EXCERPTS = List.of(
            new ExcerptDef("Voltage", "Voltage", "V",
                    "Voltage, as published (Info/VoltageType says line-to-line or "
                            + "line-to-neutral where published; Phases/ is the same voltage, "
                            + "not additional)"),
            new ExcerptDef("Current", "CurrentAmps", "A", "Current"),
            new ExcerptDef("Power", "PowerWatts", "W",
                    "Real power, as published (phases, branches and outlets below are "
                            + "the same power, not additional)"),
            new ExcerptDef("Energy", "EnergykWh", "kWh",
                    "Cumulative energy, as published (may reset at the device; no "
                            + "synthetic lifetime counter)"),
            new ExcerptDef("Frequency", "FrequencyHz", "Hz", "Frequency"),
            new ExcerptDef("LoadPercent", "PowerLoadPercent", "%",
                    "Power load, as published (never recomputed from rating)"),
            new ExcerptDef("UnbalancedCurrentPercent", "UnbalancedCurrentPercent", "%",
                    "Current imbalance between phases, as published"),
            new ExcerptDef("UnbalancedVoltagePercent", "UnbalancedVoltagePercent", "%",
                    "Voltage imbalance between phases, as published"));

    /** Outlet has no imbalance excerpts in the schema; the rest is shared. */
    private static final List<ExcerptDef> OUTLET_EXCERPTS = CIRCUIT_EXCERPTS.subList(0, 6);

    /** PolyPhase objects: property, tag folder, units. Keys inside are the
     *  schema's (Line1, Line1ToNeutral, Neutral, ...) and are taken as
     *  published — a key the service did not publish is not a tag, and a
     *  newer schema's key needs no driver release. */
    private static final List<ExcerptDef> POLYPHASE = List.of(
            new ExcerptDef("Voltage", "PolyPhaseVoltage", "V", "Phase voltage"),
            new ExcerptDef("Current", "PolyPhaseCurrentAmps", "A", "Phase current"),
            new ExcerptDef("Power", "PolyPhasePowerWatts", "W", "Phase real power"),
            new ExcerptDef("Energy", "PolyPhaseEnergykWh", "kWh", "Phase cumulative energy"));

    private static final List<ExcerptDef> METRICS_EXCERPTS = List.of(
            new ExcerptDef("Power", "PowerWatts", "W", "Unit real power, as published"),
            new ExcerptDef("Energy", "EnergykWh", "kWh", "Unit cumulative energy"),
            new ExcerptDef("LoadPercent", "PowerLoadPercent", "%",
                    "Unit power load, as published (never recomputed)"),
            new ExcerptDef("Temperature", "TemperatureCelsius", "°C", "Temperature"),
            new ExcerptDef("AmbientTemperature", "AmbientTemperatureCelsius", "°C",
                    "Ambient temperature"),
            new ExcerptDef("Humidity", "HumidityPercent", "%", "Relative humidity"),
            new ExcerptDef("AbsoluteHumidity", "AbsoluteHumidity", "g/m3", "Absolute humidity"),
            new ExcerptDef("ChargePercent", "ChargePercent", "%", "Charge level"));

    /**
     * Chassis sensor types curated as environmental accessories. Door and
     * leak are deliberately not here: the Sensor schema has no such
     * ReadingType — leak is a {@code LeakDetector}, door is
     * {@code Chassis.PhysicalSecurity.IntrusionSensor}, and a vendor encoding
     * either as a Percent sensor stays in Raw/ until hardware shows it.
     */
    private static final Map<String, String> ENVIRONMENTAL_TYPES = Map.of(
            "Temperature", "°C",
            "Humidity", "%",
            "AbsoluteHumidity", "g/m3",
            "AirFlow", "[ft_i]3/min");

    private PowerModelBuilder() {
    }

    public static BrowseTree build(DiscoveredPower service, ModelConfig config) {
        return new Builder(service, config).build();
    }

    private static final class Builder {
        private final DiscoveredPower service;
        private final ModelConfig config;
        private final List<TagNode> tags = new ArrayList<>();
        private final List<BrowseTree.Folder> folders = new ArrayList<>();
        private final Map<String, List<String>> collections = new LinkedHashMap<>();
        /** Sensor resources tags actually read, for collection registration. */
        private final Set<String> sensorSources = new LinkedHashSet<>();
        private final List<String> modelWarnings = new ArrayList<>();
        /** Stray inline Sensors objects, summarised: a stack that prints one
         *  per circuit must not make the warnings tag a copy of its tree. */
        private int straySensors;
        private String firstStraySensors;
        /** Schema keys run to about a dozen; a hundred phase keys is a defect. */
        private static final int MAX_PHASE_KEYS = 24;

        Builder(DiscoveredPower service, ModelConfig config) {
            this.service = service;
            this.config = config;
        }

        BrowseTree build() {
            ResourceRef root = service.serviceRoot();
            fieldIfPresent("Diagnostics/RedfishVersion", root, ValueType.STRING, null,
                    "Redfish version as published", RateClass.SLOW, false, "RedfishVersion");
            tag("Diagnostics/DiscoveryOutcome", ValueType.STRING, null, root.uri(),
                    Extraction.staticText(service.outcome().name()),
                    service.outcomeDetail(), RateClass.SLOW, false);
            tag("Diagnostics/ServiceRootUri", ValueType.STRING, null, root.uri(),
                    Extraction.staticText(root.uri()), "Service root URI", RateClass.SLOW, false);
            if (!service.unclaimedCollections().isEmpty()) {
                tag("Diagnostics/UnclaimedCollections", ValueType.STRING, null, root.uri(),
                        Extraction.staticText(String.join(", ", service.unclaimedCollections())),
                        "Power collections present but not claimed by this device type "
                                + "(reachable via Raw/)", RateClass.SLOW, false);
            }
            Segments unitSegments = new Segments();
            unitSegments.allocate("Raw");
            unitSegments.allocate("Diagnostics");
            int index = 0;
            for (DiscoveredUnit unit : service.units()) {
                index++;
                String prefix = unit.kind() == DiscoveredPower.Kind.RACK_PDU
                        ? "PDU" : "TransferSwitch";
                String base = unitSegments.allocate(
                        CduModelBuilder.segment(prefix, unit.unit().id(), index));
                buildUnit(base, unit);
            }
            // One registration for every sensor a tag reads, so a fully
            // subscribed sensor set can expand; a partial set stays
            // per-resource (the compiler's all-members rule).
            registerCollectionUris(List.copyOf(sensorSources));
            return new BrowseTree(config, service.outcome().name(), service.outcomeDetail(),
                    service.discoveredAt(), mergedWarnings(), tags, folders,
                    Map.of(), collections);
        }

        private List<String> mergedWarnings() {
            List<String> all = new ArrayList<>(service.warnings());
            all.addAll(modelWarnings);
            if (straySensors > 0) {
                all.add(straySensors + " resource(s) publish a non-schema Sensors object "
                        + "inside the resource (first: " + firstStraySensors + "); not curated "
                        + "(readings arrive through the excerpts, the objects themselves are "
                        + "reachable via Raw/)");
            }
            return List.copyOf(all);
        }

        private void buildUnit(String base, DiscoveredUnit unit) {
            ResourceRef ref = unit.unit();
            statusTags(base, ref);
            String info = base + "/Info";
            for (String field : List.of("EquipmentType", "Manufacturer", "Model", "SerialNumber",
                    "PartNumber", "SparePartNumber", "FirmwareVersion", "Version",
                    "ProductionDate", "AssetTag", "UserLabel", "UUID")) {
                fieldIfPresent(info + "/" + field, ref, ValueType.STRING, null, field,
                        RateClass.SLOW, false, field);
            }
            fieldIfPresent(info + "/PowerCapacityVA", ref, ValueType.LONG, "VA",
                    "Rated apparent-power capacity", RateClass.SLOW, false, "PowerCapacityVA");
            fieldIfPresent(info + "/PowerRestorePolicy", ref, ValueType.STRING, null,
                    "Power restore policy, read-only (docs/POWER-WRITES.md)",
                    RateClass.SLOW, false, "PowerRestorePolicy");
            tag(base + "/Diagnostics/ResourceUri", ValueType.STRING, null, ref.uri(),
                    Extraction.staticText(ref.uri()), "PowerDistribution URI",
                    RateClass.SLOW, false);
            fieldIfPresent(base + "/Diagnostics/SchemaType", ref, ValueType.STRING, null,
                    "Published @odata.type", RateClass.SLOW, false, "@odata.type");

            transfer(base + "/Transfer", ref);
            unit.metrics().ifPresent(metrics -> {
                for (ExcerptDef def : METRICS_EXCERPTS) {
                    excerptIfPresent(base + "/Metrics", metrics, def);
                    if (def.property().equals("PowerWatts")) {
                        powerExcerptDetail(base + "/Metrics", metrics, "PowerWatts");
                    }
                }
            });
            circuits(base + "/Mains", "Mains", unit.mains());
            circuits(base + "/Branches", "Branch", unit.branches());
            circuits(base + "/Subfeeds", "Subfeed", unit.subfeeds());
            circuits(base + "/Feeders", "Feeder", unit.feeders());
            outlets(base, unit.outlets());
            outletGroups(base, unit.outletGroups());
            environment(base, unit);
        }

        /** ATS state and criteria, read-only. ActiveMainsId names a Mains Id
         *  as published; the driver does not resolve it to a path, because a
         *  path frozen at discovery would lie after a re-discovery renamed it. */
        private void transfer(String base, ResourceRef ref) {
            String cfg = "TransferConfiguration";
            for (String field : List.of("ActiveMainsId", "PreferredMainsId")) {
                fieldIfPresent(base + "/" + field, ref, ValueType.STRING, null,
                        field + " (a Mains circuit Id, as published)",
                        RateClass.TELEMETRY, false, cfg, field);
            }
            for (String field : List.of("AutoTransferEnabled", "RetransferEnabled",
                    "TransferInhibit", "ClosedTransitionAllowed")) {
                fieldIfPresent(base + "/" + field, ref, ValueType.BOOLEAN, null,
                        field + ", read-only", RateClass.TELEMETRY, false, cfg, field);
            }
            for (String field : List.of("TransferDelaySeconds", "RetransferDelaySeconds",
                    "ClosedTransitionTimeoutSeconds")) {
                fieldIfPresent(base + "/" + field, ref, ValueType.LONG, "s",
                        field + ", read-only", RateClass.SLOW, false, cfg, field);
            }
            // Redundancy health is the transfer switch's own qualification
            // verdict (both sources qualified / one / none on documented
            // firmware), published as published: the sources' states beside
            // it are the evidence, and neither is derived from the other.
            String redundancy = "MainsRedundancy";
            fieldIfPresent(base + "/MainsRedundancy/Health", ref, ValueType.STRING, null,
                    "Mains redundancy health, as published", RateClass.TELEMETRY, false,
                    redundancy, "Status", "Health");
            fieldIfPresent(base + "/MainsRedundancy/State", ref, ValueType.STRING, null,
                    "Mains redundancy state, as published", RateClass.TELEMETRY, false,
                    redundancy, "Status", "State");
            fieldIfPresent(base + "/MainsRedundancy/HealthRollup", ref, ValueType.STRING, null,
                    "Mains redundancy health rollup, as published", RateClass.TELEMETRY, false,
                    redundancy, "Status", "HealthRollup");
            String criteria = "TransferCriteria";
            fieldIfPresent(base + "/Criteria/OverVoltageRMSPercent", ref, ValueType.DOUBLE, "%",
                    "Over-voltage transfer criterion", RateClass.SLOW, false,
                    criteria, "OverVoltageRMSPercentage");
            fieldIfPresent(base + "/Criteria/UnderVoltageRMSPercent", ref, ValueType.DOUBLE, "%",
                    "Under-voltage transfer criterion (negative in the schema)",
                    RateClass.SLOW, false, criteria, "UnderVoltageRMSPercentage");
            fieldIfPresent(base + "/Criteria/OverNominalFrequency", ref, ValueType.DOUBLE, "Hz",
                    "Over-frequency transfer criterion", RateClass.SLOW, false,
                    criteria, "OverNominalFrequencyHz");
            fieldIfPresent(base + "/Criteria/UnderNominalFrequency", ref, ValueType.DOUBLE, "Hz",
                    "Under-frequency transfer criterion", RateClass.SLOW, false,
                    criteria, "UnderNominalFrequencyHz");
            fieldIfPresent(base + "/Criteria/TransferSensitivity", ref, ValueType.STRING, null,
                    "Transfer sensitivity", RateClass.SLOW, false,
                    criteria, "TransferSensitivity");
        }

        private void circuits(String base, String prefix, List<ResourceRef> circuits) {
            registerCollection(circuits);
            Segments segments = new Segments();
            int index = 0;
            for (ResourceRef ref : circuits) {
                index++;
                String path = base + "/" + segments.allocate(
                        CduModelBuilder.segment(prefix, ref.id(), index));
                electrical(path, ref, CIRCUIT_EXCERPTS, true);
                // Breaker state is data with good quality precisely when it
                // says Tripped; the telemetry beside it goes uncertain.
                fieldIfPresent(path + "/BreakerState", ref, ValueType.STRING, null,
                        "Overcurrent device state (Normal, Tripped, Off)",
                        RateClass.TELEMETRY, false, "BreakerState");
                fieldIfPresent(path + "/CriticalCircuit", ref, ValueType.BOOLEAN, null,
                        "Designated critical circuit", RateClass.SLOW, false, "CriticalCircuit");
                fieldIfPresent(path + "/Info/CircuitType", ref, ValueType.STRING, null,
                        "Circuit type", RateClass.SLOW, false, "CircuitType");
                fieldIfPresent(path + "/Info/ElectricalSourceName", ref, ValueType.STRING, null,
                        "Upstream electrical source, as labelled", RateClass.SLOW, false,
                        "ElectricalSourceName");
            }
        }

        private void outlets(String base, List<ResourceRef> outlets) {
            registerCollection(outlets);
            Segments segments = new Segments();
            int index = 0;
            for (ResourceRef ref : outlets) {
                index++;
                String path = base + "/Outlets/" + segments.allocate(
                        CduModelBuilder.segment("Outlet", ref.id(), index));
                // Metering only where published: an unmetered outlet gets
                // state and identity, and no invented 0 A.
                electrical(path, ref, OUTLET_EXCERPTS, false);
                fieldIfPresent(path + "/Info/OutletType", ref, ValueType.STRING, null,
                        "Receptacle type", RateClass.SLOW, false, "OutletType");
                fieldIfPresent(path + "/Info/BranchCircuitUri", ref, ValueType.STRING, null,
                        "Branch circuit feeding this outlet, as linked", RateClass.SLOW, false,
                        "Links", "BranchCircuit", "@odata.id");
            }
        }

        private void outletGroups(String base, List<ResourceRef> groups) {
            registerCollection(groups);
            Segments segments = new Segments();
            int index = 0;
            for (ResourceRef ref : groups) {
                index++;
                String path = base + "/OutletGroups/" + segments.allocate(
                        CduModelBuilder.segment("Group", ref.id(), index));
                excerptIfPresent(path, ref,
                        new ExcerptDef("Power", "PowerWatts", "W", "Group real power"));
                powerExcerptDetail(path, ref, "PowerWatts");
                excerptIfPresent(path, ref,
                        new ExcerptDef("Energy", "EnergykWh", "kWh", "Group cumulative energy"));
                stateAndIdentity(path, ref);
                fieldIfPresent(path + "/Info/OutletGroupType", ref, ValueType.STRING, null,
                        "Outlet group type", RateClass.SLOW, false, "OutletGroupType");
            }
        }

        /** Excerpts, phases, state and ratings shared by circuits and outlets. */
        private void electrical(String path, ResourceRef ref, List<ExcerptDef> excerpts,
                                boolean circuit) {
            // A Sensors object inside a circuit or outlet is in no schema
            // (one vendor guide prints one anyway). Its readings are not
            // attributed by guessing which excerpt they twin; the defect is
            // named in warnings and the object stays reachable via Raw/.
            JsonNode stray = ref.snapshot() == null ? null : ref.snapshot().get("Sensors");
            if (stray != null && stray.isObject() && !stray.has("@odata.id")) {
                if (straySensors++ == 0) {
                    firstStraySensors = ref.uri();
                }
            }
            for (ExcerptDef def : excerpts) {
                excerptIfPresent(path, ref, def);
            }
            powerExcerptDetail(path, ref, "PowerWatts");
            for (ExcerptDef poly : POLYPHASE) {
                if (!circuit && (poly.property().equals("PolyPhasePowerWatts")
                        || poly.property().equals("PolyPhaseEnergykWh"))) {
                    continue; // not in the Outlet schema (current/voltage only)
                }
                JsonNode object = ref.snapshot() == null ? null : ref.snapshot().get(poly.property());
                if (object == null || !object.isObject()) {
                    continue;
                }
                Segments keys = new Segments();
                Iterator<String> names = object.fieldNames();
                int phaseKeys = 0;
                while (names.hasNext()) {
                    String key = names.next();
                    if (key.equals("Oem") || key.contains("@")) {
                        continue;
                    }
                    if (++phaseKeys > MAX_PHASE_KEYS) {
                        modelWarnings.add(ref.uri() + " " + poly.property() + " publishes "
                                + "more than " + MAX_PHASE_KEYS + " phase keys; the rest are "
                                + "not tags (a schema object runs to about a dozen)");
                        break;
                    }
                    String segment = keys.allocate(CduModelBuilder.sanitize(key));
                    if (segment.isEmpty()) {
                        continue;
                    }
                    excerptTag(path + "/Phases/" + poly.tag() + "/" + segment, ref,
                            poly.units(), poly.description() + " (" + key + ")",
                            poly.property(), key);
                }
            }
            stateAndIdentity(path, ref);
            // Which conductor this is, in the schema's words. On a mains
            // collection holding phases, lines and sources side by side this
            // plus CircuitType and the published properties are the
            // classification; Id spelling (Phase_A, Line_A) is never parsed.
            fieldIfPresent(path + "/Info/ElectricalContext", ref, ValueType.STRING, null,
                    "Electrical context (Line1, Line1ToNeutral, Total, ...), as published",
                    RateClass.SLOW, false, "ElectricalContext");
            fieldIfPresent(path + "/Info/RatedCurrent", ref, ValueType.DOUBLE, "A",
                    "Rated maximum current, after de-rating as published",
                    RateClass.SLOW, false, "RatedCurrentAmps");
            fieldIfPresent(path + "/Info/NominalVoltage", ref, ValueType.STRING, null,
                    "Nominal voltage (schema enum)", RateClass.SLOW, false, "NominalVoltage");
            fieldIfPresent(path + "/Info/NominalFrequency", ref, ValueType.DOUBLE, "Hz",
                    "Nominal frequency", RateClass.SLOW, false, "NominalFrequencyHz");
            for (String field : List.of("PhaseWiringType", "VoltageType", "PlugType",
                    "PowerRestorePolicy")) {
                fieldIfPresent(path + "/Info/" + field, ref, ValueType.STRING, null,
                        field + ", read-only", RateClass.SLOW, false, field);
            }
        }

        private void stateAndIdentity(String path, ResourceRef ref) {
            // Off is data: an outlet switched off reads Off with good quality
            // and, where metered, an honest 0. Quality follows Status.State
            // and the poll, never the power state.
            fieldIfPresent(path + "/PowerState", ref, ValueType.STRING, null,
                    "Power state, read-only (switching is deferred, docs/POWER-WRITES.md)",
                    RateClass.TELEMETRY, false, "PowerState");
            fieldIfPresent(path + "/PowerEnabled", ref, ValueType.BOOLEAN, null,
                    "PowerEnabled, as published (the schema's \"can be powered\"; "
                            + "documented firmware also uses it for \"has measurements\", "
                            + "so it is never read as either claim here)",
                    RateClass.TELEMETRY, false, "PowerEnabled");
            fieldIfPresent(path + "/PowerControlLocked", ref, ValueType.BOOLEAN, null,
                    "Power control locked at the device", RateClass.SLOW, false,
                    "PowerControlLocked");
            fieldIfPresent(path + "/Name", ref, ValueType.STRING, null,
                    "Name as published", RateClass.SLOW, false, "Name");
            fieldIfPresent(path + "/UserLabel", ref, ValueType.STRING, null,
                    "User-assigned label", RateClass.SLOW, false, "UserLabel");
            statusTags(path, ref);
        }

        /** Apparent power, PF and reactive power ride the SensorPowerExcerpt
         *  when the stack publishes them inline; never derived from W and VA. */
        private void powerExcerptDetail(String base, ResourceRef ref, String property) {
            fieldIfPresent(base + "/ApparentPower", ref, ValueType.DOUBLE, "VA",
                    "Apparent power, as published", RateClass.TELEMETRY, true,
                    property, "ApparentVA");
            fieldIfPresent(base + "/PowerFactor", ref, ValueType.DOUBLE, null,
                    "Power factor, as published", RateClass.TELEMETRY, true,
                    property, "PowerFactor");
            fieldIfPresent(base + "/ReactivePower", ref, ValueType.DOUBLE, "var",
                    "Reactive power, as published", RateClass.TELEMETRY, true,
                    property, "ReactiveVAR");
        }

        private void environment(String base, DiscoveredUnit unit) {
            Map<String, ResourceRef> sensors = new LinkedHashMap<>();
            for (DiscoveredChassis chassis : unit.chassis()) {
                chassis.sensors().forEach(s -> sensors.putIfAbsent(s.uri(), s));
            }
            unit.unitSensors().forEach(s -> sensors.putIfAbsent(s.uri(), s));

            Segments segments = new Segments();
            int index = 0;
            int uncurated = 0;
            for (ResourceRef ref : sensors.values()) {
                String type = RedfishJson.text(ref.snapshot(), "ReadingType");
                if (type == null || !ENVIRONMENTAL_TYPES.containsKey(type)) {
                    if (!sensorSources.contains(ref.uri())) {
                        uncurated++;
                    }
                    continue;
                }
                index++;
                String path = base + "/Environment/" + segments.allocate(
                        CduModelBuilder.segment("Sensor", ref.id(), index));
                String units = RedfishJson.text(ref.snapshot(), "ReadingUnits");
                if (units == null) {
                    units = ENVIRONMENTAL_TYPES.get(type);
                } else if (units.equals("Cel")) {
                    units = "°C";
                }
                if (present(ref, "Reading")) {
                    sensorSources.add(ref.uri());
                    tag(path + "/Reading", ValueType.DOUBLE, units, ref.uri(),
                            Extraction.field("Reading"), type + " sensor reading",
                            RateClass.TELEMETRY, true);
                }
                fieldIfPresent(path + "/ReadingType", ref, ValueType.STRING, null,
                        "Sensor reading type", RateClass.SLOW, false, "ReadingType");
                fieldIfPresent(path + "/Name", ref, ValueType.STRING, null,
                        "Name as published", RateClass.SLOW, false, "Name");
                fieldIfPresent(path + "/PhysicalContext", ref, ValueType.STRING, null,
                        "Physical context", RateClass.SLOW, false, "PhysicalContext");
                statusTags(path, ref);
            }
            if (uncurated > 0) {
                folders.add(new BrowseTree.Folder(base + "/Sensors",
                        uncurated + " sensor(s) discovered that no curated excerpt references "
                                + "and no environmental type claims. Electrical readings arrive "
                                + "through the circuit and outlet excerpts; the rest is reachable "
                                + "via Raw/ rather than attributed by guessing.",
                        true));
            }
            leakDetectors(base, unit);
            Segments chassisSegments = new Segments();
            int chassisIndex = 0;
            for (DiscoveredChassis chassis : unit.chassis()) {
                chassisIndex++;
                ResourceRef ref = chassis.chassis();
                if (!present(ref, "PhysicalSecurity", "IntrusionSensor")) {
                    continue;
                }
                String path = base + "/Chassis/" + chassisSegments.allocate(
                        CduModelBuilder.segment("Chassis", ref.id(), chassisIndex));
                fieldIfPresent(path + "/IntrusionSensor", ref, ValueType.STRING, null,
                        "Door / physical security state, as published",
                        RateClass.TELEMETRY, false, "PhysicalSecurity", "IntrusionSensor");
                statusTags(path, ref);
            }
        }

        private void leakDetectors(String base, DiscoveredUnit unit) {
            Map<String, ResourceRef> detectors = new LinkedHashMap<>();
            for (DiscoveredChassis chassis : unit.chassis()) {
                chassis.leakDetectors().forEach(d -> detectors.putIfAbsent(d.uri(), d));
            }
            if (detectors.isEmpty()) {
                return;
            }
            registerCollection(List.copyOf(detectors.values()));
            Segments segments = new Segments();
            int index = 0;
            for (ResourceRef ref : detectors.values()) {
                index++;
                String path = base + "/LeakDetection/" + segments.allocate(
                        CduModelBuilder.segment("Detector", ref.id(), index));
                fieldIfPresent(path + "/DetectorState", ref, ValueType.STRING, null,
                        "Detector state as published", RateClass.TELEMETRY, false, "DetectorState");
                if (present(ref, "DetectorState")) {
                    tag(path + "/LeakDetected", ValueType.BOOLEAN, null, ref.uri(),
                            Extraction.leakDetected(),
                            "True when DetectorState is Warning or Critical; bad when the "
                                    + "detector is Absent or Unavailable",
                            RateClass.TELEMETRY, true);
                }
                fieldIfPresent(path + "/DetectorType", ref, ValueType.STRING, null,
                        "Detector type", RateClass.SLOW, false, "LeakDetectorType");
                statusTags(path, ref);
            }
        }

        // ---- tag helpers ------------------------------------------------------

        private void statusTags(String base, ResourceRef ref) {
            fieldIfPresent(base + "/Status/Health", ref, ValueType.STRING, null,
                    "Health", RateClass.TELEMETRY, false, "Status", "Health");
            fieldIfPresent(base + "/Status/State", ref, ValueType.STRING, null,
                    "State", RateClass.TELEMETRY, false, "Status", "State");
            fieldIfPresent(base + "/Status/HealthRollup", ref, ValueType.STRING, null,
                    "Health rollup", RateClass.TELEMETRY, false, "Status", "HealthRollup");
        }

        private void excerptIfPresent(String base, ResourceRef ref, ExcerptDef def) {
            excerptTag(base + "/" + def.tag(), ref, def.units(), def.description(), def.property());
        }

        /**
         * One excerpt, in whichever shape the service published it (class
         * javadoc). Absent is no tag; present-but-null is a tag that reports
         * no value; a DataSourceUri with no Reading makes the Sensor the
         * source, at the URI as published.
         */
        private void excerptTag(String path, ResourceRef ref, String units, String description,
                                String... propertyPath) {
            JsonNode node = ref.snapshot();
            for (String segment : propertyPath) {
                if (node == null || !node.isObject() || !node.has(segment)) {
                    return;
                }
                node = node.get(segment);
            }
            if (node.isObject() && !node.has("Reading")
                    && propertyPath.length == 1 && propertyPath[0].equals("CurrentAmps")
                    && contextKeyedCurrent(path, ref, units, description, node)) {
                return;
            }
            if (node.isObject() && !node.has("Reading")) {
                String sensorUri = RedfishJson.text(node, "DataSourceUri");
                if (sensorUri != null && plausibleServicePath(sensorUri)) {
                    sensorSources.add(sensorUri);
                    tag(path, ValueType.DOUBLE, units, sensorUri, Extraction.field("Reading"),
                            description + " (via its Sensor resource; the excerpt published "
                                    + "no inline Reading)",
                            RateClass.TELEMETRY, true);
                    return;
                }
            }
            tag(path, ValueType.DOUBLE, units, ref.uri(), Extraction.excerpt(propertyPath),
                    description, RateClass.TELEMETRY, true);
        }

        /**
         * The one documented non-standard excerpt shape: a line circuit's
         * {@code CurrentAmps} as an object keyed by electrical-context name,
         * each value holding {@code Reading} (docs/SCHEMA-NOTES-POWER.md,
         * Vertiv). Read as {@code Current/<context>} tags, one per published
         * key, with no flat {@code Current} beside them — a flat tag would
         * report Bad forever, and picking a key to promote would be choosing
         * which conductor the operator meant. Narrow on purpose: only
         * {@code CurrentAmps}, only when at least one key really holds a
         * Reading, keys capped and sanitized like phase keys, anything else
         * in the object named in a warning rather than silently dropped. A
         * stack that does this to voltage too will show a Bad flat tag and a
         * field report, which is the evidence that would widen this.
         *
         * @return true when context tags were built and the flat tag must not be
         */
        private boolean contextKeyedCurrent(String path, ResourceRef ref, String units,
                                            String description, JsonNode node) {
            if (RedfishJson.text(node, "DataSourceUri") != null) {
                return false; // a sensor excerpt missing its Reading, not this shape
            }
            List<String> keys = new ArrayList<>();
            int ignored = 0;
            Iterator<String> names = node.fieldNames();
            while (names.hasNext()) {
                String key = names.next();
                JsonNode value = node.get(key);
                if (key.equals("Oem") || key.contains("@")) {
                    continue;
                }
                if (value != null && value.isObject() && value.has("Reading")) {
                    keys.add(key);
                } else {
                    ignored++;
                }
            }
            if (keys.isEmpty()) {
                return false;
            }
            if (ignored > 0 || keys.size() > MAX_PHASE_KEYS) {
                modelWarnings.add(ref.uri() + " CurrentAmps is context-keyed with "
                        + keys.size() + " Reading key(s) and " + ignored + " other "
                        + "entr" + (ignored == 1 ? "y" : "ies")
                        + "; at most " + MAX_PHASE_KEYS + " context tags are built and "
                        + "the rest is reachable via Raw/");
            }
            Segments segments = new Segments();
            for (String key : keys.subList(0, Math.min(keys.size(), MAX_PHASE_KEYS))) {
                String segment = segments.allocate(CduModelBuilder.sanitize(key));
                if (segment.isEmpty()) {
                    continue;
                }
                tag(path + "/" + segment, ValueType.DOUBLE, units, ref.uri(),
                        Extraction.excerpt("CurrentAmps", key),
                        description + " (" + key + ", from a context-keyed CurrentAmps "
                                + "as published; the same current as any Phases/ key, "
                                + "not additional)",
                        RateClass.TELEMETRY, true);
            }
            return true;
        }

        /**
         * A published DataSourceUri is device text, and it is about to become
         * a poll source. The client's normalizePath is the authority and
         * refuses traversal at request time; this keeps a hostile or broken
         * URI from becoming a tag source at all, so the excerpt falls back to
         * inline and reports no value instead of a backoff loop.
         */
        private static boolean plausibleServicePath(String uri) {
            // The same bar RawPath and the client's normalizePath set, checked
            // here so a hostile excerpt cannot become a tag source that throws
            // at subscription time and takes the whole poll plan with it:
            // dot segments, encoded separators (%5c included), spaces and
            // controls, and anything java.net.URI will not even parse.
            if (!uri.startsWith("/") || uri.startsWith("//") || uri.contains("?")
                    || uri.contains("#") || uri.contains("\\") || uri.length() > 2048) {
                return false;
            }
            for (int i = 0; i < uri.length(); i++) {
                char c = uri.charAt(i);
                if (c < 0x20 || c == 0x7F || c == ' ') {
                    return false;
                }
            }
            for (String segment : uri.split("/")) {
                String decoded = segment.replaceAll("(?i)%2e", ".")
                        .replaceAll("(?i)%2f", "/").replaceAll("(?i)%5c", "\\\\");
                if (decoded.equals("..") || decoded.equals(".")
                        || decoded.contains("/") || decoded.contains("\\")) {
                    return false;
                }
            }
            try {
                java.net.URI.create(uri);
                return true;
            } catch (IllegalArgumentException e) {
                return false;
            }
        }

        private void fieldIfPresent(String path, ResourceRef ref, ValueType type, String units,
                                    String description, RateClass rate, boolean stateSensitive,
                                    String... propertyPath) {
            if (present(ref, propertyPath)) {
                tag(path, type, units, ref.uri(), Extraction.field(propertyPath),
                        description, rate, stateSensitive);
            }
        }

        private void tag(String path, ValueType type, String units, String sourceUri,
                         Extraction extraction, String description, RateClass rate,
                         boolean stateSensitive) {
            // Read-only, always: switching is deferred and refuses by name
            // (PowerWrites), so no config makes a power tag writable.
            tags.add(new TagNode(path, type, units, false, sourceUri, extraction,
                    description, rate, stateSensitive));
        }

        private static boolean present(ResourceRef ref, String... propertyPath) {
            JsonNode node = ref.snapshot();
            for (int i = 0; i < propertyPath.length; i++) {
                if (node == null || !node.isObject() || !node.has(propertyPath[i])) {
                    return false;
                }
                node = node.get(propertyPath[i]);
            }
            return true;
        }

        private void registerCollection(List<ResourceRef> members) {
            registerCollectionUris(members.stream().map(ResourceRef::uri).toList());
        }

        /** As cooling: members sharing a parent URI, engine verifies $expand. */
        private void registerCollectionUris(List<String> uris) {
            Map<String, List<String>> byParent = new LinkedHashMap<>();
            for (String uri : uris) {
                int slash = uri.lastIndexOf('/');
                if (slash > 0) {
                    byParent.computeIfAbsent(uri.substring(0, slash),
                            k -> new ArrayList<>()).add(uri);
                }
            }
            byParent.forEach((parent, members) -> {
                if (members.size() >= 2) {
                    // A sensor set and an environmental set share one parent;
                    // union, never overwrite a registration.
                    List<String> merged = new ArrayList<>(
                            collections.getOrDefault(parent, List.of()));
                    members.stream().filter(m -> !merged.contains(m)).forEach(merged::add);
                    collections.put(parent, merged);
                }
            });
        }
    }
}
