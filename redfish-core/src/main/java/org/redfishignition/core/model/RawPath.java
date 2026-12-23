package org.redfishignition.core.model;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * The raw escape hatch as a tag path (DESIGN section 5):
 * <pre>Raw/&lt;percent-encoded-resource-path&gt;#&lt;json-pointer&gt;
 * Raw/%2Fredfish%2Fv1%2FChassis%2F1%2FSensors%2FInlet#/Reading</pre>
 *
 * <p>Read-only, always. The resource must be same-origin and under the
 * service root; absolute URLs, {@code ..} escapes, query strings and
 * non-Redfish paths are refused by name. The pointer is RFC 6901 and may be
 * empty only in the sense that {@code #} with nothing after it addresses the
 * whole document — which then fails scalar typing honestly rather than
 * pretending to be a tag. Browse never enumerates {@code Raw/}; these tags
 * are addressed explicitly.
 */
public record RawPath(String resourceUri, String jsonPointer) {

    public static final String PREFIX = "Raw/";

    /** Why a raw path was refused. Named, so a config error can say what to fix. */
    public enum Refusal {
        NOT_RAW, MISSING_POINTER_SEPARATOR, BAD_PERCENT_ENCODING, ABSOLUTE_URL,
        NOT_SERVICE_RELATIVE, ESCAPE, QUERY_OR_FRAGMENT, OUTSIDE_SERVICE_ROOT,
        BAD_JSON_POINTER
    }

    public static final class RawPathException extends IllegalArgumentException {
        private final Refusal refusal;

        RawPathException(Refusal refusal, String message) {
            super(message);
            this.refusal = refusal;
        }

        public Refusal refusal() {
            return refusal;
        }
    }

    public static boolean isRaw(String path) {
        return path != null && path.startsWith(PREFIX);
    }

    /** Build the canonical tag path for a resource and pointer. */
    public static String of(String resourceUri, String jsonPointer) {
        Objects.requireNonNull(resourceUri, "resourceUri");
        return PREFIX + encode(resourceUri) + "#" + (jsonPointer == null ? "" : jsonPointer);
    }

    public String tagPath() {
        return of(resourceUri, jsonPointer);
    }

    /**
     * Parse and validate against a service root such as {@code /redfish/v1}
     * (trailing slash tolerated).
     */
    public static RawPath parse(String path, String serviceRootPath) {
        if (!isRaw(path)) {
            throw new RawPathException(Refusal.NOT_RAW, "not a Raw/ path: " + path);
        }
        String rest = path.substring(PREFIX.length());
        int hash = rest.indexOf('#');
        if (hash < 0) {
            throw new RawPathException(Refusal.MISSING_POINTER_SEPARATOR,
                    "raw path needs #<json-pointer>, e.g. Raw/%2Fredfish%2Fv1%2F...#/Reading: "
                            + path);
        }
        String uri = decode(rest.substring(0, hash));
        String pointer = rest.substring(hash + 1);
        validateUri(uri, serviceRootPath);
        if (!pointer.isEmpty() && !pointer.startsWith("/")) {
            throw new RawPathException(Refusal.BAD_JSON_POINTER,
                    "JSON Pointer must be empty or start with /: " + pointer);
        }
        for (int i = 0; i < pointer.length(); i++) {
            char c = pointer.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                throw new RawPathException(Refusal.BAD_JSON_POINTER,
                        "control character in JSON Pointer");
            }
            if (c == '~' && (i + 1 >= pointer.length()
                    || (pointer.charAt(i + 1) != '0' && pointer.charAt(i + 1) != '1'))) {
                throw new RawPathException(Refusal.BAD_JSON_POINTER,
                        "RFC 6901 escape must be ~0 or ~1: " + pointer);
            }
        }
        return new RawPath(uri, pointer);
    }

    private static void validateUri(String uri, String serviceRootPath) {
        if (uri.contains("://")) {
            throw new RawPathException(Refusal.ABSOLUTE_URL,
                    "raw path must be service-relative, not a URL: " + uri);
        }
        if (!uri.startsWith("/") || uri.startsWith("//") || uri.contains("\\")) {
            throw new RawPathException(Refusal.NOT_SERVICE_RELATIVE,
                    "raw resource must start with a single /: " + uri);
        }
        if (uri.contains("?") || uri.contains("#")) {
            throw new RawPathException(Refusal.QUERY_OR_FRAGMENT,
                    "raw resource must not carry a query or fragment: " + uri);
        }
        for (String segment : uri.split("/")) {
            // One decode already happened; a still-encoded separator or dot
            // segment is a second decode waiting on the controller.
            String decoded = segment.replaceAll("(?i)%2e", ".")
                    .replaceAll("(?i)%2f", "/").replaceAll("(?i)%5c", "\\\\");
            if (decoded.equals("..") || decoded.equals(".") || decoded.contains("/")
                    || decoded.contains("\\")) {
                throw new RawPathException(Refusal.ESCAPE, "path escape refused: " + uri);
            }
        }
        for (int i = 0; i < uri.length(); i++) {
            char c = uri.charAt(i);
            if (c < 0x20 || c == 0x7F || c == ' ') {
                throw new RawPathException(Refusal.ESCAPE,
                        "control or space character in raw resource: " + uri);
            }
        }
        String root = serviceRootPath.endsWith("/")
                ? serviceRootPath.substring(0, serviceRootPath.length() - 1)
                : serviceRootPath;
        if (!uri.equals(root) && !uri.startsWith(root + "/")) {
            throw new RawPathException(Refusal.OUTSIDE_SERVICE_ROOT,
                    "raw resource must be under the service root " + root + ": " + uri);
        }
    }

    /** Percent-encode everything but RFC 3986 unreserved characters. */
    private static String encode(String value) {
        StringBuilder sb = new StringBuilder();
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xFF;
            boolean unreserved = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '.' || c == '_' || c == '~';
            if (unreserved) {
                sb.append((char) c);
            } else {
                sb.append('%').append(String.format("%02X", c));
            }
        }
        return sb.toString();
    }

    /**
     * Percent-decode only. {@code +} stays a plus — this is a path segment,
     * not a form field, and {@code URLDecoder} would corrupt it.
     */
    private static String decode(String value) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '%') {
                if (i + 2 >= value.length()) {
                    throw new RawPathException(Refusal.BAD_PERCENT_ENCODING,
                            "truncated percent escape in: " + value);
                }
                int hi = Character.digit(value.charAt(i + 1), 16);
                int lo = Character.digit(value.charAt(i + 2), 16);
                if (hi < 0 || lo < 0) {
                    throw new RawPathException(Refusal.BAD_PERCENT_ENCODING,
                            "bad percent escape in: " + value);
                }
                bytes.write(hi * 16 + lo);
                i += 2;
            } else {
                byte[] encoded = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                bytes.write(encoded, 0, encoded.length);
            }
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }
}
