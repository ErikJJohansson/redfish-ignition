package org.redfishignition.core.discovery;

import com.fasterxml.jackson.databind.JsonNode;
import org.redfishignition.core.discovery.DiscoveredPower.DiscoveredChassis;
import org.redfishignition.core.discovery.DiscoveredPower.DiscoveredUnit;
import org.redfishignition.core.discovery.DiscoveredPower.Kind;
import org.redfishignition.core.discovery.DiscoveredPower.Outcome;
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
 * Link-following discovery for rack power (docs/POWER.md). ServiceRoot
 * {@code PowerEquipment} link, then {@code RackPDUs} and
 * {@code TransferSwitches} only; IDs, collection URIs and member layout are
 * whatever the service published, never assumed. Floor PDUs, switchgear,
 * power shelves and electrical buses are reported by name as unclaimed and
 * are not walked — walking a floor PDU's feeders to then discard them would
 * spend the controller's CPU on a claim this driver does not make.
 *
 * <p>One pass at a time per instance, plain per-resource GETs, resource cap
 * and warnings shared with cooling discovery via {@link ResourceWalker}.
 */
public final class PowerDiscovery {

    private static final Logger LOG = LoggerFactory.getLogger(PowerDiscovery.class);

    private static final Map<String, Kind> CLAIMED = new LinkedHashMap<>();
    private static final List<String> UNCLAIMED =
            List.of("FloorPDUs", "Switchgear", "PowerShelves", "ElectricalBuses");

    static {
        CLAIMED.put("RackPDUs", Kind.RACK_PDU);
        CLAIMED.put("TransferSwitches", Kind.TRANSFER_SWITCH);
    }

    private final RedfishClient client;
    private final int maxResources;
    private ResourceWalker walker;
    private final Map<String, DiscoveredChassis> chassisByUri = new LinkedHashMap<>();

    public PowerDiscovery(RedfishClient client) {
        this(client, ResourceWalker.DEFAULT_MAX_RESOURCES);
    }

    PowerDiscovery(RedfishClient client, int maxResources) {
        this.client = client;
        this.maxResources = maxResources;
    }

    public synchronized DiscoveredPower discover() throws RedfishException {
        walker = new ResourceWalker(client, maxResources);
        chassisByUri.clear();
        String rootUri = client.config().serviceRootPath();
        // Fresh root, for the same reason as cooling: a cached root makes
        // re-discovery blind to a PowerEquipment link that appeared later.
        client.invalidateServiceRoot();
        JsonNode root = client.serviceRoot();
        walker.seed(rootUri, root);
        ProtocolFeatures features = ProtocolFeatures.fromServiceRoot(root);
        String version = RedfishJson.text(root, "RedfishVersion");

        List<DiscoveredUnit> units = new ArrayList<>();
        List<String> unclaimed = new ArrayList<>();
        Outcome outcome;
        String detail;

        String powerUri = RedfishJson.link(root, "PowerEquipment");
        if (powerUri == null) {
            outcome = Outcome.NO_POWER_EQUIPMENT;
            detail = "service root publishes no PowerEquipment link";
        } else {
            Optional<JsonNode> power = walker.fetch(powerUri);
            if (power.isEmpty()) {
                outcome = Outcome.NO_POWER_EQUIPMENT;
                detail = "PowerEquipment link " + powerUri + " did not answer";
            } else {
                for (String name : UNCLAIMED) {
                    if (RedfishJson.link(power.get(), name) != null) {
                        unclaimed.add(name);
                    }
                }
                java.util.Set<String> seenUnits = new java.util.LinkedHashSet<>();
                for (Map.Entry<String, Kind> entry : CLAIMED.entrySet()) {
                    String collection = RedfishJson.link(power.get(), entry.getKey());
                    if (collection == null) {
                        continue;
                    }
                    for (ResourceRef unit : walker.fetchCollection(collection)) {
                        // The same unit in both collections is one unit, not a
                        // PDU tree and a transfer-switch tree metering the same
                        // rack twice. First collection wins, by name.
                        if (!seenUnits.add(unit.uri())) {
                            walker.warn(unit.uri() + " is also published in " + entry.getKey()
                                    + "; kept once, under its first collection");
                            continue;
                        }
                        units.add(discoverUnit(entry.getValue(), entry.getKey(), unit));
                    }
                }
                if (units.isEmpty()) {
                    outcome = Outcome.NO_POWER_EQUIPMENT;
                    detail = "PowerEquipment published but contains no rack PDUs or"
                            + " transfer switches"
                            + (unclaimed.isEmpty() ? ""
                                    : "; unclaimed collections present: " + unclaimed);
                } else {
                    outcome = Outcome.POWER_EQUIPMENT;
                    detail = units.size() + " power unit(s)"
                            + (unclaimed.isEmpty() ? "" : "; unclaimed: " + unclaimed);
                }
            }
        }
        LOG.info("Power discovery of {}: {} ({}), {} warning(s)",
                client.config().deviceKey(), outcome, detail, walker.warnings().size());
        return new DiscoveredPower(ResourceRef.of(rootUri, root), version, features,
                outcome, detail, List.copyOf(units), List.copyOf(unclaimed),
                List.copyOf(walker.warnings()), client.clock().instant());
    }

