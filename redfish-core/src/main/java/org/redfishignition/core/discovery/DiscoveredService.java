package org.redfishignition.core.discovery;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * The result of one discovery pass: URIs, types and raw snapshots, with
 * no model opinions. The curated model layer decides what these mean;
 * discovery only reports what the service actually publishes.
 *
 * <p>A service with no {@code ThermalEquipment} is a typed outcome, not
 * an exception and not an invented CDU: {@link Outcome#NO_COOLING_EQUIPMENT}
 * with whatever chassis and managers were found, so the model layer can
 * say "this controller does not publish cooling equipment" in words.
 * Non-fatal fetch failures (a 404 subcollection, a vanished sensor) land
 * in {@link #warnings()} instead of failing the whole pass.
 */
public record DiscoveredService(
        ResourceRef serviceRoot,
        String redfishVersion,
        ProtocolFeatures protocolFeatures,
        Outcome outcome,
        String outcomeDetail,
        List<DiscoveredUnit> units,
        List<ResourceRef> coolingLoops,
        List<DiscoveredChassis> chassis,
        List<ResourceRef> managers,
        List<String> warnings,
        Instant discoveredAt) {

    public enum Outcome {
        COOLING_EQUIPMENT,
        NO_COOLING_EQUIPMENT
    }

    /** Which ThermalEquipment collection a unit came from. */
    public enum EquipmentKind {
        CDU, HEAT_EXCHANGER, IMMERSION_UNIT, RPU
    }

    /**
     * One CoolingUnit and everything it links to. {@code leakDetectors} is
     * the deduplicated union across all three published locations
     * (LeakDetection group excerpts, current Chassis collection, deprecated
     * LeakDetection collection) — DESIGN section 9. {@code chassisUris}
     * point into {@link DiscoveredService#chassis()}.
     */
    public record DiscoveredUnit(
            EquipmentKind kind,
            ResourceRef unit,
            List<ResourceRef> primaryConnectors,
            List<ResourceRef> secondaryConnectors,
            List<ResourceRef> pumps,
            List<ResourceRef> filters,
            List<ResourceRef> reservoirs,
            Optional<ResourceRef> leakDetection,
            List<ResourceRef> leakDetectors,
            Optional<ResourceRef> environmentMetrics,
            List<String> chassisUris) {
    }

    public record DiscoveredChassis(
            ResourceRef chassis,
            List<ResourceRef> sensors,
            List<ResourceRef> controls,
            List<ResourceRef> leakDetectors,
            Optional<ResourceRef> environmentMetrics) {
    }

    public boolean hasCoolingEquipment() {
        return outcome == Outcome.COOLING_EQUIPMENT;
    }

    public Optional<DiscoveredChassis> chassisByUri(String uri) {
        return chassis.stream().filter(c -> c.chassis().uri().equals(uri)).findFirst();
    }
}
