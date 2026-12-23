package org.redfishignition.core.poll;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.redfishignition.core.discovery.ProtocolFeatures;
import org.redfishignition.core.testutil.Fixtures;
import org.redfishignition.core.testutil.MutableClock;
import org.redfishignition.core.testutil.StubRedfishServer;
import org.redfishignition.core.testutil.TestClients;
import org.redfishignition.core.transport.RedfishClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * One slow CDU must not starve the fleet (DESIGN section 6). The
 * multi-device soak measured the old shape: a tick submitted every due
 * resource, and the excess sat in the shared I/O pool blocked on the
 * per-device client semaphore — threads held by a device that was not
 * using them. Submission is now limited to the device cap, and quality
 * degrades on the tick even when the poll itself is still waiting.
 */
class PollEngineFleetTest {

    private final List<AutoCloseable> closeables = new ArrayList<>();

    @AfterEach
    void tearDown() throws Exception {
        for (int i = closeables.size() - 1; i >= 0; i--) {
            closeables.get(i).close();
        }
    }

    private StubRedfishServer serverWith(int resources) {
        StubRedfishServer server = new StubRedfishServer(Fixtures.syntheticCdu()).start();
        closeables.add(server);
        for (int i = 0; i < resources; i++) {
            ObjectNode node = Fixtures.mapper().createObjectNode();
            node.put("@odata.id", uri(i));
            node.put("Reading", i);
            server.put(uri(i), node);
        }
        return server;
    }

    private static String uri(int i) {
        return "/redfish/v1/ThermalEquipment/CDUs/1/Sensors/" + i;
    }

    private RedfishClient client(StubRedfishServer server, MutableClock clock) {
        RedfishClient client = TestClients.client(server, clock);
        closeables.add(client);
        return client;
    }

    @Test
    void aTickSubmitsAtMostTheDeviceCapHoweverMuchIsDue() {
        StubRedfishServer server = serverWith(10);
        MutableClock clock = MutableClock.startingNow();
        List<Runnable> submitted = new CopyOnWriteArrayList<>();
        Executor recording = submitted::add;
        PollEngine engine = new PollEngine(client(server, clock), recording,
                ProtocolFeatures.NONE, PollConfig.defaults(), clock);
        for (int i = 0; i < 10; i++) {
            engine.subscribe(uri(i), Duration.ofSeconds(1), u -> { });
        }

        engine.tick();

        assertEquals(2, submitted.size(),
                "10 due resources, cap 2: the other 8 stay due in the engine, "
                        + "not blocked in the shared pool on the client semaphore");

        // And the submitted workers still drain everything that was due.
        submitted.forEach(Runnable::run);
        for (int i = 0; i < 10; i++) {
            assertEquals(1, server.gets(uri(i)), uri(i) + " polled exactly once");
        }
    }

    @Test
    void aSlowDeviceDoesNotBlockAFastOneSharingThePool() throws Exception {
        StubRedfishServer slowServer = serverWith(6);
        StubRedfishServer fastServer = serverWith(1);
        for (int i = 0; i < 6; i++) {
            slowServer.delay(uri(i), 500);
        }
        ExecutorService pool = Executors.newFixedThreadPool(4);
        closeables.add(pool::shutdownNow);
        MutableClock clock = MutableClock.startingNow();
        PollEngine slow = new PollEngine(client(slowServer, clock), pool,
                ProtocolFeatures.NONE, PollConfig.defaults(), clock);
        PollEngine fast = new PollEngine(client(fastServer, clock), pool,
                ProtocolFeatures.NONE, PollConfig.defaults(), clock);
        for (int i = 0; i < 6; i++) {
            slow.subscribe(uri(i), Duration.ofSeconds(1), u -> { });
        }
        List<ResourceUpdate> fastUpdates = new CopyOnWriteArrayList<>();
        fast.subscribe(uri(0), Duration.ofSeconds(1), fastUpdates::add);

        var slowTick = slow.tick();   // slow device gets the pool first
        long started = System.nanoTime();
        fast.tick().get(5, TimeUnit.SECONDS);
        long fastMs = (System.nanoTime() - started) / 1_000_000;

        assertEquals(1, fastUpdates.size());
        assertEquals(PollStatus.GOOD, fastUpdates.get(0).status());
        assertTrue(fastMs < 700,
                "fast device waited " + fastMs + " ms behind a slow one; the old "
                        + "submit-everything shape held the whole pool for ~1.5 s");
        slowTick.get(10, TimeUnit.SECONDS);
    }

    @Test
    void qualityGoesStaleOnTheTickEvenWhenThePollIsStillWaiting() {
        StubRedfishServer server = serverWith(1);
        MutableClock clock = MutableClock.startingNow();
        List<Runnable> submitted = new CopyOnWriteArrayList<>();
        PollEngine engine = new PollEngine(client(server, clock), submitted::add,
                ProtocolFeatures.NONE,
                PollConfig.builder().jitterSupplier(() -> 0.0).build(), clock);
        List<ResourceUpdate> updates = new ArrayList<>();
        engine.subscribe(uri(0), Duration.ofSeconds(1), updates::add);

        engine.tick();
        submitted.forEach(Runnable::run);   // t=0: one good reading
        submitted.clear();
        assertEquals(PollStatus.GOOD, updates.get(updates.size() - 1).status());

        // The next poll is submitted but never runs (pool busy, controller
        // hanging, queue). Past the 3 s grace the value must stop wearing
        // Good, and the transition is delivered once, not every tick.
        clock.advance(Duration.ofSeconds(4));
        engine.tick();
        assertEquals(PollStatus.STALE, updates.get(updates.size() - 1).status(),
                "a queued poll degrades quality on schedule");
        int afterStale = updates.size();
        clock.advance(Duration.ofSeconds(1));
        engine.tick();
        assertEquals(afterStale, updates.size(), "stale is a transition, not a drumbeat");
        assertEquals(1, server.gets(uri(0)), "and no extra requests were made to say so");
    }
}
