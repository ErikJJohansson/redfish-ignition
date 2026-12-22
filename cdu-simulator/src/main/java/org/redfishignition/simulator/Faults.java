package org.redfishignition.simulator;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Mutable fault state behind {@link CduSimulator}'s injection API. Kept apart
 * from the physics: a null sensor or a 500 is the controller misbehaving,
 * not the coolant.
 */
final class Faults {

    /** Sensor Ids publishing {@code Reading: null} while still Enabled. */
    final Set<String> nullSensors = ConcurrentHashMap.newKeySet();
    /** Sensor Ids reporting {@code Status.State: Absent} with a null reading. */
    final Set<String> absentSensors = ConcurrentHashMap.newKeySet();
    /** Detector Id -> DetectorState for detectors not OK. */
    final Map<String, String> leakStates = new ConcurrentHashMap<>();
    volatile boolean primaryOffline;
    volatile boolean secondaryOffline;

    /** URI -> HTTP status returned for every request until cleared. */
    final Map<String, Integer> errorByUri = new ConcurrentHashMap<>();
    /** URI -> remaining forced failures, then the URI behaves again. */
    final Map<String, int[]> failNextByUri = new ConcurrentHashMap<>(); // [remaining, status]
    final Set<String> force401Uris = ConcurrentHashMap.newKeySet();
    volatile boolean rejectAllTokens;

    volatile Duration globalLatency;
    final Map<String, Duration> latencyByUri = new ConcurrentHashMap<>();

    Faults(Duration globalLatency) {
        this.globalLatency = globalLatency;
    }

    boolean sensorBlind(String sensorId) {
        return nullSensors.contains(sensorId) || absentSensors.contains(sensorId);
    }

    String detectorState(String detectorId) {
        return leakStates.getOrDefault(detectorId, "OK");
    }

    boolean anyLeak(String state) {
        return leakStates.containsValue(state);
    }

    /** Consume one forced failure for this URI, returning its status or 0. */
    synchronized int consumeFailNext(String uri) {
        int[] entry = failNextByUri.get(uri);
        if (entry == null || entry[0] <= 0) {
            return 0;
        }
        entry[0]--;
        if (entry[0] == 0) {
            failNextByUri.remove(uri);
        }
        return entry[1];
    }

    Duration latencyFor(String uri) {
        return latencyByUri.getOrDefault(uri, globalLatency);
    }
}
