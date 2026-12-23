package org.redfishignition.core.model;

import org.redfishignition.core.discovery.DiscoveredService;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The curated browse tree for one discovered service (DESIGN section 4):
 * stable tag paths, folders, the allowlisted setpoint targets, and the
 * collection groupings the poll compiler may use for {@code $expand}.
 *
 * <p>Built from one discovery snapshot and immutable after that. A property
 * absent at discovery is not browsed; a property present but null is
 * browsed and reports bad quality until it produces a value — tags must not
 * vanish because a sensor hiccupped. Re-discovery builds a new tree.
 *
 * <p>Folders are mostly derived from tag paths. The one deliberate
 * placeholder is {@code <unit>/Sensors}: chassis sensors exist, but their
 * readings already arrive through the curated excerpts, thresholds stay in
 * {@code Raw/} until a use case promotes them (DESIGN section 4.2), and an
 * empty-but-explained folder beats both a JSON crawl and silence. Inventory
 * is the units' {@code Info/} tags and diagnostics are real tags under
 * {@code Diagnostics/} — neither is duplicated as a placeholder.
 */
public final class BrowseTree {

    /** One folder. {@code placeholder} folders carry an explanation, not tags. */
    public record Folder(String path, String description, boolean placeholder) {
        public String name() {
            int slash = path.lastIndexOf('/');
            return slash < 0 ? path : path.substring(slash + 1);
        }

        public String parent() {
            int slash = path.lastIndexOf('/');
            return slash < 0 ? "" : path.substring(0, slash);
        }
    }

    /**
     * An allowlisted setpoint: which connector, which control excerpt.
     * Whether the write PATCHes the connector or a {@code Control} resource
     * is decided from the live excerpt's {@code DataSourceUri} at write
     * time, not frozen here (DESIGN section 8).
     */
    public record SetpointTarget(String tagPath, String connectorUri,
                                 String excerptProperty, String units) {
    }

    private final ModelConfig config;
    private final String outcome;
    private final String outcomeDetail;
    private final Instant discoveredAt;
    private final List<String> warnings;
    private final List<TagNode> tags;
    private final Map<String, TagNode> byPath;
    private final List<Folder> folders;
    private final Map<String, SetpointTarget> setpoints;
    private final Map<String, List<String>> collections;

    BrowseTree(ModelConfig config, DiscoveredService service, List<TagNode> tags,
               List<Folder> explicitFolders, Map<String, SetpointTarget> setpoints,
               Map<String, List<String>> collections) {
        this(config, service.outcome().name(), service.outcomeDetail(), service.discoveredAt(),
                service.warnings(), tags, explicitFolders, setpoints, collections);
    }

    /**
     * Equipment-agnostic form. The outcome is the discovery outcome's name
     * ({@code COOLING_EQUIPMENT}, {@code NO_POWER_EQUIPMENT}, ...): each device
     * type owns its typed outcome enum, and the tree carries the word, so a
     * second type does not need a second tree class or a merged enum nobody
     * can exhaustively switch on honestly.
     */
    BrowseTree(ModelConfig config, String outcome, String outcomeDetail, Instant discoveredAt,
               List<String> warnings, List<TagNode> tags,
               List<Folder> explicitFolders, Map<String, SetpointTarget> setpoints,
               Map<String, List<String>> collections) {
        this.config = config;
        this.outcome = outcome;
        this.outcomeDetail = outcomeDetail;
        this.discoveredAt = discoveredAt;
        this.warnings = List.copyOf(warnings);
        this.tags = List.copyOf(tags);
        this.byPath = new LinkedHashMap<>();
        for (TagNode tag : tags) {
            if (byPath.put(tag.path(), tag) != null) {
                throw new IllegalStateException("duplicate tag path built: " + tag.path());
            }
        }
        this.folders = deriveFolders(tags, explicitFolders);
        this.setpoints = Map.copyOf(setpoints);
        Map<String, List<String>> copy = new LinkedHashMap<>();
        collections.forEach((uri, members) -> copy.put(uri, List.copyOf(members)));
        this.collections = Map.copyOf(copy);
    }

    private static List<Folder> deriveFolders(List<TagNode> tags, List<Folder> explicit) {
        Map<String, Folder> folders = new LinkedHashMap<>();
        for (TagNode tag : tags) {
            String parent = tag.parent();
            while (!parent.isEmpty()) {
                folders.putIfAbsent(parent, new Folder(parent, null, false));
                int slash = parent.lastIndexOf('/');
                parent = slash < 0 ? "" : parent.substring(0, slash);
            }
        }
        for (Folder folder : explicit) {
            // An explicit folder may explain a derived one, and a placeholder
            // with no tags under it must still appear.
            folders.put(folder.path(), folder);
            String parent = folder.parent();
            while (!parent.isEmpty()) {
                folders.putIfAbsent(parent, new Folder(parent, null, false));
                int slash = parent.lastIndexOf('/');
                parent = slash < 0 ? "" : parent.substring(0, slash);
            }
        }
        List<Folder> sorted = new ArrayList<>(folders.values());
        sorted.sort((a, b) -> a.path().compareTo(b.path()));
        return List.copyOf(sorted);
    }

    public ModelConfig config() {
        return config;
    }

    /** Discovery outcome name, e.g. {@code NO_POWER_EQUIPMENT}. */
    public String outcome() {
        return outcome;
    }

    public String outcomeDetail() {
        return outcomeDetail;
    }

    public Instant discoveredAt() {
        return discoveredAt;
    }

    public List<String> warnings() {
        return warnings;
    }

    public List<TagNode> tags() {
        return tags;
    }

    public Optional<TagNode> tag(String path) {
        return Optional.ofNullable(byPath.get(path));
    }

    public List<String> paths() {
        return tags.stream().map(TagNode::path).toList();
    }

    public List<Folder> folders() {
        return folders;
    }

    /** Folders directly under {@code parent} ("" for the device root). */
    public List<Folder> directFolders(String parent) {
        return folders.stream().filter(f -> f.parent().equals(parent)).toList();
    }

    /** Tags directly under {@code parent} ("" for the device root). */
    public List<TagNode> directTags(String parent) {
        return tags.stream().filter(t -> t.parent().equals(parent)).toList();
    }

    /** Allowlisted setpoints by tag path. Empty when no controls were published. */
    public Map<String, SetpointTarget> setpoints() {
        return setpoints;
    }

    /**
     * Collection URI to discovered member URIs (pumps, filters, detectors,
     * connectors). The poll compiler uses a collection subscription only
     * when every member is subscribed; anything less is per-resource GETs.
     */
    public Map<String, List<String>> collections() {
        return collections;
    }
}
