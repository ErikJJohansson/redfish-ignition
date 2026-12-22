package org.redfishignition.core.discovery;

import com.fasterxml.jackson.databind.JsonNode;
import org.redfishignition.core.transport.RedfishJson;

/**
 * {@code ServiceRoot.ProtocolFeaturesSupported} (DSP0266), as advertised.
 * Absent means assume nothing: every flag false. Advertisement is a
 * claim, not proof — the poll engine verifies {@code $expand} against
 * the first response before trusting it (DESIGN section 6).
 */
public record ProtocolFeatures(boolean expandLinks, boolean expandNoLinks, boolean expandAll,
                               boolean expandLevels, Integer expandMaxLevels,
                               boolean excerptQuery, boolean selectQuery, boolean filterQuery,
                               boolean onlyMemberQuery) {

    public static final ProtocolFeatures NONE =
            new ProtocolFeatures(false, false, false, false, null, false, false, false, false);

    public static ProtocolFeatures fromServiceRoot(JsonNode serviceRoot) {
        if (serviceRoot == null) {
            return NONE;
        }
        JsonNode features = serviceRoot.get("ProtocolFeaturesSupported");
        if (features == null || !features.isObject()) {
            return NONE;
        }
        JsonNode expand = features.get("ExpandQuery");
        boolean links = false;
        boolean noLinks = false;
        boolean all = false;
        boolean levels = false;
        Integer maxLevels = null;
        if (expand != null && expand.isObject()) {
            links = RedfishJson.bool(expand, "Links", false);
            noLinks = RedfishJson.bool(expand, "NoLinks", false);
            all = RedfishJson.bool(expand, "ExpandAll", false);
            levels = RedfishJson.bool(expand, "Levels", false);
            JsonNode max = expand.get("MaxLevels");
            if (max != null && max.isIntegralNumber()) {
                maxLevels = max.asInt();
            }
        }
        return new ProtocolFeatures(links, noLinks, all, levels, maxLevels,
                RedfishJson.bool(features, "ExcerptQuery", false),
                RedfishJson.bool(features, "SelectQuery", false),
                RedfishJson.bool(features, "FilterQuery", false),
                RedfishJson.bool(features, "OnlyMemberQuery", false));
    }

    public boolean expandAdvertised() {
        return expandLinks || expandNoLinks || expandAll || expandLevels;
    }

    /**
     * Query string that should inline a collection's members, or null when
     * nothing advertised can do it. Collection members live outside
     * {@code Links}, so {@code $expand=.} (non-Links) or {@code $expand=*}
     * (all) is the shallowest useful form; levels are the fallback.
     */
    public String collectionExpandQuery() {
        if (expandNoLinks) {
            return "$expand=.";
        }
        if (expandAll) {
            return "$expand=*";
        }
        if (expandLevels) {
            return "$expand=($levels=1)";
        }
        return null;
    }
}
