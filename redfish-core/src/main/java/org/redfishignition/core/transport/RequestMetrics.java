package org.redfishignition.core.transport;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Per-device request counters and a bounded ring of latency samples.
 * Percentiles are computed over the samples still in the ring (recent
 * behaviour), not over all time; diagnostics should say so.
 */
public final class RequestMetrics {

    private static final int MAX_SAMPLES = 256;

    private final AtomicLong requests = new AtomicLong();
    private final AtomicLong successes = new AtomicLong();
    private final EnumMap<ErrorClass, AtomicLong> errors = new EnumMap<>(ErrorClass.class);
    private final long[] latencyNanos = new long[MAX_SAMPLES];
    private int sampleCount;
    private int sampleIndex;
    private volatile long lastLatencyNanos = -1;

    public RequestMetrics() {
        for (ErrorClass errorClass : ErrorClass.values()) {
            errors.put(errorClass, new AtomicLong());
        }
    }

    void recordSuccess(long nanos) {
        requests.incrementAndGet();
        successes.incrementAndGet();
        addSample(nanos);
    }

    void recordFailure(long nanos, ErrorClass errorClass) {
        requests.incrementAndGet();
        errors.get(errorClass).incrementAndGet();
        addSample(nanos);
    }

    private synchronized void addSample(long nanos) {
        latencyNanos[sampleIndex] = nanos;
        sampleIndex = (sampleIndex + 1) % MAX_SAMPLES;
        sampleCount = Math.min(sampleCount + 1, MAX_SAMPLES);
        lastLatencyNanos = nanos;
    }

    /** Immutable point-in-time view. Latencies in milliseconds; -1 when no samples. */
    public record Snapshot(long requests, long successes, Map<ErrorClass, Long> errorsByClass,
                           double lastLatencyMs, double p50LatencyMs, double p95LatencyMs,
                           double maxLatencyMs, int samples) {
        public long errors(ErrorClass errorClass) {
            return errorsByClass.getOrDefault(errorClass, 0L);
        }
    }

    public Snapshot snapshot() {
        EnumMap<ErrorClass, Long> byClass = new EnumMap<>(ErrorClass.class);
        errors.forEach((k, v) -> byClass.put(k, v.get()));
        List<Long> samples = new ArrayList<>();
        synchronized (this) {
            for (int i = 0; i < sampleCount; i++) {
                samples.add(latencyNanos[i]);
            }
        }
        if (samples.isEmpty()) {
            return new Snapshot(requests.get(), successes.get(), Collections.unmodifiableMap(byClass),
                    -1, -1, -1, -1, 0);
        }
        Collections.sort(samples);
        return new Snapshot(requests.get(), successes.get(), Collections.unmodifiableMap(byClass),
                lastLatencyNanos / 1_000_000.0,
                percentile(samples, 50) / 1_000_000.0,
                percentile(samples, 95) / 1_000_000.0,
                samples.get(samples.size() - 1) / 1_000_000.0,
                samples.size());
    }

    private static long percentile(List<Long> sorted, int percent) {
        int rank = (int) Math.ceil(percent / 100.0 * sorted.size());
        return sorted.get(Math.max(0, Math.min(rank - 1, sorted.size() - 1)));
    }
}
