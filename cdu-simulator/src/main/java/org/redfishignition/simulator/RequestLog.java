package org.redfishignition.simulator;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * What the client actually asked for, counted at the server. Coalescing and
 * concurrency claims are asserted here, not inferred from client internals:
 * N tags on one connector must be one GET, and a concurrency cap must show
 * up as a peak the server really saw.
 */
public final class RequestLog {

    /** One served request. Query string kept separate so counts key on the URI. */
    public record Entry(String method, String uri, String query, int status) {
    }

    private static final int RECENT_LIMIT = 500;

    private final Map<String, AtomicLong> byUri = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> byMethodAndUri = new ConcurrentHashMap<>();
    private final AtomicLong total = new AtomicLong();
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicInteger peakConcurrency = new AtomicInteger();
    private final Deque<Entry> recent = new ArrayDeque<>();

    void begin() {
        int now = inFlight.incrementAndGet();
        peakConcurrency.accumulateAndGet(now, Math::max);
    }

    void end(String method, String uri, String query, int status) {
        inFlight.decrementAndGet();
        total.incrementAndGet();
        byUri.computeIfAbsent(uri, k -> new AtomicLong()).incrementAndGet();
        byMethodAndUri.computeIfAbsent(method + " " + uri, k -> new AtomicLong()).incrementAndGet();
        synchronized (recent) {
            recent.addLast(new Entry(method, uri, query, status));
            while (recent.size() > RECENT_LIMIT) {
                recent.removeFirst();
            }
        }
    }

    /** Requests to exactly this URI (any method, query ignored). */
    public long count(String uri) {
        AtomicLong n = byUri.get(uri);
        return n == null ? 0 : n.get();
    }

    public long count(String method, String uri) {
        AtomicLong n = byMethodAndUri.get(method + " " + uri);
        return n == null ? 0 : n.get();
    }

    public long total() {
        return total.get();
    }

    /** Per-URI counts, sorted, for readable assertion failures. */
    public Map<String, Long> countsByUri() {
        Map<String, Long> out = new TreeMap<>();
        byUri.forEach((uri, n) -> out.put(uri, n.get()));
        return out;
    }

    /** Most requests the server was handling at once since the last reset. */
    public int peakConcurrency() {
        return peakConcurrency.get();
    }

    public List<Entry> recent() {
        synchronized (recent) {
            return List.copyOf(recent);
        }
    }

    public void reset() {
        byUri.clear();
        byMethodAndUri.clear();
        total.set(0);
        peakConcurrency.set(0);
        synchronized (recent) {
            recent.clear();
        }
    }
}
