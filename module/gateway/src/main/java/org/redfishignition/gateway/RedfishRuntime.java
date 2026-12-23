package org.redfishignition.gateway;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The module-wide shared threads (docs/DESIGN.md section 6): one scheduler
 * and one bounded I/O pool for every device, never a thread per device and
 * never a thread per tag. Per-device concurrency is capped at submission
 * in core's poll engine (1-4, default 2 workers a device), so this pool
 * bounds the fleet's total HTTP
 * parallelism; a gateway with two hundred CDUs queues politely here rather
 * than spawning two hundred threads to hammer two hundred controllers.
 *
 * <p>Threads are daemons with names an operator can find in a thread dump.
 * The hook closes the runtime on shutdown; a later startup builds a fresh
 * one, so module restarts do not inherit dead pools.
 */
public final class RedfishRuntime implements AutoCloseable {

    private static RedfishRuntime shared;

    private final ScheduledExecutorService scheduler;
    private final ExecutorService io;

    private RedfishRuntime() {
        this.scheduler = Executors.newScheduledThreadPool(2, named("redfish-scheduler-"));
        this.io = Executors.newFixedThreadPool(16, named("redfish-io-"));
    }

    public static synchronized RedfishRuntime shared() {
        if (shared == null) {
            shared = new RedfishRuntime();
        }
        return shared;
    }

    public static synchronized void shutdownShared() {
        if (shared != null) {
            shared.close();
            shared = null;
        }
    }

    /** Poll ticks, diagnostics, retries, subscription debounce. Never blocks on HTTP. */
    public ScheduledExecutorService scheduler() {
        return scheduler;
    }

    /** Discovery and poll HTTP work. Bounded on purpose. */
    public ExecutorService io() {
        return io;
    }

    /** Fleet pressure on the shared pool: a device can fit its own cap and still queue here. */
    public int ioActive() {
        return io instanceof java.util.concurrent.ThreadPoolExecutor pool
                ? pool.getActiveCount() : -1;
    }

    public int ioQueued() {
        return io instanceof java.util.concurrent.ThreadPoolExecutor pool
                ? pool.getQueue().size() : -1;
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
        io.shutdownNow();
    }

    private static ThreadFactory named(String prefix) {
        AtomicInteger counter = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, prefix + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }
}
