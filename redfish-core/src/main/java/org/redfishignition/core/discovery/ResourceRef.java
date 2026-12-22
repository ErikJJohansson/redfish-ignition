package org.redfishignition.core.discovery;

import com.fasterxml.jackson.databind.JsonNode;
import org.redfishignition.core.transport.RedfishJson;

/**
 * One discovered resource: the URI it was actually fetched from, its
 * declared type/identity, and the raw snapshot from discovery.
 *
 * <p>The URI is the requested one, never the payload's declared
 * {@code @odata.id}: real-world trees contain copy-paste defects where a
 * resource declares a sibling's ID, and keying by the declaration would
 * silently lose a resource.
 */
public record ResourceRef(String uri, String odataType, String id, String name, JsonNode snapshot) {

    public static ResourceRef of(String uri, JsonNode snapshot) {
        return new ResourceRef(uri, RedfishJson.odataType(snapshot),
                RedfishJson.text(snapshot, "Id"), RedfishJson.text(snapshot, "Name"), snapshot);
    }

    public String schemaName() {
        return RedfishJson.schemaName(odataType);
    }

    public String schemaVersion() {
        return RedfishJson.schemaVersion(odataType);
    }
}