    private DiscoveredUnit discoverUnit(Kind kind, String collection, ResourceRef unit)
            throws RedfishException {
        JsonNode node = unit.snapshot();
        String equipmentType = RedfishJson.text(node, "EquipmentType");
        boolean typeAgrees = equipmentType == null
                || (kind == Kind.RACK_PDU && equipmentType.equals("RackPDU"))
                || (kind == Kind.TRANSFER_SWITCH
                        && (equipmentType.equals("AutomaticTransferSwitch")
                                || equipmentType.equals("ManualTransferSwitch")));
        if (!typeAgrees) {
            walker.warn(unit.uri() + " came from " + collection
                    + " but declares EquipmentType " + equipmentType
                    + "; the collection classification is kept");
        }
        List<DiscoveredChassis> chassis = new ArrayList<>();
        JsonNode links = node == null ? null : node.get("Links");
        JsonNode chassisLinks = links == null ? null : links.get("Chassis");
        if (chassisLinks != null && chassisLinks.isArray()) {
            for (JsonNode link : chassisLinks) {
                String uri = walker.normalized(RedfishJson.odataId(link));
                if (uri == null) {
                    continue;
                }
                DiscoveredChassis known = chassisByUri.get(uri);
                if (known == null) {
                    Optional<JsonNode> body = walker.fetch(uri);
                    if (body.isEmpty()) {
                        continue;
                    }
                    JsonNode chassisNode = body.get();
                    known = new DiscoveredChassis(ResourceRef.of(uri, chassisNode),
                            walker.subcollection(chassisNode, "Sensors"),
                            walker.subcollection(chassisNode, "LeakDetectors"));
                    chassisByUri.put(uri, known);
                }
                chassis.add(known);
            }
        }
        // One circuit, one category: a mains also listed as a branch would
        // be metered twice under two names and summed twice by whoever
        // totals the tree. First category wins, in electrical order.
        java.util.Set<String> seenCircuits = new java.util.LinkedHashSet<>();
        List<ResourceRef> mains = firstClaim(seenCircuits, walker.subcollection(node, "Mains"));
        List<ResourceRef> branches = firstClaim(seenCircuits, walker.subcollection(node, "Branches"));
        List<ResourceRef> subfeeds = firstClaim(seenCircuits, walker.subcollection(node, "Subfeeds"));
        List<ResourceRef> feeders = firstClaim(seenCircuits, walker.subcollection(node, "Feeders"));
        return new DiscoveredUnit(kind, unit, mains, branches, subfeeds, feeders,
                walker.subcollection(node, "Outlets"),
                walker.subcollection(node, "OutletGroups"),
                walker.linkedResource(node, "Metrics"),
                List.copyOf(chassis),
                // Deprecated in favour of Chassis/Sensors (PowerDistribution
                // v1_3_0), still published by older firmware; probed, deduped
                // by URI in the model.
                walker.subcollection(node, "Sensors"));
    }

    private List<ResourceRef> firstClaim(java.util.Set<String> seen, List<ResourceRef> members) {
        List<ResourceRef> kept = new ArrayList<>();
        for (ResourceRef member : members) {
            if (seen.add(member.uri())) {
                kept.add(member);
            } else {
                walker.warn(member.uri() + " is published in more than one circuit "
                        + "collection; kept once, under its first");
            }
        }
        return List.copyOf(kept);
    }
}
