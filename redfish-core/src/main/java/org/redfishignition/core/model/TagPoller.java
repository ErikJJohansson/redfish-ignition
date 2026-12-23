package org.redfishignition.core.model;

import org.redfishignition.core.poll.PollEngine;
import org.redfishignition.core.poll.ResourceUpdate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Compiles tag interest into poll-engine subscriptions, preserving the
 * resource-coalescing invariant (DESIGN section 6): however many tags read
 * from one resource, that resource is one subscription and at most one GET
 * per due period. A whole secondary loop is one {@code CoolantConnector}
 * GET; the driver must not undo that tag by tag.
 *
 * <p>Periods: a resource polls at the fastest period any of its tags asked
 * for (the engine then clamps to the scan floor and reports the effective
 * rate). Slower tags on the same resource simply get fresher values than
 * they asked for — the alternative, fetching the same body twice on two
 * cadences, is exactly the waste coalescing exists to remove.
 *
 * <p>Collections: when <em>every</em> discovered member of a collection is
 * subscribed, the group becomes one collection subscription, so a verified
 * {@code $expand} can make it one GET and a lying stack falls back stickily
 * to member GETs inside the engine. A partial collection is per-resource:
 * expanding a collection to read one pump would fetch pumps nobody asked for.
 *
 * <p>Raw tags join the same plan, so ten raw tags on one sensor are still
 * one GET, and a raw tag on a curated resource rides the curated fetch.
 */
public final class TagPoller {

    private TagPoller() {
    }

    /** A live compiled plan. Close to unsubscribe everything it placed. */
    public static final class Handle implements AutoCloseable {
        private final List<PollEngine.Subscription> subscriptions;
        private final int tagCount;
        private final int resourceCount;
        private final int collectionCount;
        private final Map<String, Duration> effectivePeriods;
        private final Map<String, String> clamped;
        private final ValueExtractor extractor;
        private boolean closed;

        Handle(List<PollEngine.Subscription> subscriptions, int tagCount, int resourceCount,
               int collectionCount, Map<String, Duration> effectivePeriods,
               Map<String, String> clamped, ValueExtractor extractor) {
            this.subscriptions = subscriptions;
            this.tagCount = tagCount;
            this.resourceCount = resourceCount;
            this.collectionCount = collectionCount;
            this.effectivePeriods = Map.copyOf(effectivePeriods);
            this.clamped = Map.copyOf(clamped);
            this.extractor = extractor;
        }

        public int tagCount() {
            return tagCount;
        }

        /** Distinct resources the tags read from. Tags per resource is the coalescing ratio. */
        public int resourceCount() {
            return resourceCount;
        }

        public int collectionCount() {
            return collectionCount;
        }

        /** Engine subscriptions actually placed (collections count once). */
        public int subscriptionCount() {
            return subscriptions.size();
        }

        /** Resource URI to effective (floor-clamped) period. Honest rates, reported. */
        public Map<String, Duration> effectivePeriods() {
            return effectivePeriods;
        }

        /**
         * Tags whose asked-for period was faster than the scan floor, path
         * to "asked -> actually polled" in words. DESIGN section 6 promises
         * diagnostics say so; this is where they get it. A slow tag riding
         * a fast resource is not clamped — it is simply fresher than asked.
         */
        public Map<String, String> clampedTags() {
            return clamped;
        }

        public ValueExtractor extractor() {
            return extractor;
        }

        @Override
        public synchronized void close() {
            if (!closed) {
                closed = true;
                subscriptions.forEach(PollEngine.Subscription::close);
            }
        }
    }

