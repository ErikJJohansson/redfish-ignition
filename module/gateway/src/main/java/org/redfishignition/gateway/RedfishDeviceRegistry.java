package org.redfishignition.gateway;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Live devices by name, so the module's diagnostics route can see what the
 * OPC address spaces are doing without reaching into platform internals.
 * Devices register at startup and unregister at shutdown; a restart under
 * the same name simply replaces the entry. Nothing here keeps a device
 * alive past its own lifecycle — shutdown removes it, and the hook clears
 * the map when the module stops.
 */
final class RedfishDeviceRegistry {

    private static final Map<String, RedfishDevice> DEVICES = new ConcurrentHashMap<>();

    private RedfishDeviceRegistry() {
    }

    static void register(String name, RedfishDevice device) {
        DEVICES.put(name, device);
    }

    static void unregister(String name, RedfishDevice device) {
        DEVICES.remove(name, device);
    }

    static List<RedfishDevice> devices() {
        return DEVICES.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(Map.Entry::getValue)
                .toList();
    }

    static void clear() {
        DEVICES.clear();
    }
}
