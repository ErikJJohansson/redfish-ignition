package org.redfishignition.core.transport;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Where TOFU pins live. Core defines the seam; the embedding application
 * decides persistence (gateway config, in the module phase). The device
 * key is an opaque stable identifier chosen by the caller.
 */
public interface FingerprintStore {

    Optional<String> pinnedFingerprint(String deviceKey);

    void recordFingerprint(String deviceKey, String fingerprint);

    /** Remove a pin. This is the explicit operator re-pin path. */
    void clearFingerprint(String deviceKey);

    /** Process-local store, for tests and tools. Pins do not survive restart. */
    final class InMemory implements FingerprintStore {
        private final ConcurrentHashMap<String, String> pins = new ConcurrentHashMap<>();

        @Override
        public Optional<String> pinnedFingerprint(String deviceKey) {
            return Optional.ofNullable(pins.get(deviceKey));
        }

        @Override
        public void recordFingerprint(String deviceKey, String fingerprint) {
            pins.put(deviceKey, Fingerprints.normalize(fingerprint));
        }

        @Override
        public void clearFingerprint(String deviceKey) {
            pins.remove(deviceKey);
        }
    }
}
