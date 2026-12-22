package org.redfishignition.core.model;

import java.time.Instant;

/**
 * One extracted value with quality and an honest timestamp.
 *
 * <p>{@code value} is a {@link Double}, {@link Long}, {@link Boolean} or
 * {@link String} matching the tag's {@link ValueType}, or null when quality
 * is bad — a bad value is absent, never zero or false. {@code timestamp} is
 * acquisition time (when the response was received), never refreshed
 * without a new reading; for a resource that has never answered it is the
 * time of the failed attempt, so diagnostics can age the fault.
 */
public record TagValue(String path, Object value, Quality quality, Instant timestamp) {

    public Double asDouble() {
        return value instanceof Number n ? n.doubleValue() : null;
    }

    public Long asLong() {
        return value instanceof Number n ? n.longValue() : null;
    }

    public Boolean asBoolean() {
        return value instanceof Boolean b ? b : null;
    }

    public String asString() {
        return value instanceof String s ? s : null;
    }
}
