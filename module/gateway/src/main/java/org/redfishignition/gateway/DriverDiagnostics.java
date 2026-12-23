package org.redfishignition.gateway;

import org.redfishignition.core.model.ValueType;

import java.util.List;

/**
 * The driver's own diagnostics tags, under {@code Diagnostics/Driver/} so
 * they sit beside core's discovered {@code Diagnostics/} tags without
 * colliding with them (docs/DESIGN.md section 10: a driver you cannot
 * interrogate is a driver you cannot trust).
 *
 * <p>These nodes exist from device startup, before and whether or not
 * discovery succeeds — a faulted device whose diagnostics vanished with
 * its connection would be useless exactly when it matters. Values are
 * driver facts computed when read, so Good quality with a current
 * timestamp is the truth about them; the equipment's own tags carry the
 * equipment's quality.
 *
 * <p>Conventions: a latency or age of -1 means "no samples yet", stated in
 * the description rather than dressed up as 0. Firmware per unit is also
 * browsable where it belongs, at {@code <unit>/Info/FirmwareVersion}; the
 * summary here is for fleets and fault screens.
 */
public final class DriverDiagnostics {

    public static final String PREFIX = "Diagnostics/Driver/";

    public record DiagTag(String name, ValueType type, String description) {
        public String path() {
            return PREFIX + name;
        }
    }

