package org.redfishignition.core.transport;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;

/**
 * A successful response. {@code body} is null for 304 Not Modified and
 * for empty bodies; {@code receivedAt} is acquisition time (response
 * received), which is what value timestamps must be built from.
 */
public record RedfishResponse(String path, int status, JsonNode body, String etag,
                              boolean notModified, Instant receivedAt) {
}
