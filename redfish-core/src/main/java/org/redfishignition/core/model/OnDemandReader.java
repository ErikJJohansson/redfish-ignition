package org.redfishignition.core.model;

import com.fasterxml.jackson.databind.JsonNode;
import org.redfishignition.core.poll.PollStatus;
import org.redfishignition.core.poll.ResourceUpdate;
import org.redfishignition.core.transport.RedfishClient;
import org.redfishignition.core.transport.RedfishException;
import org.redfishignition.core.transport.RedfishHttpException;
import org.redfishignition.core.transport.RedfishResponse;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

/**
 * One-shot reads for tags nobody subscribed to (DESIGN sections 5-7).
 *
 * <p>Subscription is still the normal path; this exists so an OPC read of a
 * browsed-but-unsubscribed tag, or a Raw/ path being tried before a tag is
 * committed to it, gets the device's actual answer instead of
 * WaitingForInitialData forever. The same politeness rules apply as to
 * polling, because a read API is a polling API to a client that loops:
 *
 * <ul>
 *   <li>Tags coalesce by resource — twenty tags on one connector in one
 *       read are one GET, exactly as in the poll plan.</li>
 *   <li>Resources fetch in parallel on the caller's executor, but at most
 *       the device's concurrency cap of workers is ever submitted, each
 *       draining the rest. Submitting one task per resource and letting
 *       the excess block on the client's semaphore is the fleet-starvation
 *       shape the multi-device soak measured in the poll engine, and a
 *       whole sensor-per-reading PDU read on demand is hundreds of
 *       resources: the shared pool would be this device's queue.</li>
 *   <li>The scan floor holds: a resource fetched on demand within the
 *       floor answers from that fetch, with its original acquisition
 *       timestamp. A client reading in a 50 ms loop therefore costs the
 *       controller one GET per floor period and can see, from the
 *       timestamp, that it is looking at the same reading. Failures are
 *       held for the floor too — a down controller is not re-timed-out
 *       fifty times a second.</li>
 *   <li>Quality is the extractor's, unchanged: 404 is GONE (the caller
 *       flags re-discovery), a blind detector is bad, never false.</li>
 * </ul>
 *
 * <p>Raw type inference is held per reader instance, as in a poll plan.
 * Unknown curated paths and malformed Raw/ paths refuse before any GET.
 * Thread-safe; concurrent reads of the same uncached resource may both
 * fetch once (bounded by the client cap), after which the floor cache
 * takes over.
 */
public final class OnDemandReader {

    private record Cached(ResourceUpdate update, Instant fetchedAt) {
    }

    private final RedfishClient client;
    private final Executor executor;
    private final Duration scanFloor;
    private final Clock clock;
    private final ValueExtractor extractor = new ValueExtractor();
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();
    /** Distinct Raw/ resources a read loop can pin in memory. */
    static final int MAX_CACHED_RESOURCES = 512;

    public OnDemandReader(RedfishClient client, Executor executor, Duration scanFloor) {
        this(client, executor, scanFloor, client.clock());
    }

    public OnDemandReader(RedfishClient client, Executor executor, Duration scanFloor,
                          Clock clock) {
        this.client = Objects.requireNonNull(client, "client");
        this.executor = Objects.requireNonNull(executor, "executor");
        this.scanFloor = Objects.requireNonNull(scanFloor, "scanFloor");
        if (scanFloor.isNegative()) {
            throw new IllegalArgumentException("scan floor must not be negative: " + scanFloor);
        }
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Read tag paths (curated and/or Raw/) once, in request order,
     * duplicates collapsed. Blocking: the caller asked the device a
     * question and is owed its answer, bounded by the request timeout
     * and the client concurrency cap.
     */
    public List<TagValue> read(BrowseTree tree, Collection<String> paths) {
        Objects.requireNonNull(tree, "tree");
        Map<String, TagNode> resolved = new LinkedHashMap<>();
        for (String path : paths) {
            resolved.putIfAbsent(path, TagPoller.resolve(tree, path));
        }
        if (resolved.isEmpty()) {
            return List.of();
        }
        List<String> resources = resolved.values().stream()
                .map(TagNode::sourceUri).distinct().toList();
        Map<String, ResourceUpdate> updates = new ConcurrentHashMap<>();
        java.util.Queue<String> due = new java.util.concurrent.ConcurrentLinkedQueue<>(resources);
        List<CompletableFuture<Void>> fetches = new ArrayList<>();
        int workers = Math.min(client.config().maxConcurrentRequests(), resources.size());
        for (int i = 0; i < workers; i++) {
            fetches.add(CompletableFuture.runAsync(() -> {
                for (String uri = due.poll(); uri != null; uri = due.poll()) {
                    updates.put(uri, fetch(uri));
                }
            }, executor));
        }
        fetches.forEach(CompletableFuture::join);
        List<TagValue> values = new ArrayList<>(resolved.size());
        resolved.values().forEach(node ->
                values.add(extractor.extract(node, updates.get(node.sourceUri()))));
        return List.copyOf(values);
    }

    /** Drop floor-cached bodies, e.g. after re-discovery rebuilt the tree. */
    public void invalidate() {
        cache.clear();
    }

    private ResourceUpdate fetch(String uri) {
        Instant now = clock.instant();
        Cached cached = cache.get(uri);
        if (cached != null && now.isBefore(cached.fetchedAt().plus(scanFloor))) {
            return cached.update();
        }
        ResourceUpdate update;
        try {
            RedfishResponse response = client.getResponse(uri, null);
            JsonNode body = response.body();
            if (body == null) {
                update = new ResourceUpdate(uri, null, null, PollStatus.FAILED, 1,
                        "empty body for " + uri, clock.instant());
            } else {
                update = new ResourceUpdate(uri, body, response.receivedAt(),
                        PollStatus.GOOD, 0, null, clock.instant());
            }
        } catch (RedfishException e) {
            PollStatus status = e instanceof RedfishHttpException http && http.isNotFound()
                    ? PollStatus.GONE : PollStatus.FAILED;
            update = new ResourceUpdate(uri, null, null, status, 1,
                    e.getMessage(), clock.instant());
        }
        if (cache.size() >= MAX_CACHED_RESOURCES) {
            Instant cutoff = clock.instant();
            cache.entrySet().removeIf(e -> !cutoff.isBefore(e.getValue().fetchedAt().plus(scanFloor)));
            if (cache.size() >= MAX_CACHED_RESOURCES) {
                cache.clear(); // floor cache only; losing it costs one GET per resource
            }
        }
        cache.put(uri, new Cached(update, clock.instant()));
        return update;
    }
}
