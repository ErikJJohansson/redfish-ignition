package org.redfishignition.core.discovery;

import com.fasterxml.jackson.databind.JsonNode;
import org.redfishignition.core.transport.RedfishAuthException;
import org.redfishignition.core.transport.RedfishClient;
import org.redfishignition.core.transport.RedfishException;
import org.redfishignition.core.transport.RedfishHttpException;
import org.redfishignition.core.transport.RedfishJson;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The link-following mechanics one discovery pass shares across equipment
 * classes: cached per-resource GETs, collection paging, a resource cap, and
 * warnings instead of failure for one vanished member. Equipment opinions
 * live in the callers ({@link ServiceDiscovery}, {@link PowerDiscovery});
 * this class only follows published links and never invents a URI.
 *
 * <p>Discovery uses plain per-resource GETs. {@code $expand} is a poll
 * optimization with an off switch; discovery is the reference path and runs
 * rarely. That is a real cost on a PDU publishing a sensor per reading
 * (hundreds of resources, once), and the cap plus the snapshot timestamp
 * are how it stays bounded and visible rather than silent.
 */
final class ResourceWalker {

    private static final int MAX_COLLECTION_PAGES = 100;
    /**
     * Total resources one discovery pass will fetch. A CDU is dozens, a PDU
     * with a sensor per reading is hundreds; a stack publishing a hundred
     * thousand members is a defect or an attack, and either way discovery
     * stops by name instead of walking it for an hour.
     */
    static final int DEFAULT_MAX_RESOURCES = 5000;

    private final RedfishClient client;
    private final int maxResources;
    private final Map<String, JsonNode> cache = new LinkedHashMap<>();
    private final List<String> warnings = new ArrayList<>();
    private boolean capWarned;
    private int droppedWarnings;
    /** Warnings are joined into one diagnostics tag; a hostile collection
     *  of refused URIs must not make that tag megabytes. */
    static final int MAX_WARNINGS = 100;

    ResourceWalker(RedfishClient client, int maxResources) {
        this.client = client;
        this.maxResources = maxResources;
    }

    RedfishClient client() {
        return client;
    }

    List<String> warnings() {
        if (droppedWarnings == 0) {
            return warnings;
        }
        List<String> all = new ArrayList<>(warnings);
        all.add(droppedWarnings + " further discovery warning(s) not kept");
        return all;
    }

    void warn(String warning) {
        if (warnings.size() < MAX_WARNINGS) {
            warnings.add(warning);
        } else {
            droppedWarnings++;
        }
    }

    void seed(String uri, JsonNode body) {
        cache.put(uri, body);
    }

    List<ResourceRef> subcollection(JsonNode node, String field) throws RedfishException {
        String collection = RedfishJson.link(node, field);
        return collection == null ? List.of() : fetchCollection(collection);
    }

    Optional<ResourceRef> linkedResource(JsonNode node, String field) throws RedfishException {
        String uri = normalized(RedfishJson.link(node, field));
        if (uri == null) {
            return Optional.empty();
        }
        return fetch(uri).map(body -> ResourceRef.of(uri, body));
    }

    /** Collection members, following {@code Members@odata.nextLink} paging. */
    List<ResourceRef> fetchCollection(String collectionUri) throws RedfishException {
        List<ResourceRef> members = new ArrayList<>();
        Set<String> seenMembers = new HashSet<>();
        Set<String> seenPages = new HashSet<>();
        String page = normalized(collectionUri);
        int pages = 0;
        while (page != null && pages++ < MAX_COLLECTION_PAGES && seenPages.add(page)) {
            Optional<JsonNode> body = fetch(page);
            if (body.isEmpty()) {
                break;
            }
            JsonNode memberArray = body.get().get("Members");
            if (memberArray != null && memberArray.isArray()) {
                for (JsonNode member : memberArray) {
                    String uri = normalized(RedfishJson.odataId(member));
                    if (uri != null && seenMembers.add(uri)) {
                        // Keyed by the requested URI, not the declared
                        // @odata.id: trees in the wild contain copy-paste
                        // IDs, and the declaration would lose a member.
                        fetch(uri).ifPresent(memberBody -> members.add(ResourceRef.of(uri, memberBody)));
                    }
                }
            }
            page = normalized(RedfishJson.text(body.get(), "Members@odata.nextLink"));
        }
        return List.copyOf(members);
    }

    /**
     * Cached GET. HTTP failures on individual resources become warnings
     * (one vanished sensor must not fail discovery); auth, TLS and
     * transport failures are device-level and propagate.
     */
    Optional<JsonNode> fetch(String uri) throws RedfishException {
        String normalized = normalized(uri);
        if (normalized == null) {
            return Optional.empty();
        }
        JsonNode cached = cache.get(normalized);
        if (cached != null) {
            return Optional.of(cached);
        }
        if (cache.size() >= maxResources) {
            if (!capWarned) {
                capWarned = true;
                warn("discovery stopped at " + maxResources
                        + " resources; the service publishes more than an equipment"
                        + " controller plausibly holds, and the tree is truncated");
            }
            return Optional.empty();
        }
        try {
            JsonNode body = client.get(normalized);
            cache.put(normalized, body);
            return Optional.of(body);
        } catch (RedfishAuthException e) {
            throw e;
        } catch (RedfishHttpException e) {
            warn(e.getMessage());
            return Optional.empty();
        }
    }

    String normalized(String uri) {
        if (uri == null) {
            return null;
        }
        try {
            return client.normalizePath(uri);
        } catch (IllegalArgumentException e) {
            warn("refused published URI: " + e.getMessage());
            return null;
        }
    }
}
