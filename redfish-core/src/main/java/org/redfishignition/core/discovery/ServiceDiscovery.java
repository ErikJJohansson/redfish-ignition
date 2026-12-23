package org.redfishignition.core.discovery;

import com.fasterxml.jackson.databind.JsonNode;
import org.redfishignition.core.discovery.DiscoveredService.DiscoveredChassis;
import org.redfishignition.core.discovery.DiscoveredService.DiscoveredUnit;
import org.redfishignition.core.discovery.DiscoveredService.EquipmentKind;
import org.redfishignition.core.discovery.DiscoveredService.Outcome;
import org.redfishignition.core.transport.RedfishClient;
import org.redfishignition.core.transport.RedfishException;
import org.redfishignition.core.transport.RedfishJson;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Link-following discovery (DESIGN section 3). Never hardcodes IDs or
 * collection names beyond the schema-defined link properties, honours
 * collection paging, probes both leak-detector layouts, and reports a
 * chassis-only service as a typed no-cooling-equipment outcome instead
 * of inventing a CDU.
 *
 * <p>Discovery uses plain per-resource GETs. {@code $expand} is a poll
 * optimization with an off switch; discovery is the reference path and
 * runs rarely. A snapshot with a timestamp: re-discovery is explicit,
 * never a silent background crawl.
 *
 * <p>One pass at a time per instance.
 */
public final class ServiceDiscovery {

    private static final Logger LOG = LoggerFactory.getLogger(ServiceDiscovery.class);
    static final int DEFAULT_MAX_RESOURCES = ResourceWalker.DEFAULT_MAX_RESOURCES;

    private static final Map<String, EquipmentKind> UNIT_COLLECTIONS = new LinkedHashMap<>();

    static {
        UNIT_COLLECTIONS.put("CDUs", EquipmentKind.CDU);
        UNIT_COLLECTIONS.put("HeatExchangers", EquipmentKind.HEAT_EXCHANGER);
        UNIT_COLLECTIONS.put("ImmersionUnits", EquipmentKind.IMMERSION_UNIT);
        UNIT_COLLECTIONS.put("RPUs", EquipmentKind.RPU);
    }

    private final RedfishClient client;
    private final int maxResources;

    // Per-pass state, reset in discover().
    private ResourceWalker walker;
    private Map<String, DiscoveredChassis> chassisByUri;

    private List<String> warnings() {
        return walker.warnings();
    }

    public ServiceDiscovery(RedfishClient client) {
        this(client, DEFAULT_MAX_RESOURCES);
    }

    ServiceDiscovery(RedfishClient client, int maxResources) {
        this.client = client;
        this.maxResources = maxResources;
    }

    public synchronized DiscoveredService discover() throws RedfishException {
        walker = new ResourceWalker(client, maxResources);
        chassisByUri = new LinkedHashMap<>();

        String rootUri = client.config().serviceRootPath();
        // Always a fresh root. The client caches it from auth, and a cached
        // root makes re-discovery blind to exactly the change it exists for:
        // a ThermalEquipment link that appeared after first discovery would
        // never be seen, however often an empty tree retried.
        client.invalidateServiceRoot();
        JsonNode root = client.serviceRoot();
        walker.seed(rootUri, root);
        ProtocolFeatures features = ProtocolFeatures.fromServiceRoot(root);
        String version = RedfishJson.text(root, "RedfishVersion");

        String chassisCollection = RedfishJson.link(root, "Chassis");
        if (chassisCollection != null) {
            for (ResourceRef ref : walker.fetchCollection(chassisCollection)) {
                discoverChassis(ref);
            }
        }
        List<ResourceRef> managers = new ArrayList<>();
        String managersCollection = RedfishJson.link(root, "Managers");
        if (managersCollection != null) {
            managers.addAll(walker.fetchCollection(managersCollection));
        }

        List<DiscoveredUnit> units = new ArrayList<>();
        List<ResourceRef> coolingLoops = new ArrayList<>();
        Outcome outcome;
        String detail;

        String thermalUri = RedfishJson.link(root, "ThermalEquipment");
        if (thermalUri == null) {
            outcome = Outcome.NO_COOLING_EQUIPMENT;
            detail = "service root publishes no ThermalEquipment link";
        } else {
            Optional<JsonNode> thermal = walker.fetch(thermalUri);
            if (thermal.isEmpty()) {
                outcome = Outcome.NO_COOLING_EQUIPMENT;
                detail = "ThermalEquipment link " + thermalUri + " did not answer";
            } else {
                for (Map.Entry<String, EquipmentKind> entry : UNIT_COLLECTIONS.entrySet()) {
                    String collection = RedfishJson.link(thermal.get(), entry.getKey());
                    if (collection == null) {
                        continue;
                    }
                    for (ResourceRef unit : walker.fetchCollection(collection)) {
                        units.add(discoverUnit(entry.getValue(), unit));
                    }
                }
                String loops = RedfishJson.link(thermal.get(), "CoolingLoops");
                if (loops != null) {
                    coolingLoops.addAll(walker.fetchCollection(loops));
                }
                if (units.isEmpty()) {
                    outcome = Outcome.NO_COOLING_EQUIPMENT;
                    detail = "ThermalEquipment published but contains no cooling units";
                } else {
                    outcome = Outcome.COOLING_EQUIPMENT;
                    detail = units.size() + " cooling unit(s)";
                }
            }
        }
        LOG.info("Discovery of {}: {} ({}), {} chassis, {} warning(s)",
                client.config().deviceKey(), outcome, detail, chassisByUri.size(), warnings().size());
        return new DiscoveredService(
                ResourceRef.of(rootUri, root), version, features, outcome, detail,
                List.copyOf(units), List.copyOf(coolingLoops),
                List.copyOf(chassisByUri.values()), List.copyOf(managers),
                List.copyOf(warnings()), client.clock().instant());
    }

