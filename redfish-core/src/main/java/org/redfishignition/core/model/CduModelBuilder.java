package org.redfishignition.core.model;

import com.fasterxml.jackson.databind.JsonNode;
import org.redfishignition.core.discovery.DiscoveredService;
import org.redfishignition.core.discovery.DiscoveredService.DiscoveredChassis;
import org.redfishignition.core.discovery.DiscoveredService.DiscoveredUnit;
import org.redfishignition.core.discovery.ResourceRef;
import org.redfishignition.core.model.TagNode.RateClass;
import org.redfishignition.core.transport.RedfishJson;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Builds the curated browse tree from a discovery snapshot (DESIGN
 * section 4). Property names are the verified schema names in
 * {@code docs/SCHEMA-NOTES.md}, never guesses; a property the service did
 * not publish at discovery does not become a tag, and no reading is ever
 * derived or fabricated (D-05) — {@code LeakDetected} is the one stated
 * exception, with the raw detector state beside it. If a device does not
 * publish a delta excerpt there is no delta tag: a computed tag owned by
 * the engineer is honest, a driver-invented "reading" is not.
 *
 * <p>Paths are contracts (D-07). The unit segment is always present, a sole
 * connector keeps the clean {@code Primary}/{@code Secondary} name, and
 * segments derive from the published {@code Id} (sanitized), falling back to
 * a discovery index only when there is no usable Id. Collisions after
 * sanitizing get a deterministic {@code _2}, {@code _3} suffix in discovery
 * order, compared case-insensitively because tag databases tend to be.
 */
public final class CduModelBuilder {

    private record ExcerptDef(String tag, String property, String units, String description) {
    }

    private record ControlDef(String tag, String property, String units) {
    }

    private static final List<ExcerptDef> CONNECTOR_EXCERPTS = List.of(
            new ExcerptDef("Flow", "FlowLitersPerMinute", "L/min", "Coolant flow"),
            new ExcerptDef("SupplyTemperature", "SupplyTemperatureCelsius", "°C",
                    "Supply temperature"),
            new ExcerptDef("ReturnTemperature", "ReturnTemperatureCelsius", "°C",
                    "Return temperature"),
            new ExcerptDef("DeltaTemperature", "DeltaTemperatureCelsius", "K",
                    "Delta temperature, as published (never recomputed)"),
            new ExcerptDef("SupplyPressure", "SupplyPressurekPa", "kPa", "Supply pressure"),
            new ExcerptDef("ReturnPressure", "ReturnPressurekPa", "kPa", "Return pressure"),
            new ExcerptDef("DeltaPressure", "DeltaPressurekPa", "kPa",
                    "Delta pressure, as published (never recomputed)"),
            new ExcerptDef("HeatRemoved", "HeatRemovedkW", "kW",
                    "Heat removed, as published (never recomputed)"),
            new ExcerptDef("ValvePosition", "ValvePositionPercent", "%", "Valve position"),
            new ExcerptDef("DewPointProximity", "DewPointProximityCelsius", "K",
                    "Proximity to dew point"),
            new ExcerptDef("Conductivity", "ConductivityMSPerCm", "mS/cm", "Coolant conductivity"),
            new ExcerptDef("Turbidity", "TurbidityNTU", "NTU", "Coolant turbidity"),
            new ExcerptDef("PH", "pH", null, "Coolant pH"));

    /** The five 2024.4 secondary-loop controls. The whole write allowlist (D-06). */
    private static final List<ControlDef> CONTROLS = List.of(
            new ControlDef("Flow", "FlowControlLitersPerMinute", "L/min"),
            new ControlDef("SupplyTemperature", "SupplyTemperatureControlCelsius", "°C"),
            new ControlDef("ReturnTemperature", "ReturnTemperatureControlCelsius", "°C"),
            new ControlDef("DeltaPressure", "DeltaPressureControlkPa", "kPa"),
            new ControlDef("DeltaTemperature", "DeltaTemperatureControlCelsius", "K"));