    public static final List<DiagTag> TAGS = List.of(
            new DiagTag("Status", ValueType.STRING,
                    "One line: what this device is doing, or why it is faulted"),
            new DiagTag("LastError", ValueType.STRING,
                    "Last fault in words, with the HTTP status or refusal name where there is one. Empty when none"),
            new DiagTag("BaseUri", ValueType.STRING, "Redfish service base URI (no credentials, ever)"),
            new DiagTag("DiscoveredAt", ValueType.STRING, "Discovery snapshot time, ISO-8601. Empty until discovery succeeds"),
            new DiagTag("Units", ValueType.LONG, "Equipment units found at discovery (cooling units, or rack PDUs and transfer switches)"),
            new DiagTag("DeviceType", ValueType.STRING, "cooling or power: which curated model this device runs"),
            new DiagTag("UnclaimedCollections", ValueType.STRING,
                    "Power only: equipment collections the service publishes that this driver deliberately does not claim (floor PDUs, switchgear, power shelves, buses), named so found-not-claimed is distinguishable from not-there. Empty otherwise"),
            new DiagTag("BrowsedTags", ValueType.LONG, "Curated tags in the browse tree"),
            new DiagTag("FirmwareVersions", ValueType.STRING,
                    "Unit firmware as published, unit by unit. Also at each unit's Info/FirmwareVersion"),
            new DiagTag("Warnings", ValueType.STRING, "Non-fatal discovery warnings, joined. Empty when none"),
            new DiagTag("RediscoveryNeeded", ValueType.BOOLEAN,
                    "A resource present at discovery answered 404. Auto re-discovery runs debounced and rate-limited; true while it is pending or has not yet succeeded"),
            new DiagTag("Rediscoveries", ValueType.LONG,
                    "Auto re-discovery attempts since device start (404-triggered, at most one per minute)"),
            new DiagTag("LastRediscovery", ValueType.STRING,
                    "Last auto re-discovery in words: when, and what changed or why it failed. Empty until one runs"),
            new DiagTag("EmptyTreeRetry", ValueType.STRING,
                    "When discovery found no equipment units: the bounded re-discovery backoff in words, because an empty tree polls nothing and no 404 can trigger recovery. Empty when equipment is present"),
            new DiagTag("ScanFloorClampedTags", ValueType.LONG,
                    "Subscribed tags whose tag group asked faster than the scan floor"),
            new DiagTag("ScanFloorClamping", ValueType.STRING,
                    "Which tags the scan floor clamped, asked vs actually polled. Empty when none"),
            new DiagTag("TlsMode", ValueType.STRING, "TOFU, PINNED, SYSTEM, INSECURE_BENCH, or NONE on a plain-HTTP lab device"),
            new DiagTag("PinnedFingerprint", ValueType.STRING,
                    "SHA-256 leaf fingerprint this device is pinned to. Confirm it out of band"),
            new DiagTag("ObservedFingerprint", ValueType.STRING,
                    "SHA-256 leaf fingerprint the service last presented"),
            new DiagTag("AuthState", ValueType.STRING, "What auth is actually in use: session, basic, or none"),
            new DiagTag("SessionActive", ValueType.BOOLEAN, "A Redfish session is held (one per device, reused)"),
            new DiagTag("SessionAgeSeconds", ValueType.DOUBLE, "Age of the held session; -1 when none"),
            new DiagTag("ExpandState", ValueType.STRING,
                    "$expand: NOT_ADVERTISED, UNVERIFIED, VERIFIED, BROKEN (ignored or refused; per-resource GETs), or DISABLED"),
            new DiagTag("Requests", ValueType.LONG, "HTTP requests since device start"),
            new DiagTag("SuccessfulRequests", ValueType.LONG, "HTTP requests that succeeded"),
            new DiagTag("ErrorsByClass", ValueType.STRING, "Request errors by class (timeout, auth, 4xx, 5xx, TLS, transport, protocol)"),
            new DiagTag("LastLatencyMs", ValueType.DOUBLE, "Last request latency [ms]; -1 when no samples yet"),
            new DiagTag("P50LatencyMs", ValueType.DOUBLE, "Median request latency [ms]; -1 when no samples yet"),
            new DiagTag("P95LatencyMs", ValueType.DOUBLE, "95th-percentile request latency [ms]; -1 when no samples yet"),
            new DiagTag("MaxLatencyMs", ValueType.DOUBLE, "Slowest request latency [ms]; -1 when no samples yet"),
            new DiagTag("SubscribedTags", ValueType.LONG, "Tags currently subscribed (curated and Raw/)"),
            new DiagTag("PolledResources", ValueType.LONG, "Distinct resources those tags coalesce into. Idle device = 0 requests"),
            new DiagTag("CoalescingRatio", ValueType.DOUBLE, "Subscribed tags per polled resource; 0 when idle"),
            new DiagTag("ResourcesInBackoff", ValueType.LONG, "Resources with consecutive poll failures, backing off"),
            new DiagTag("OverloadFactor", ValueType.DOUBLE,
                    "Asked GETs a second times p95 request latency, divided by the concurrency cap. Above 1 the asked-for rate does not fit inside the cap at the latency this controller answers with, whatever the scheduler does; PollOverload says it in words. 0 when idle or no samples yet"),
            new DiagTag("FetchUnits", ValueType.LONG,
                    "GETs one whole sweep costs: an expanded collection counts once, a per-resource member counts once, so an expand-ignored stack shows its real demand"),
            new DiagTag("AskedRequestsPerSecond", ValueType.DOUBLE,
                    "GETs a second the current subscriptions ask for, fetch units over their periods"),
            new DiagTag("CapacityRequestsPerSecond", ValueType.DOUBLE,
                    "GETs a second the concurrency cap serves at the recent p95 latency; 0 with no samples. An estimate from measured latency, not a promise"),
            new DiagTag("SustainableFastestPeriodMs", ValueType.LONG,
                    "Fastest subscribed period scaled by OverloadFactor: about the period that would fit at this mix and latency. -1 when idle or no samples"),
            new DiagTag("PollOverload", ValueType.STRING,
                    "Empty when the asked-for rate fits. Otherwise the arithmetic in words: asked vs served GETs a second, the period multiplier that fits, and the levers. The cap is never exceeded to chase a rate"),
            new DiagTag("SharedPoolActive", ValueType.LONG,
                    "Module-wide I/O threads busy right now (16 total, every device). A device can fit its own concurrency cap and still be slowed by the fleet"),
            new DiagTag("SharedPoolQueued", ValueType.LONG,
                    "Poll workers waiting for a module-wide I/O thread. Persistently above 0 with OverloadFactor below 1 means the fleet, not this controller, is the ceiling"),
            new DiagTag("ScanFloorMs", ValueType.LONG, "Configured scan floor [ms]; faster tag groups are coalesced to it"),
            new DiagTag("WritesEnabled", ValueType.BOOLEAN,
                    "Setpoint writes enabled for this device (cooling only; power has no writes setting and this is always false). Read-only is the default"),
            new DiagTag("LastWriteResult", ValueType.STRING,
                    "Last write in words: accepted and read back, or refused by name (every power write refuses: switching is deferred). Empty until one is attempted"));

    private DriverDiagnostics() {
    }

    public static boolean isDriverDiagnostic(String path) {
        return path != null && path.startsWith(PREFIX)
                && TAGS.stream().anyMatch(tag -> tag.path().equals(path));
    }
}