    // ---- units and chassis ----------------------------------------------

    private DiscoveredUnit discoverUnit(EquipmentKind kind, ResourceRef unit) throws RedfishException {
        JsonNode node = unit.snapshot();
        Optional<ResourceRef> leakDetection = walker.linkedResource(node, "LeakDetection");

        List<String> chassisUris = new ArrayList<>();
        JsonNode links = node.get("Links");
        JsonNode chassisLinks = links == null ? null : links.get("Chassis");
        if (chassisLinks != null && chassisLinks.isArray()) {
            for (JsonNode link : chassisLinks) {
                String uri = walker.normalized(RedfishJson.odataId(link));
                if (uri == null) {
                    continue;
                }
                chassisUris.add(uri);
                if (!chassisByUri.containsKey(uri)) {
                    walker.fetch(uri).ifPresent(body -> {
                        try {
                            discoverChassis(ResourceRef.of(uri, body));
                        } catch (RedfishException e) {
                            walker.warn("chassis " + uri + ": " + e.getMessage());
                        }
                    });
                }
            }
        }

        return new DiscoveredUnit(kind, unit,
                walker.subcollection(node, "PrimaryCoolantConnectors"),
                walker.subcollection(node, "SecondaryCoolantConnectors"),
                walker.subcollection(node, "Pumps"),
                walker.subcollection(node, "Filters"),
                walker.subcollection(node, "Reservoirs"),
                leakDetection,
                leakDetectors(leakDetection, chassisUris),
                walker.linkedResource(node, "EnvironmentMetrics"),
                List.copyOf(chassisUris));
    }

    /**
     * Union of all three detector locations, deduplicated by URI
     * (DESIGN section 9): LeakDetection group excerpts, the current
     * Chassis collection (2024.4+), and the deprecated collection under
     * LeakDetection itself (pre-2024.4 firmware).
     */
    private List<ResourceRef> leakDetectors(Optional<ResourceRef> leakDetection,
                                            List<String> chassisUris) throws RedfishException {
        Map<String, ResourceRef> byUri = new LinkedHashMap<>();
        if (leakDetection.isPresent()) {
            JsonNode groups = leakDetection.get().snapshot().get("LeakDetectorGroups");
            if (groups != null && groups.isArray()) {
                for (JsonNode group : groups) {
                    JsonNode detectors = group.get("Detectors");
                    if (detectors == null || !detectors.isArray()) {
                        continue;
                    }
                    for (JsonNode detector : detectors) {
                        String uri = walker.normalized(RedfishJson.text(detector, "DataSourceUri"));
                        if (uri != null && !byUri.containsKey(uri)) {
                            walker.fetch(uri).ifPresent(body -> byUri.put(uri, ResourceRef.of(uri, body)));
                        }
                    }
                }
            }
        }
        for (String chassisUri : chassisUris) {
            DiscoveredChassis chassis = chassisByUri.get(chassisUri);
            if (chassis != null) {
                for (ResourceRef detector : chassis.leakDetectors()) {
                    byUri.putIfAbsent(detector.uri(), detector);
                }
            }
        }
        if (leakDetection.isPresent()) {
            String oldCollection = RedfishJson.link(leakDetection.get().snapshot(), "LeakDetectors");
            if (oldCollection != null) {
                for (ResourceRef detector : walker.fetchCollection(oldCollection)) {
                    byUri.putIfAbsent(detector.uri(), detector);
                }
            }
        }
        return List.copyOf(byUri.values());
    }

    private void discoverChassis(ResourceRef chassis) throws RedfishException {
        if (chassisByUri.containsKey(chassis.uri())) {
            return;
        }
        JsonNode node = chassis.snapshot();
        chassisByUri.put(chassis.uri(), new DiscoveredChassis(chassis,
                walker.subcollection(node, "Sensors"),
                walker.subcollection(node, "Controls"),
                walker.subcollection(node, "LeakDetectors"),
                walker.linkedResource(node, "EnvironmentMetrics")));
    }

}