    private static final List<ExcerptDef> ENVIRONMENT_EXCERPTS = List.of(
            new ExcerptDef("Temperature", "TemperatureCelsius", "°C", "Temperature"),
            new ExcerptDef("AmbientTemperature", "AmbientTemperatureCelsius", "°C",
                    "Ambient temperature"),
            new ExcerptDef("Humidity", "HumidityPercent", "%", "Relative humidity"),
            new ExcerptDef("DewPoint", "DewPointCelsius", "°C",
                    "Dew point, as published (never computed)"),
            new ExcerptDef("DewPointProximity", "DewPointProximityCelsius", "K",
                    "Proximity to dew point"),
            new ExcerptDef("Power", "PowerWatts", "W",
                    "Electrical power draw (controller and pumps, not heat removed)"),
            new ExcerptDef("Energy", "EnergykWh", "kWh", "Cumulative energy"));

    static final Set<String> KNOWN_CONTROL_MODES =
            Set.of("Automatic", "Override", "Manual", "Disabled");

    private CduModelBuilder() {
    }

    public static BrowseTree build(DiscoveredService service, ModelConfig config) {
        return new Builder(service, config).build();
    }

    // ---- path segments ------------------------------------------------------

    /** Keep letters, digits and underscores; everything else becomes one underscore. */
    static String sanitize(String id) {
        if (id == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        boolean lastUnderscore = true; // trims leading underscores too
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                sb.append(c);
                lastUnderscore = false;
            } else if (!lastUnderscore) {
                sb.append('_');
                lastUnderscore = true;
            }
        }
        String value = sb.toString();
        // An Id is device text: a kilobyte of it is not a tag segment.
        // Truncation can collide, which Segments already suffixes apart.
        if (value.length() > 64) {
            value = value.substring(0, 64);
        }
        return value.endsWith("_") ? value.substring(0, value.length() - 1) : value;
    }

    /**
     * Segment from an Id: {@code 1} under pumps is {@code Pump_1} (a bare
     * number is a poor tag name), {@code DripTray} stays {@code DripTray},
     * no usable Id falls back to the discovery index.
     */
    static String segment(String prefix, String id, int indexOneBased) {
        String sanitized = sanitize(id);
        if (sanitized.isEmpty()) {
            return prefix + "_" + indexOneBased;
        }
        return Character.isDigit(sanitized.charAt(0)) ? prefix + "_" + sanitized : sanitized;
    }

    /** Case-insensitive uniqueness within one parent folder, deterministic suffixes. */
    static final class Segments {
        private final Set<String> used = new LinkedHashSet<>();

        String allocate(String desired) {
            String candidate = desired;
            int n = 2;
            while (!used.add(candidate.toLowerCase())) {
                candidate = desired + "_" + n++;
            }
            return candidate;
        }
    }

    // ---- builder --------------------------------------------------------------

    private static final class Builder {
        private final DiscoveredService service;
        private final ModelConfig config;
        private final List<TagNode> tags = new ArrayList<>();
        private final List<BrowseTree.Folder> folders = new ArrayList<>();
        private final Map<String, BrowseTree.SetpointTarget> setpoints = new LinkedHashMap<>();
        private final Map<String, List<String>> collections = new LinkedHashMap<>();

        Builder(DiscoveredService service, ModelConfig config) {
            this.service = service;
            this.config = config;
        }

        BrowseTree build() {
            deviceDiagnostics();
            Segments unitSegments = new Segments();
            // A unit whose Id sanitizes to Raw would have every tag parsed as
            // a raw path, and Diagnostics is the driver's own tree.
            unitSegments.allocate("Raw");
            unitSegments.allocate("Diagnostics");
            int index = 0;
            for (DiscoveredUnit unit : service.units()) {
                index++;
                String prefix = switch (unit.kind()) {
                    case CDU -> "CDU";
                    case HEAT_EXCHANGER -> "HeatExchanger";
                    case IMMERSION_UNIT -> "ImmersionUnit";
                    case RPU -> "RPU";
                };
                String base = unitSegments.allocate(segment(prefix, unit.unit().id(), index));
                buildUnit(base, unit);
            }
            return new BrowseTree(config, service, tags, folders, setpoints, collections);
        }

        private void deviceDiagnostics() {
            ResourceRef root = service.serviceRoot();
            fieldIfPresent("Diagnostics/RedfishVersion", root, ValueType.STRING, null,
                    "Redfish version as published", RateClass.SLOW, false, "RedfishVersion");
            tag("Diagnostics/DiscoveryOutcome", ValueType.STRING, null, false, root.uri(),
                    Extraction.staticText(service.outcome().name()),
                    service.outcomeDetail(), RateClass.SLOW, false);
            tag("Diagnostics/ServiceRootUri", ValueType.STRING, null, false, root.uri(),
                    Extraction.staticText(root.uri()), "Service root URI", RateClass.SLOW, false);
        }

        private void buildUnit(String base, DiscoveredUnit unit) {
            ResourceRef ref = unit.unit();
            statusTags(base, ref);
            String info = base + "/Info";
            fieldIfPresent(info + "/EquipmentType", ref, ValueType.STRING, null,
                    "Equipment type", RateClass.SLOW, false, "EquipmentType");
            fieldIfPresent(info + "/Manufacturer", ref, ValueType.STRING, null,
                    "Manufacturer", RateClass.SLOW, false, "Manufacturer");
            fieldIfPresent(info + "/Model", ref, ValueType.STRING, null,
                    "Model", RateClass.SLOW, false, "Model");
            fieldIfPresent(info + "/SerialNumber", ref, ValueType.STRING, null,
                    "Serial number", RateClass.SLOW, false, "SerialNumber");
            fieldIfPresent(info + "/PartNumber", ref, ValueType.STRING, null,
                    "Part number", RateClass.SLOW, false, "PartNumber");
            fieldIfPresent(info + "/FirmwareVersion", ref, ValueType.STRING, null,
                    "Firmware version", RateClass.SLOW, false, "FirmwareVersion");
            fieldIfPresent(info + "/CoolingCapacityWatts", ref, ValueType.LONG, "W",
                    "Rated cooling capacity", RateClass.SLOW, false, "CoolingCapacityWatts");
            fieldIfPresent(info + "/RatedThermalLossToAirWatts", ref, ValueType.LONG, "W",
                    "Rated thermal loss to air", RateClass.SLOW, false,
                    "RatedThermalLossToAirWatts");
            coolantTags(info, ref);

            tag(base + "/Diagnostics/ResourceUri", ValueType.STRING, null, false, ref.uri(),
                    Extraction.staticText(ref.uri()), "CoolingUnit URI", RateClass.SLOW, false);
            fieldIfPresent(base + "/Diagnostics/SchemaType", ref, ValueType.STRING, null,
                    "Published @odata.type", RateClass.SLOW, false, "@odata.type");

            connectors(base, "Primary", unit.primaryConnectors(), false);
            connectors(base, "Secondary", unit.secondaryConnectors(), true);
            pumps(base, unit.pumps());
            filters(base, unit.filters());
            reservoirs(base, unit.reservoirs());
            leakDetection(base, unit);
            unit.environmentMetrics().ifPresent(env -> environment(base + "/Environment", env));
            sensorsPlaceholder(base, unit);
        }

        private void coolantTags(String info, ResourceRef ref) {
            fieldIfPresent(info + "/CoolantType", ref, ValueType.STRING, null,
                    "Coolant type", RateClass.SLOW, false, "Coolant", "CoolantType");
            fieldIfPresent(info + "/CoolantAdditiveName", ref, ValueType.STRING, null,
                    "Coolant additive", RateClass.SLOW, false, "Coolant", "AdditiveName");
            fieldIfPresent(info + "/CoolantAdditivePercent", ref, ValueType.DOUBLE, "%",
                    "Coolant additive concentration", RateClass.SLOW, false,
                    "Coolant", "AdditivePercent");
        }

        private void connectors(String base, String loop, List<ResourceRef> connectors,
                                boolean secondary) {
            registerCollection(connectors);
            Segments segments = new Segments();
            int index = 0;
            for (ResourceRef ref : connectors) {
                index++;
                String name;
                if (connectors.size() == 1) {
                    name = loop; // D-07: sole connector keeps the clean name
                } else {
                    String sanitized = sanitize(ref.id());
                    name = segments.allocate(loop + "_"
                            + (sanitized.isEmpty() ? String.valueOf(index) : sanitized));
                }
                String path = base + "/" + name;
                for (ExcerptDef def : CONNECTOR_EXCERPTS) {
                    excerptIfPresent(path, ref, def);
                }
                statusTags(path, ref);
                fieldIfPresent(path + "/Info/ConnectorType", ref, ValueType.STRING, null,
                        "Coolant connector type", RateClass.SLOW, false, "CoolantConnectorType");
                fieldIfPresent(path + "/Info/RatedFlow", ref, ValueType.DOUBLE, "L/min",
                        "Rated flow", RateClass.SLOW, false, "RatedFlowLitersPerMinute");
                fieldIfPresent(path + "/Info/RatedPressure", ref, ValueType.DOUBLE, "kPa",
                        "Rated pressure", RateClass.SLOW, false, "RatedPressurekPa");
                fieldIfPresent(path + "/Info/RatedFlowPressure", ref, ValueType.DOUBLE, "kPa",
                        "Rated flow pressure", RateClass.SLOW, false, "RatedFlowPressurekPa");
                if (secondary) {
                    controls(path, ref);
                }
            }
        }

        private void controls(String connectorPath, ResourceRef ref) {
            for (ControlDef def : CONTROLS) {
                JsonNode excerpt = ref.snapshot() == null ? null : ref.snapshot().get(def.property());
                if (excerpt == null) {
                    continue; // not published: no tag, no target, no invention
                }
                String base = connectorPath + "/Setpoints/" + def.tag();
                String mode = excerpt.isObject() ? RedfishJson.text(excerpt, "ControlMode") : null;
                boolean writable = config.writesEnabled() && excerpt.isObject()
                        && !"Disabled".equals(mode)
                        && (mode == null || KNOWN_CONTROL_MODES.contains(mode));
                tag(base, ValueType.DOUBLE, def.units(), writable, ref.uri(),
                        Extraction.field(def.property(), "SetPoint"),
                        def.tag() + " setpoint (secondary loop control excerpt)",
                        RateClass.TELEMETRY, true);
                setpoints.put(base,
                        new BrowseTree.SetpointTarget(base, ref.uri(), def.property(), def.units()));
                // Mode and range beside the setpoint: a CDU regulating on
                // delta-P will not also hold a flow setpoint, and the operator
                // must be able to see that without opening Raw/.
                fieldIfPresent(base + "Mode", ref, ValueType.STRING, null,
                        def.tag() + " control mode", RateClass.TELEMETRY, false,
                        def.property(), "ControlMode");
                fieldIfPresent(base + "Min", ref, ValueType.DOUBLE, def.units(),
                        def.tag() + " allowable minimum", RateClass.SLOW, false,
                        def.property(), "AllowableMin");
                fieldIfPresent(base + "Max", ref, ValueType.DOUBLE, def.units(),
                        def.tag() + " allowable maximum", RateClass.SLOW, false,
                        def.property(), "AllowableMax");
            }
        }

        private void pumps(String base, List<ResourceRef> pumps) {
            registerCollection(pumps);
            Segments segments = new Segments();
            int index = 0;
            for (ResourceRef ref : pumps) {
                index++;
                String path = base + "/Pumps/"
                        + segments.allocate(segment("Pump", ref.id(), index));
                excerptIfPresent(path, ref, new ExcerptDef("SpeedPercent", "PumpSpeedPercent",
                        "%", "Pump speed (a standby spare honestly reads 0)"));
                fieldIfPresent(path + "/SpeedRPM", ref, ValueType.DOUBLE, "rev/min",
                        "Pump speed", RateClass.TELEMETRY, true, "PumpSpeedPercent", "SpeedRPM");
                excerptIfPresent(path, ref, new ExcerptDef("InletPressure", "InletPressurekPa",
                        "kPa", "Pump inlet pressure"));
                fieldIfPresent(path + "/ServiceHours", ref, ValueType.DOUBLE, "h",
                        "Service hours", RateClass.SLOW, false, "ServiceHours");
                fieldIfPresent(path + "/PumpType", ref, ValueType.STRING, null,
                        "Pump type", RateClass.SLOW, false, "PumpType");
                fieldIfPresent(path + "/FirmwareVersion", ref, ValueType.STRING, null,
                        "Firmware version", RateClass.SLOW, false, "FirmwareVersion");
                statusTags(path, ref);
            }
        }

        private void filters(String base, List<ResourceRef> filters) {
            registerCollection(filters);
            Segments segments = new Segments();
            int index = 0;
            for (ResourceRef ref : filters) {
                index++;
                String path = base + "/Filters/"
                        + segments.allocate(segment("Filter", ref.id(), index));
                // Note "Liquid" in the schema name, unlike the connector's
                // DeltaPressurekPa (docs/SCHEMA-NOTES.md).
                excerptIfPresent(path, ref, new ExcerptDef("DeltaPressure",
                        "DeltaLiquidPressurekPa", "kPa", "Filter differential pressure"));
                fieldIfPresent(path + "/ServiceHours", ref, ValueType.DOUBLE, "h",
                        "Service hours", RateClass.SLOW, false, "ServiceHours");
                fieldIfPresent(path + "/RatedServiceHours", ref, ValueType.DOUBLE, "h",
                        "Rated service hours", RateClass.SLOW, false, "RatedServiceHours");
                fieldIfPresent(path + "/ServicedDate", ref, ValueType.STRING, null,
                        "Last serviced", RateClass.SLOW, false, "ServicedDate");
                statusTags(path, ref);
            }
        }

        private void reservoirs(String base, List<ResourceRef> reservoirs) {
            registerCollection(reservoirs);
            Segments segments = new Segments();
            int index = 0;
            for (ResourceRef ref : reservoirs) {
                index++;
                String path = base + "/Reservoirs/"
                        + segments.allocate(segment("Reservoir", ref.id(), index));
                excerptIfPresent(path, ref, new ExcerptDef("LevelPercent", "FluidLevelPercent",
                        "%", "Fluid level"));
                excerptIfPresent(path, ref, new ExcerptDef("InternalPressure",
                        "InternalPressurekPa", "kPa", "Internal pressure"));
                fieldIfPresent(path + "/LevelStatus", ref, ValueType.STRING, null,
                        "Fluid level status", RateClass.TELEMETRY, false, "FluidLevelStatus");
                fieldIfPresent(path + "/CapacityLiters", ref, ValueType.DOUBLE, "L",
                        "Capacity", RateClass.SLOW, false, "CapacityLiters");
                fieldIfPresent(path + "/ReservoirType", ref, ValueType.STRING, null,
                        "Reservoir type", RateClass.SLOW, false, "ReservoirType");
                statusTags(path, ref);
            }
        }

        private void leakDetection(String base, DiscoveredUnit unit) {
            String path = base + "/LeakDetection";
            unit.leakDetection().ifPresent(ref -> statusTags(path, ref));
            registerCollection(unit.leakDetectors());
            Segments segments = new Segments();
            segments.allocate("Status"); // the leak-detection status folder lives here
            int index = 0;
            for (ResourceRef ref : unit.leakDetectors()) {
                index++;
                String detector = path + "/"
                        + segments.allocate(segment("Detector", ref.id(), index));
                // Raw state stays readable even when blind; the boolean goes
                // bad instead of reading "dry" (DESIGN section 4.4).
                fieldIfPresent(detector + "/DetectorState", ref, ValueType.STRING, null,
                        "Detector state as published", RateClass.TELEMETRY, false, "DetectorState");
                if (present(ref, "DetectorState")) {
                    tag(detector + "/LeakDetected", ValueType.BOOLEAN, null, false, ref.uri(),
                            Extraction.leakDetected(),
                            "True when DetectorState is Warning or Critical; bad when the "
                                    + "detector is Absent or Unavailable",
                            RateClass.TELEMETRY, true);
                }
                fieldIfPresent(detector + "/DetectorType", ref, ValueType.STRING, null,
                        "Detector type", RateClass.SLOW, false, "LeakDetectorType");
                fieldIfPresent(detector + "/Enabled", ref, ValueType.BOOLEAN, null,
                        "Detector enabled", RateClass.TELEMETRY, false, "Enabled");
                fieldIfPresent(detector + "/PhysicalContext", ref, ValueType.STRING, null,
                        "Physical context", RateClass.SLOW, false, "PhysicalContext");
                statusTags(detector, ref);
            }
        }

        private void environment(String path, ResourceRef ref) {
            for (ExcerptDef def : ENVIRONMENT_EXCERPTS) {
                excerptIfPresent(path, ref, def);
            }
            statusTags(path, ref);
        }

        private void sensorsPlaceholder(String base, DiscoveredUnit unit) {
            int count = 0;
            for (String chassisUri : unit.chassisUris()) {
                count += service.chassisByUri(chassisUri)
                        .map(DiscoveredChassis::sensors).map(List::size).orElse(0);
            }
            if (count > 0) {
                folders.add(new BrowseTree.Folder(base + "/Sensors",
                        count + " chassis sensor(s) discovered. Their readings already arrive "
                                + "through the curated excerpts; thresholds and sensor detail are "
                                + "reachable via Raw/ until a use case promotes them.",
                        true));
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
            if (present(ref, def.property())) {
                tag(base + "/" + def.tag(), ValueType.DOUBLE, def.units(), false, ref.uri(),
                        Extraction.excerpt(def.property()), def.description(),
                        RateClass.TELEMETRY, true);
            }
        }

        private void fieldIfPresent(String path, ResourceRef ref, ValueType type, String units,
                                    String description, RateClass rate, boolean stateSensitive,
                                    String... propertyPath) {
            if (present(ref, propertyPath)) {
                tag(path, type, units, false, ref.uri(), Extraction.field(propertyPath),
                        description, rate, stateSensitive);
            }
        }

        private void tag(String path, ValueType type, String units, boolean writable,
                         String sourceUri, Extraction extraction, String description,
                         RateClass rate, boolean stateSensitive) {
            tags.add(new TagNode(path, type, units, writable, sourceUri, extraction,
                    description, rate, stateSensitive));
        }

        /**
         * Present at discovery, present-but-null included. Parents must be
         * objects: a null {@code Status} publishes no {@code Status/Health}.
         */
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

        /**
         * Members sharing a parent URI are a collection the poll compiler may
         * expand. Discovery followed links, so the parent of a member URI is
         * the collection it came from in every layout seen so far; if a vendor
         * ever breaks that, the compiler's all-members rule plus the engine's
         * verified-{@code $expand} fallback still land on per-resource GETs.
         */
        private void registerCollection(List<ResourceRef> members) {
            Map<String, List<String>> byParent = new LinkedHashMap<>();
            for (ResourceRef member : members) {
                int slash = member.uri().lastIndexOf('/');
                if (slash > 0) {
                    byParent.computeIfAbsent(member.uri().substring(0, slash),
                            k -> new ArrayList<>()).add(member.uri());
                }
            }
            byParent.forEach((parent, uris) -> {
                if (uris.size() >= 2) {
                    collections.put(parent, uris);
                }
            });
        }
    }
}
