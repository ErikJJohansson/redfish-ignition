package org.redfishignition.core.raw;

import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.databind.JsonNode;
import org.redfishignition.core.transport.RedfishClient;
import org.redfishignition.core.transport.RedfishException;

import java.util.Optional;

/**
 * The raw escape hatch at client level (DESIGN section 5): an arbitrary
 * resource under the service root plus an RFC 6901 JSON Pointer. Read
 * only, always — a generic "PATCH any JSON" tag is a footgun with a
 * network cable.
 *
 * <p>The module phase addresses raw tags as
 * {@code Raw/<url-encoded-resource-path>#<json-pointer>} and joins them
 * to the same coalescing poll engine; this class is the validation and
 * extraction those tags are built from, plus a direct read for the
 * diagnostics "test this path" helper.
 */
public final class RawAccess {

    private final RedfishClient client;

    public RawAccess(RedfishClient client) {
        this.client = client;
    }

    /**
     * Validate a raw resource path: same-origin (enforced by the client),
     * under the service root, no escapes, no query or fragment — the
     * pointer travels separately so the poll engine sees a plain resource.
     *
     * @return the normalized path, suitable for a poll subscription
     */
    public String validatePath(String path) {
        String normalized = client.normalizePath(path);
        if (normalized.contains("?")) {
            throw new IllegalArgumentException("raw path must not carry a query string: " + path);
        }
        String root = client.config().serviceRootPath();
        String rootNoSlash = root.endsWith("/") ? root.substring(0, root.length() - 1) : root;
        if (!normalized.equals(rootNoSlash) && !normalized.startsWith(rootNoSlash + "/")) {
            throw new IllegalArgumentException(
                    "raw path must be under the service root " + rootNoSlash + ": " + path);
        }
        return normalized;
    }

    /** Direct read of a raw resource. Polling belongs to the poll engine. */
    public JsonNode get(String path) throws RedfishException {
        return client.get(validatePath(path));
    }

    /** Direct read plus pointer extraction. Empty when the pointer misses. */
    public Optional<JsonNode> getPointer(String path, String jsonPointer) throws RedfishException {
        return extract(get(path), jsonPointer);
    }

    /**
     * RFC 6901 extraction. {@code ""} is the whole document;
     * {@code /Oem/Vendor/ValvePosition} and array indices work as the RFC
     * says, including {@code ~0}/{@code ~1} escapes. A missing pointer is
     * empty — the model layer turns that into bad quality with a named
     * reason, never zero. An explicit JSON null is returned as a null node
     * so callers can tell "absent" from "published as null".
     */
    public static Optional<JsonNode> extract(JsonNode document, String jsonPointer) {
        if (document == null) {
            return Optional.empty();
        }
        if (jsonPointer == null || jsonPointer.isEmpty()) {
            return Optional.of(document);
        }
        if (!jsonPointer.startsWith("/")) {
            throw new IllegalArgumentException("JSON Pointer must be empty or start with /: " + jsonPointer);
        }
        JsonNode found = document.at(JsonPointer.compile(jsonPointer));
        return found.isMissingNode() ? Optional.empty() : Optional.of(found);
    }
}
