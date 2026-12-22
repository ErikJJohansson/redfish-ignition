package org.redfishignition.core.transport;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Defensive tree-model accessors. Redfish payloads are open, versioned
 * and OEM-extended; almost everything is optional, so every accessor
 * here returns null / empty instead of throwing on absence.
 */
public final class RedfishJson {

    private RedfishJson() {
    }

    public static String text(JsonNode node, String field) {
        if (node == null) {
            return null;
        }
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }

    public static boolean bool(JsonNode node, String field, boolean fallback) {
        if (node == null) {
            return fallback;
        }
        JsonNode value = node.get(field);
        return value != null && value.isBoolean() ? value.asBoolean() : fallback;
    }

    /** The {@code @odata.id} of a link property, or null when absent. */
    public static String link(JsonNode node, String field) {
        if (node == null) {
            return null;
        }
        JsonNode value = node.get(field);
        return value != null && value.isObject() ? text(value, "@odata.id") : null;
    }

    public static String odataId(JsonNode node) {
        return text(node, "@odata.id");
    }

    public static String odataType(JsonNode node) {
        return text(node, "@odata.type");
    }

    /**
     * Schema name from an {@code @odata.type} such as
     * {@code #CoolingUnit.v1_6_0.CoolingUnit} ("CoolingUnit"), or null.
     */
    public static String schemaName(String odataType) {
        if (odataType == null) {
            return null;
        }
        String value = odataType.startsWith("#") ? odataType.substring(1) : odataType;
        int dot = value.indexOf('.');
        return dot > 0 ? value.substring(0, dot) : value;
    }

    /** Schema version ("v1_6_0") from an {@code @odata.type}, or null. */
    public static String schemaVersion(String odataType) {
        if (odataType == null) {
            return null;
        }
        String[] parts = odataType.split("\\.");
        return parts.length >= 3 ? parts[1] : null;
    }
}