    /**
     * Subscribe a set of tag paths (curated and/or {@code Raw/}) at requested
     * periods. Unknown curated paths and malformed raw paths are refused
     * before anything is subscribed — a plan half-applied is worse than a
     * plan refused.
     */
    public static Handle subscribe(PollEngine engine, BrowseTree tree,
                                   Map<String, Duration> interests, ValueListener listener) {
        Objects.requireNonNull(engine, "engine");
        Objects.requireNonNull(tree, "tree");
        Objects.requireNonNull(listener, "listener");
        Map<String, List<TagNode>> byResource = new LinkedHashMap<>();
        Map<String, Duration> periodByResource = new LinkedHashMap<>();
        for (Map.Entry<String, Duration> interest : interests.entrySet()) {
            String path = interest.getKey();
            Duration period = Objects.requireNonNull(interest.getValue(),
                    "period for " + path);
            TagNode node = resolve(tree, path);
            byResource.computeIfAbsent(node.sourceUri(), k -> new ArrayList<>()).add(node);
            periodByResource.merge(node.sourceUri(), period,
                    (a, b) -> a.compareTo(b) <= 0 ? a : b);
        }

        ValueExtractor extractor = new ValueExtractor();
        List<PollEngine.Subscription> subscriptions = new ArrayList<>();
        Map<String, Duration> effective = new LinkedHashMap<>();
        Set<String> covered = new LinkedHashSet<>();
        int collections = 0;

        for (Map.Entry<String, List<String>> collection : tree.collections().entrySet()) {
            List<String> members = collection.getValue();
            if (members.size() < 2 || !byResource.keySet().containsAll(members)
                    || members.stream().anyMatch(covered::contains)) {
                continue;
            }
            Duration period = members.stream().map(periodByResource::get)
                    .min(Duration::compareTo).orElseThrow();
            PollEngine.Subscription subscription = engine.subscribeCollection(
                    collection.getKey(), members, period,
                    update -> dispatch(extractor, byResource, update, listener));
            subscriptions.add(subscription);
            collections++;
            covered.addAll(members);
            members.forEach(m -> effective.put(m, subscription.effectivePeriod()));
        }
        for (String uri : byResource.keySet()) {
            if (covered.contains(uri)) {
                continue;
            }
            PollEngine.Subscription subscription = engine.subscribe(
                    uri, periodByResource.get(uri),
                    update -> dispatch(extractor, byResource, update, listener));
            subscriptions.add(subscription);
            effective.put(uri, subscription.effectivePeriod());
        }
        int tagCount = byResource.values().stream().mapToInt(List::size).sum();
        Map<String, String> clamped = new LinkedHashMap<>();
        interests.forEach((path, asked) -> {
            String uri = resolve(tree, path).sourceUri();
            Duration floor = engine.config().scanFloor();
            if (asked.compareTo(floor) < 0) {
                Duration actual = effective.getOrDefault(uri, floor);
                clamped.put(path, asked.toMillis() + " ms asked, polled at "
                        + actual.toMillis() + " ms (scan floor)");
            }
        });
        return new Handle(subscriptions, tagCount, byResource.size(), collections,
                effective, clamped, extractor);
    }

    static TagNode resolve(BrowseTree tree, String path) {
        if (RawPath.isRaw(path)) {
            RawPath raw = RawPath.parse(path, tree.config().serviceRootPath());
            return new TagNode(path, ValueType.UNKNOWN, null, false, raw.resourceUri(),
                    Extraction.rawPointer(raw.jsonPointer()),
                    "Raw " + raw.resourceUri() + "#" + raw.jsonPointer() + " (read-only)",
                    TagNode.RateClass.TELEMETRY, false);
        }
        return tree.tag(path).orElseThrow(() -> new IllegalArgumentException(
                "unknown tag path (not in the curated tree, not Raw/): " + path));
    }

    private static void dispatch(ValueExtractor extractor,
                                 Map<String, List<TagNode>> byResource,
                                 ResourceUpdate update, ValueListener listener) {
        List<TagNode> nodes = byResource.get(update.uri());
        if (nodes == null || nodes.isEmpty()) {
            return;
        }
        List<TagValue> values = new ArrayList<>(nodes.size());
        for (TagNode node : nodes) {
            values.add(extractor.extract(node, update));
        }
        listener.onValues(List.copyOf(values));
    }
}
