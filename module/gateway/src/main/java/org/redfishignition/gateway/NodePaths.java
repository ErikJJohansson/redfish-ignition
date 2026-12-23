package org.redfishignition.gateway;

import java.util.Optional;

/**
 * Tag path &lt;-&gt; OPC UA string identifier, in one testable place.
 *
 * <p>Ignition device identifiers look like {@code [DeviceName]Tag/Path}:
 * the platform's {@code DeviceContext.nodeId(path)} builds exactly that,
 * and the device root is {@code [DeviceName]} with nothing after it. This
 * class is the inverse the bridge needs when a subscription or a write
 * arrives carrying only a NodeId, plus the browse-name arithmetic.
 *
 * <p>Paths are core's stable paths verbatim — {@code CDU_1/Secondary/Flow},
 * {@code Diagnostics/Driver/Status}, {@code Raw/%2Fredfish%2F...#/Reading}.
 * No sanitizing happens here: core already chose browse-safe segments, and
 * a raw path's percent-encoding and JSON pointer must survive untouched or
 * the tag stops meaning what the engineer addressed.
 */
public final class NodePaths {

    private NodePaths() {
    }

    public static String identifier(String deviceName, String path) {
        return "[" + deviceName + "]" + (path == null ? "" : path);
    }

    /**
     * The tag path inside an identifier for this device, or empty when the
     * identifier belongs to another device, is not a string identifier, or
     * is the device root itself. A leading slash after the bracket is
     * tolerated (hand-typed OPC paths often carry one) and stripped, so
     * {@code [CDU]/CDU_1/...} and {@code [CDU]CDU_1/...} are one tag.
     */
    public static Optional<String> pathOf(String deviceName, Object identifier) {
        if (!(identifier instanceof String text)) {
            return Optional.empty();
        }
        String prefix = "[" + deviceName + "]";
        if (!text.startsWith(prefix)) {
            return Optional.empty();
        }
        String path = text.substring(prefix.length());
        while (path.startsWith("/")) {
            path = path.substring(1);
        }
        return path.isEmpty() ? Optional.empty() : Optional.of(path);
    }

    /** Last segment, for browse and display names. */
    public static String name(String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? path : path.substring(slash + 1);
    }

    /** Parent folder path, or "" for a top-level node. */
    public static String parent(String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? "" : path.substring(0, slash);
    }
}
