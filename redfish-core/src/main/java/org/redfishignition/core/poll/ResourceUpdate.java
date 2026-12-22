package org.redfishignition.core.poll;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;

/**
 * One poll outcome for one resource. {@code acquiredAt} is when the body
 * was actually received from the service — never refreshed without a new
 * reading, because stale data wearing a fresh timestamp is the worst lie
 * a driver can tell. {@code eventAt} is when this outcome happened.
 * {@code body} and {@code acquiredAt} are null when nothing has ever
 * been read successfully.
 */
public record ResourceUpdate(String uri, JsonNode body, Instant acquiredAt, PollStatus status,
                             int consecutiveFailures, String lastError, Instant eventAt) {
}
