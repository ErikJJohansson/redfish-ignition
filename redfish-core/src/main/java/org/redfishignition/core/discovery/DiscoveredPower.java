package org.redfishignition.core.discovery;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * One power discovery pass: rack PDUs and rack transfer switches, by links,
 * with no model opinions. A service publishing no such equipment is the
 * typed {@link Outcome#NO_POWER_EQUIPMENT}, never an invented PDU — and
 * collections this device type deliberately does not claim (floor PDUs,
 * switchgear, power shelves, electrical buses) are named in
 * {@link #unclaimedCollections()} so "found, not claimed" is distinguishable
 * from "not there". Their schemas are the same {@code PowerDistribution};
 * their firmware and their operators are not, and claiming them untested
 * would be the overclaim D-12 exists to prevent.
 */
public record DiscoveredPower(
        ResourceRef serviceRoot,
        String redfishVersion,
        ProtocolFeatures protocolFeatures,
        Outcome outcome,
        String outcomeDetail,
        List<DiscoveredUnit> units,
        List<String> unclaimedCollections,
        List<String> warnings,
        Instant discoveredAt) {

    public enum Outcome {
        POWER_EQUIPMENT,
        NO_POWER_EQUIPMENT
    }

    /** Which PowerEquipment collection a unit came from. The collection wins
     *  over a disagreeing {@code EquipmentType}, with a warning: the link the
     *  service published is the service's own classification. */
    public enum Kind {
        RACK_PDU, TRANSFER_SWITCH
    }

    /**
     * One {@code PowerDistribution} and everything it links to.
     * {@code chassis} holds only chassis the unit itself links (plus, in
     * {@code unitSensors}, the deprecated {@code Sensors} collection some
     * stacks still publish on the unit) — discovery does not crawl the root
     * Chassis collection of a service that may also manage servers.
     */
    public record DiscoveredUnit(
            Kind kind,
            ResourceRef unit,
            List<ResourceRef> mains,
            List<ResourceRef> branches,
            List<ResourceRef> subfeeds,
            List<ResourceRef> feeders,
            List<ResourceRef> outlets,
            List<ResourceRef> outletGroups,
            Optional<ResourceRef> metrics,
            List<DiscoveredChassis> chassis,
            List<ResourceRef> unitSensors) {
    }

    public record DiscoveredChassis(
            ResourceRef chassis,
            List<ResourceRef> sensors,
            List<ResourceRef> leakDetectors) {
    }

    public boolean hasPowerEquipment() {
        return outcome == Outcome.POWER_EQUIPMENT;
    }
}
